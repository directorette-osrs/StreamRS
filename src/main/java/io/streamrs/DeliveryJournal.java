package io.streamrs;

import com.google.gson.JsonObject;
import io.streamrs.DeliveryProtocol.Record;
import io.streamrs.StreamRsConfig.ScreenshotChatVisibility;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

final class DeliveryJournal implements AutoCloseable
{
    private static final byte[] PNG_SIGNATURE = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
    private final Path directory;
    private final Set<String> committedBlobs = new HashSet<>();
    private FileChannel channel;
    private FileLock lock;

    DeliveryJournal(Path localDirectory)
    {
        directory = localDirectory.resolve("streamrs-delivery");
    }

    void open() throws IOException
    {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS))
        {
            Files.createDirectories(directory.getParent());
            if (Files.getFileStore(directory.getParent()).supportsFileAttributeView("posix"))
            {
                Files.createDirectories(directory,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            }
            else
            {
                Files.createDirectories(directory);
            }
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
        {
            throw new IOException("Invalid StreamRS delivery directory");
        }
        channel = FileChannel.open(directory.resolve("writer.lock"), StandardOpenOption.CREATE,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try
        {
            lock = channel.tryLock();
            if (lock == null)
            {
                throw new IOException("StreamRS delivery is open in another client");
            }
        }
        catch (IOException | OverlappingFileLockException e)
        {
            close();
            throw new IOException("Could not lock StreamRS delivery", e);
        }
    }

    private Path fence(String binding, long revision)
    {
        Wire.require(binding.matches("[A-Za-z0-9_-]{43}") && revision > 0, "Invalid revocation fence");
        return directory.resolve(binding + "." + revision + ".revoked");
    }

    /** Returns the marker's file name, as {@link #revocations} lists it. */
    String fenceRevocation(String binding, long revision) throws IOException
    {
        Path path = fence(binding, revision);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS))
        {
            flush(path, Wire.bytes("revoked"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        }
        return path.getFileName().toString();
    }

    Set<String> revocations() throws IOException
    {
        Set<String> entries = new HashSet<>();
        try (var paths = Files.newDirectoryStream(directory, "*.revoked"))
        {
            for (Path path : paths)
            {
                String name = path.getFileName().toString();
                if (name.matches("[A-Za-z0-9_-]{43}\\.[0-9]{1,16}\\.revoked"))
                {
                    entries.add(name);
                }
            }
        }
        return entries;
    }

    JsonObject encode(Record record, Set<String> liveBlobs) throws IOException
    {
        JsonObject entry = new JsonObject();
        entry.add("message", record.value);
        entry.addProperty("attempted", record.attempted);
        if (record.hasScreenshot())
        {
            String id = record.attachmentId();
            Path blob = blob(id);
            if (!committedBlobs.contains(id))
            {
                Path temporary = Files.createTempFile(directory, "blob-", ".tmp");
                try
                {
                    flush(temporary, record.screenshot(), StandardOpenOption.WRITE);
                    Files.move(temporary, blob, StandardCopyOption.ATOMIC_MOVE);
                }
                finally
                {
                    Files.deleteIfExists(temporary);
                }
                committedBlobs.add(id);
            }
            liveBlobs.add(id);
            entry.addProperty("pngDigest", record.screenshotDigest());
            entry.addProperty("chatVisibility", record.screenshotVisibility().name());
        }
        entry.addProperty("digest", Wire.digest(Wire.bytes(entry.toString())));
        return entry;
    }

    Record recover(JsonObject entry, long queuedAt, int byteBudget) throws IOException
    {
        String digest = Wire.string(entry.remove("digest"), 43);
        Wire.require(digest.equals(Wire.digest(Wire.bytes(entry.toString()))), "Invalid queue record checksum");
        JsonObject message = Wire.object(entry.get("message"));
        String kind = Wire.field(message.get("kind"));
        Wire.require(Set.of("observation", "permission_snapshot", "permission_change", "heartbeat", "gap_report", "config_receipt",
            "aggregate_summary")
            .contains(kind), "Unknown queued message");
        uuid(Wire.string(message.get("id"), 36));
        timestamp(Wire.string(message.get("createdAt"), 64));
        Record record = new Record(message, queuedAt);
        if (record.configReceipt)
        {
            Wire.keys(message, Set.of("kind", "id", "createdAt", "activeConfigNonce", "outcome"),
                Set.of("candidateConfigNonce", "reason"));
            Wire.token(message.get("activeConfigNonce"));
            if (message.has("candidateConfigNonce"))
            {
                Wire.token(message.get("candidateConfigNonce"));
            }
            String outcome = Wire.field(message.get("outcome"));
            String reason = message.has("reason") ? Wire.field(message.get("reason")) : "";
            Wire.require(outcome.equals("active") && reason.isEmpty() && message.has("candidateConfigNonce")
                || outcome.equals("pending_approval") && message.has("candidateConfigNonce")
                    && Set.of("sharing_scope", "receiver_change").contains(reason)
                || outcome.equals("rejected") && (reason.equals("invalid_config") || reason.equals("stale_config")
                    || reason.equals("nonce_conflict") && message.has("candidateConfigNonce")),
                "Invalid stored config outcome");
        }
        if (record.aggregate)
        {
            ReportingAggregates.validate(message);
        }
        Wire.require(entry.get("attempted").getAsJsonPrimitive().isBoolean(), "Invalid attempt state");
        record.attempted = entry.get("attempted").getAsBoolean();
        if (record.observation)
        {
            for (var value : Wire.array(message.get("evidence"), 0, 3))
            {
                JsonObject evidence = Wire.object(value);
                if ("screenshot".equals(Wire.field(evidence.get("kind"))))
                {
                    String id = Wire.string(evidence.get("attachmentId"), 36);
                    Path path = blob(id);
                    int bytes = Wire.integer(evidence.get("bytes"), PNG_SIGNATURE.length,
                        DeliveryProtocol.MAX_SCREENSHOT_BYTES);
                    Wire.require(!record.hasScreenshot() && record.bytes + bytes <= byteBudget
                        && "image/png".equals(Wire.string(evidence.get("contentType"), 16))
                        && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == bytes,
                        "Invalid stored screenshot");
                    try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))
                    {
                        byte[] png = input.readNBytes(bytes + 1);
                        String pngDigest = Wire.string(entry.get("pngDigest"), 43);
                        Wire.require(png.length == bytes && Arrays.equals(png, 0, PNG_SIGNATURE.length,
                            PNG_SIGNATURE, 0, PNG_SIGNATURE.length) && pngDigest.equals(Wire.digest(png)),
                            "Damaged stored screenshot");
                        ScreenshotChatVisibility visibility = entry.has("chatVisibility")
                            ? ScreenshotChatVisibility.valueOf(Wire.string(entry.get("chatVisibility"), 32)) : null;
                        record.restoreScreenshot(id, png, pngDigest, visibility);
                    }
                    committedBlobs.add(id);
                }
            }
        }
        Wire.require(record.bytes <= byteBudget, "Recovered queue is full");
        return record;
    }

    void reclaim(Set<String> liveBlobs, Set<String> liveFences) throws IOException
    {
        try (var entries = Files.newDirectoryStream(directory))
        {
            for (Path path : entries)
            {
                String name = path.getFileName().toString();
                if (name.matches("[0-9a-f-]{36}\\.png") && !liveBlobs.contains(name.substring(0, 36)))
                {
                    Files.deleteIfExists(path);
                    committedBlobs.remove(name.substring(0, 36));
                }
                else if (name.matches("[A-Za-z0-9_-]{43}\\.[0-9]+\\.revoked") && !liveFences.contains(name))
                {
                    Files.deleteIfExists(path);
                }
                else if (name.matches("blob-[0-9]+\\.tmp"))
                {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static void flush(Path path, byte[] content, java.nio.file.OpenOption... options) throws IOException
    {
        try (FileChannel output = FileChannel.open(path, Set.copyOf(Arrays.asList(options))))
        {
            ByteBuffer buffer = ByteBuffer.wrap(content);
            while (buffer.hasRemaining())
            {
                output.write(buffer);
            }
            output.force(true);
        }
    }

    private Path blob(String id)
    {
        uuid(id);
        return directory.resolve(id + ".png");
    }

    static UUID uuid(String text)
    {
        UUID id = UUID.fromString(text);
        Wire.require(id.toString().equals(text), "Invalid stored UUID");
        return id;
    }

    static Instant timestamp(String text)
    {
        Wire.require(text.endsWith("Z"), "Invalid stored UTC time");
        return Instant.parse(text);
    }

    @Override
    public void close() throws IOException
    {
        committedBlobs.clear();
        if (channel != null)
        {
            try
            {
                channel.close();
            }
            finally
            {
                channel = null;
                lock = null;
            }
        }
    }
}
