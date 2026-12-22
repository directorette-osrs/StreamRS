package io.streamrs;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

final class LocalState
{
    private final Path path;
    private Properties values = new Properties();

    LocalState(Path directory) throws IOException
    {
        path = directory.resolve("streamrs-consent.properties");
        reload();
    }

    Path directory()
    {
        return path.getParent();
    }

    void reload() throws IOException
    {
        Properties loaded = new Properties();
        if (Files.exists(path))
        {
            if (Files.size(path) > 48L * 1024 * 1024)
            {
                throw new IOException("Local StreamRS state exceeds the size limit");
            }
            try (var input = Files.newInputStream(path))
            {
                loaded.load(input);
            }
        }
        values = loaded;
    }

    String eventUrl()
    {
        return values.getProperty("eventUrl", "");
    }

    byte[] cachedConfig()
    {
        String config = values.getProperty("config", "");
        return Base64.getDecoder().decode(config);
    }

    void setEventUrl(String url) throws IOException
    {
        Properties updated = copy();
        updated.setProperty("eventUrl", url);
        updated.setProperty("selection", UUID.randomUUID().toString());
        updated.remove("config");
        updated.keySet().removeIf(key -> key.toString().startsWith("queue."));
        commit(updated);
    }

    static String binding(long account, URI configUrl, EventConfig config)
    {
        return binding(account, configUrl.toASCIIString(), config.eventId, config.uploadUrl.toASCIIString(), config.catalogVersion);
    }

    static String binding(long account, String configUrl, String eventId, String uploadUrl, int catalogVersion)
    {
        String scope = catalogVersion == 1 ? "" : "catalog-" + catalogVersion + "\n";
        return Wire.digest(Wire.bytes(scope + account + "\n" + configUrl + "\n" + eventId + "\n" + uploadUrl));
    }

    Approval approval(String binding)
    {
        String saved = values.getProperty("approval." + binding);
        if (saved == null)
        {
            return null;
        }
        try
        {
            String[] fields = saved.split(" ", -1);
            if (fields.length >= 5 && fields.length <= 7)
            {
                long sequence = Long.parseLong(fields[3]);
                if (sequence >= 1 && sequence < 9_007_199_254_740_991L)
                {
                    Map<String, Boolean> permissions = permissions(fields[2]);
                    Set<String> containers = fields.length == 5 || fields[5].isEmpty()
                        ? Set.of() : Set.of(fields[5].split(","));
                    Wire.require(Set.of("equipment", "inventory").containsAll(containers)
                        && permissions.keySet().containsAll(containers), "Invalid stored evidence scope");
                    // Approvals saved before the name and account hash were sent lack the last field.
                    return new Approval(UUID.fromString(fields[0]), Instant.parse(fields[1]),
                        permissions, sequence, UUID.fromString(fields[4]), containers,
                        fields.length == 7 && fields[6].equals("identity"));
                }
            }
        }
        catch (RuntimeException ignored)
        {
            // Treat damaged consent as absent.
        }
        return null;
    }

    private static void putApproval(Properties updated, String binding, Approval approval)
    {
        updated.setProperty("approval." + binding, approval.participant + " " + approval.expires +
            " " + encodePermissions(approval.permissions) + " " + approval.sequence + " " + approval.selection
            + " " + String.join(",", new java.util.TreeSet<>(approval.containerScope)) + (approval.identity ? " identity" : " -"));
    }

    Map<String, String> queues()
    {
        Map<String, String> snapshots = new TreeMap<>();
        for (String name : values.stringPropertyNames())
        {
            if (name.startsWith("queue."))
            {
                snapshots.put(name.substring(6), values.getProperty(name));
            }
        }
        return snapshots;
    }

    void commitDelivery(Map<String, String> queues, String binding, Approval approval, Boolean review, byte[] config)
        throws IOException
    {
        Properties updated = copy();
        updated.keySet().removeIf(key -> key.toString().startsWith("queue."));
        queues.forEach((key, content) -> updated.setProperty("queue." + key, content));
        if (approval != null)
        {
            putApproval(updated, binding, approval);
        }
        if (Boolean.TRUE.equals(review))
        {
            updated.setProperty("review." + binding, selection().toString());
        }
        else if (Boolean.FALSE.equals(review))
        {
            updated.remove("review." + binding);
        }
        if (config != null)
        {
            updated.setProperty("config", Base64.getEncoder().encodeToString(config));
        }
        if (!updated.equals(values))
        {
            commit(updated);
        }
    }

    private static Map<String, Boolean> permissions(String saved)
    {
        if (saved.equals("true") || saved.equals("false"))
        {
            return Map.of(ObservationType.GAME_MESSAGE.category, Boolean.parseBoolean(saved));
        }
        Map<String, Boolean> permissions = new TreeMap<>();
        for (String entry : saved.split(","))
        {
            String[] parts = entry.split(":");
            Wire.require(parts.length == 2 && ObservationType.categories().contains(parts[0])
                && (parts[1].equals("true") || parts[1].equals("false")), "Invalid stored permission");
            Wire.require(permissions.putIfAbsent(parts[0], Boolean.parseBoolean(parts[1])) == null,
                "Repeated stored permission");
        }
        return permissions;
    }

    private static String encodePermissions(Map<String, Boolean> permissions)
    {
        if (permissions.keySet().equals(java.util.Set.of(ObservationType.GAME_MESSAGE.category)))
        {
            return permissions.get(ObservationType.GAME_MESSAGE.category).toString();
        }
        java.util.StringJoiner encoded = new java.util.StringJoiner(",");
        permissions.forEach((category, allowed) -> encoded.add(category + ":" + allowed));
        return encoded.toString();
    }

    UUID selection()
    {
        String selection = values.getProperty("selection", "00000000-0000-0000-0000-000000000000");
        try
        {
            return UUID.fromString(selection);
        }
        catch (IllegalArgumentException e)
        {
            return UUID.nameUUIDFromBytes(Wire.bytes(selection));
        }
    }

    boolean requiresReview(String binding)
    {
        return selection().toString().equals(values.getProperty("review." + binding));
    }

    private Properties copy()
    {
        Properties updated = new Properties();
        updated.putAll(values);
        return updated;
    }

    private void commit(Properties updated) throws IOException
    {
        Path directory = path.getParent();
        Files.createDirectories(directory);
        Path temporary = Files.getFileStore(directory).supportsFileAttributeView("posix")
            ? Files.createTempFile(directory, "consent-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            : Files.createTempFile(directory, "consent-", ".tmp");
        try
        {
            try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE))
            {
                updated.store(Channels.newOutputStream(output), "StreamRS local event settings and queued delivery");
                output.force(true);
            }
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            values = updated;
        }
        finally
        {
            Files.deleteIfExists(temporary);
        }
    }

    void reclaimTemporaryFiles() throws IOException
    {
        try (var files = Files.newDirectoryStream(directory(), "consent-*.tmp"))
        {
            for (Path file : files)
            {
                if (file.getFileName().toString().matches("consent-[0-9]+\\.tmp")
                    && Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    static final class Approval
    {
        final UUID participant;
        final Instant expires;
        final Map<String, Boolean> permissions;
        final long sequence;
        final UUID selection;
        final Set<String> containerScope;
        /** Whether the player agreed to send the username and account hash. */
        final boolean identity;

        Approval(UUID participant, Instant expires, Map<String, Boolean> permissions, long sequence, UUID selection)
        {
            this(participant, expires, permissions, sequence, selection, Set.of(), true);
        }

        Approval(UUID participant, Instant expires, Map<String, Boolean> permissions, long sequence, UUID selection,
            Set<String> containerScope, boolean identity)
        {
            this.identity = identity;
            this.participant = participant;
            this.expires = expires;
            this.permissions = java.util.Collections.unmodifiableMap(new TreeMap<>(permissions));
            this.sequence = sequence;
            this.selection = selection;
            this.containerScope = Set.copyOf(containerScope);
        }

        boolean allows(String category)
        {
            return Boolean.TRUE.equals(permissions.get(category));
        }

        boolean validAt(Instant time)
        {
            return expires.isAfter(time);
        }
    }
}
