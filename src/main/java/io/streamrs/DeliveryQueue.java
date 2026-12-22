package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.streamrs.DeliveryProtocol.Batch;
import io.streamrs.DeliveryProtocol.Record;
import io.streamrs.LocalState.Approval;
import io.streamrs.StreamRsConfig.ScreenshotChatVisibility;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * The queued messages of each sharing binding, their on-disk copy, and the counts of what was lost.
 * Not thread-safe: the owning StreamSession's monitor guards every field and method.
 */
final class DeliveryQueue
{
    static final int MAX_RECORDS = 1024;
    static final int PERMISSION_RESERVE = 128;
    static final int CONFIG_RECEIPT_HISTORY = 256;
    static final int MAX_OBSERVATION_BYTES = 32 * 1024 * 1024 - 512 * 1024;
    static final int MAX_QUEUE_BYTES = 32 * 1024 * 1024;

    final Map<String, Partition> partitions = new HashMap<>();
    /** Bindings whose sharing was revoked or whose saved queue could not be read. */
    final Set<String> stopped = new HashSet<>();
    private final Map<String, String> revocations = new HashMap<>();
    private final LocalState store;
    private final DeliveryJournal journal;
    private final Clock clock;
    private final LongSupplier ticker;
    private final Consumer<String> diagnostics;
    private final Runnable writeFailed;
    /** Set after any change that has not been written yet. */
    boolean dirty;
    boolean failed;
    String problem = "";
    /** Config bytes to commit with the next write. */
    byte[] configToSave;
    long dropped;
    long aggregateSummariesDropped;
    long screenshotsOmitted;

    DeliveryQueue(LocalState store, DeliveryJournal journal, Clock clock, LongSupplier ticker,
        Consumer<String> diagnostics, Runnable writeFailed)
    {
        this.store = store;
        this.journal = journal;
        this.clock = clock;
        this.ticker = ticker;
        this.diagnostics = diagnostics;
        this.writeFailed = writeFailed;
    }

    /** Whether a saved approval still belongs to the current selection and has not expired. */
    boolean current(Approval approval)
    {
        return approval != null && approval.selection.equals(store.selection()) && approval.validAt(clock.instant());
    }

    /** Forgets what was loaded, before reading the store again. Loss counts are kept. */
    void reset()
    {
        forget();
        failed = false;
        problem = "";
    }

    /** Drops every binding's messages, for a change of event URL. */
    void discardAll()
    {
        partitions.values().forEach(this::countDiscarded);
        forget();
        dirty = true;
    }

    private void forget()
    {
        partitions.clear();
        stopped.clear();
        revocations.clear();
        configToSave = null;
    }

    void unavailable(String message)
    {
        failed = true;
        problem = message;
        diagnostics.accept(message);
    }

    int count()
    {
        return partitions.values().stream().mapToInt(partition -> partition.records.size()).sum();
    }

    int bytes()
    {
        return partitions.values().stream().flatMap(partition -> partition.records.stream())
            .mapToInt(record -> record.bytes).sum();
    }

    /** Room for another message outside the slots reserved for permission notices. */
    boolean hasRoom(int size)
    {
        return count() < MAX_RECORDS - PERMISSION_RESERVE && bytes() + size <= MAX_OBSERVATION_BYTES;
    }

    boolean persist()
    {
        return !dirty || persist(null, null, null, null);
    }

    boolean persist(String binding, Approval approval, Boolean review, byte[] config)
    {
        Map<String, String> snapshots = new HashMap<>();
        Set<String> liveBlobs = new HashSet<>();
        try
        {
            for (var item : partitions.entrySet())
            {
                String key = item.getKey();
                Partition partition = item.getValue();
                if (stopped.contains(key) && !(key.equals(binding) && approval != null && approval.validAt(clock.instant())))
                {
                    continue;
                }
                JsonObject saved = new JsonObject();
                saved.addProperty("version", 1);
                saved.addProperty("account", Long.toString(partition.owner));
                saved.addProperty("configUrl", partition.selected);
                saved.addProperty("eventId", partition.event);
                saved.addProperty("uploadUrl", partition.receiver);
                saved.addProperty("participant", partition.approval.participant.toString());
                saved.addProperty("permissionSeq", Long.toString(partition.approval.sequence));
                saved.addProperty("requiresReview", partition.reapprove);
                JsonArray records = new JsonArray();
                for (Record record : partition.records)
                {
                    records.add(journal.encode(record, liveBlobs));
                }
                saved.add("records", records);
                if (!partition.configReceipts.isEmpty())
                {
                    JsonArray configReceipts = new JsonArray();
                    partition.configReceipts.forEach(configReceipts::add);
                    saved.add("configReceipts", configReceipts);
                }
                Batch batch = partition.batch;
                if (batch != null && batch.members.stream().allMatch(record -> record.attempted))
                {
                    JsonObject attempted = new JsonObject();
                    attempted.addProperty("id", batch.id);
                    attempted.addProperty("nonce", batch.nonce);
                    attempted.addProperty("playerName", batch.playerName);
                    attempted.addProperty("createdAt", batch.createdAt.toString());
                    JsonArray ids = new JsonArray();
                    batch.members.forEach(record -> ids.add(record.id()));
                    attempted.add("ids", ids);
                    saved.add("batch", attempted);
                }
                snapshots.put(key, Base64.getEncoder().encodeToString(Wire.bytes(saved.toString())));
            }
            store.commitDelivery(snapshots, binding, approval, review, config == null ? configToSave : config);
            configToSave = null;
            boolean resolvedRevocation = approval != null && revocations.containsKey(binding);
            if (approval != null)
            {
                stopped.remove(binding);
                revocations.remove(binding);
            }
            if (failed || resolvedRevocation)
            {
                problem = "";
            }
            failed = false;
            dirty = false;
        }
        catch (IOException | RuntimeException e)
        {
            failed = true;
            writeFailed.run();
            noteStorageIssue("Could not save the local delivery queue. Sharing is paused.");
            return false;
        }
        try
        {
            journal.reclaim(liveBlobs, new HashSet<>(revocations.values()));
            store.reclaimTemporaryFiles();
        }
        catch (IOException e)
        {
            dirty = true;
            noteStorageIssue("Could not reclaim unused local attachment files.");
        }
        return true;
    }

    void recover(String configUrl, EventConfig active, ScreenshotChatVisibility visibility)
    {
        try
        {
            for (String fence : journal.revocations())
            {
                String[] fields = fence.split("\\.");
                Approval approval = store.approval(fields[0]);
                if (current(approval) && Long.toString(approval.sequence).equals(fields[1]))
                {
                    stopped.add(fields[0]);
                    revocations.put(fields[0], fence);
                    noteStorageIssue("An interrupted revocation was enforced. Review sharing to resume.");
                }
            }
        }
        catch (IOException e)
        {
            unavailable("Could not check saved revocations. Sharing is paused.");
            return;
        }
        for (var saved : store.queues().entrySet())
        {
            String key = saved.getKey();
            if (!key.matches("[A-Za-z0-9_-]{43}"))
            {
                noteStorageIssue("An invalid local delivery binding was discarded.");
                continue;
            }
            Approval approval = store.approval(key);
            if (!current(approval) || stopped.contains(key))
            {
                continue;
            }
            try
            {
                recoverPartition(key, approval, Wire.object(Base64.getDecoder().decode(saved.getValue())), configUrl,
                    active, visibility);
            }
            catch (IOException | RuntimeException e)
            {
                stopped.add(key);
                // An unreadable permission stream needs an explicit resync even after a later restart.
                fenceRevocation(key, approval);
                noteStorageIssue("Invalid local delivery partition. Review sharing to resume.");
            }
        }
        dirty = true;
    }

    private void recoverPartition(String key, Approval approval, JsonObject saved, String configUrl,
        EventConfig active, ScreenshotChatVisibility visibility) throws IOException
    {
        Wire.integer(saved.get("version"), 1, 1);
        long owner = Long.parseLong(Wire.string(saved.get("account"), 20));
        String selected = Wire.string(saved.get("configUrl"), 2048);
        String event = Wire.token(saved.get("eventId"));
        String receiver = Wire.string(saved.get("uploadUrl"), 2048);
        int catalogVersion = active == null ? 1 : active.catalogVersion;
        Wire.require(key.equals(LocalState.binding(owner, selected, event, receiver, catalogVersion))
            && approval.participant.toString().equals(Wire.string(saved.get("participant"), 36)),
            "Stored delivery binding does not match its consent");
        if (!selected.equals(configUrl)
            || active != null && (!active.eventId.equals(event) || !active.uploadUrl.toASCIIString().equals(receiver)))
        {
            return;
        }
        Wire.require(Long.toString(approval.sequence).equals(Wire.string(saved.get("permissionSeq"), 16)),
            "Stored permission revision does not match its notice stream");
        Partition partition = new Partition(approval, owner, selected, event, receiver, ticker.getAsLong() + StreamSession.MINUTE);
        if (saved.has("requiresReview"))
        {
            Wire.require(saved.getAsJsonPrimitive("requiresReview").isBoolean(), "Invalid review state");
        }
        partition.reapprove |= store.requiresReview(key) || saved.has("requiresReview") && saved.get("requiresReview").getAsBoolean();
        if (saved.has("configReceipts"))
        {
            for (var value : Wire.array(saved.get("configReceipts"), 0, CONFIG_RECEIPT_HISTORY))
            {
                String digest = Wire.string(value, 43);
                Wire.require(digest.matches("[A-Za-z0-9_-]{43}") && partition.configReceipts.add(digest),
                    "Invalid saved config receipt history");
            }
        }
        Set<String> ids = new HashSet<>();
        int bytes = bytes();
        int count = count();
        for (var item : Wire.array(saved.get("records"), 0, MAX_RECORDS))
        {
            JsonObject entry = Wire.object(item);
            try
            {
                int room = MAX_QUEUE_BYTES - bytes;
                Record record = journal.recover(entry, ticker.getAsLong() - StreamSession.BATCH_DELAY, room);
                Wire.require(ids.add(record.id()), "Repeated saved message ID");
                if (!record.authorizedBy(approval))
                {
                    continue;
                }
                if (record.hasScreenshot() && record.screenshotVisibility() != visibility)
                {
                    screenshotsOmitted++;
                    if (record.attempted)
                    {
                        dropped++;
                        continue;
                    }
                    record.removeScreenshot();
                }
                if (record.heartbeat && !record.attempted && active != null
                    && !active.nonce.equals(Wire.token(record.value.get("configNonce"))))
                {
                    continue;
                }
                if (record.observation || record.aggregate || record.permission)
                {
                    long revision = record.value.get("permissionSeq").getAsBigDecimal().longValueExact();
                    Wire.require(revision >= 1 && revision <= approval.sequence, "Invalid stored permission dependency");
                }
                Wire.require(++count <= MAX_RECORDS, "Recovered queue is full");
                partition.records.add(record);
                bytes += record.bytes;
            }
            catch (IOException | RuntimeException e)
            {
                JsonObject message = Wire.object(entry.get("message"));
                String kind = Wire.field(message.get("kind"));
                if (!kind.equals("observation") && !kind.equals("aggregate_summary"))
                {
                    throw e;
                }
                if (kind.equals("aggregate_summary"))
                {
                    aggregateSummariesDropped++;
                }
                else
                {
                    dropped++;
                }
                noteStorageIssue("A damaged or oversized queued gameplay message was discarded.");
            }
        }
        if (active != null && saved.has("batch"))
        {
            JsonObject batch = Wire.object(saved.get("batch"));
            // A batch saved before the name was sent has no name: its records get a new submission.
            if (batch.has("playerName") && active.nonce.equals(Wire.token(batch.get("nonce"))))
            {
                List<String> members = new ArrayList<>();
                for (var id : Wire.array(batch.get("ids"), 1, 64))
                {
                    members.add(Wire.string(id, 36));
                }
                if (partition.records.size() >= members.size())
                {
                    List<Record> prefix = partition.records.subList(0, members.size());
                    if (prefix.stream().allMatch(record -> record.attempted)
                        && members.equals(prefix.stream().map(Record::id).collect(Collectors.toList())))
                    {
                        partition.batch = DeliveryProtocol.prepare(active, approval.participant, owner,
                            Wire.string(batch.get("playerName"), 64), prefix,
                            DeliveryJournal.timestamp(Wire.string(batch.get("createdAt"), 64)),
                            DeliveryJournal.uuid(Wire.string(batch.get("id"), 36)).toString());
                    }
                }
            }
        }
        partitions.put(key, partition);
    }

    boolean fenceRevocation(String key, Approval approval)
    {
        stopped.add(key);
        try
        {
            revocations.put(key, journal.fenceRevocation(key, approval.sequence));
            return true;
        }
        catch (IOException e)
        {
            failed = true;
            noteStorageIssue("Sharing is paused. The local revocation could not be saved.");
            return false;
        }
    }

    void purgeObservations(Partition partition)
    {
        boolean purged = partition.records.removeIf(record ->
        {
            if (record.authorizedBy(partition.approval))
            {
                return false;
            }
            countGameplayDiscard(record);
            return true;
        });
        if (purged)
        {
            partition.batch = null;
        }
        if (!partition.approval.allows(ObservationType.SCREENSHOTS))
        {
            purgeScreenshots(partition);
        }
        if (!partition.approval.permissions.containsValue(true))
        {
            partition.batch = null;
            partition.records.removeIf(record -> !record.permission && !record.configReceipt);
            partition.gap = 0;
            partition.aggregateGap = 0;
            partition.omitted = 0;
        }
    }

    void purgeAggregateGaps(Partition partition)
    {
        // Aggregate drop counts can reveal that an otherwise hidden rule matched.
        partition.aggregateGap = 0;
        if (partition.records.removeIf(record -> record.value.has("aggregateSummariesDropped")))
        {
            partition.batch = null;
        }
    }

    void purgeScreenshots(Partition partition)
    {
        for (var iterator = partition.records.iterator(); iterator.hasNext();)
        {
            Record record = iterator.next();
            if (record.awaitingScreenshot)
            {
                record.awaitingScreenshot = false;
                recordOmission(partition);
            }
            if (record.hasScreenshot())
            {
                partition.batch = null;
                recordOmission(partition);
                if (record.attempted)
                {
                    // An attempted observation must retain its original evidence for deduplication.
                    iterator.remove();
                    recordDrop(partition);
                }
                else
                {
                    record.removeScreenshot();
                }
            }
        }
    }

    void recordOmission(Partition partition)
    {
        screenshotsOmitted++;
        partition.omitted++;
    }

    void recordDrop(Partition partition)
    {
        dropped++;
        partition.gap++;
    }

    void recordAggregateDrop(Partition partition)
    {
        aggregateSummariesDropped++;
        partition.aggregateGap++;
    }

    void countDiscarded(Partition partition)
    {
        if (partition != null)
        {
            partition.records.forEach(this::countGameplayDiscard);
        }
    }

    private void countGameplayDiscard(Record record)
    {
        if (record.observation)
        {
            dropped++;
        }
        if (record.aggregate)
        {
            aggregateSummariesDropped++;
        }
    }

    private void noteStorageIssue(String message)
    {
        if (!message.equals(problem))
        {
            problem = message;
            diagnostics.accept(message);
        }
    }

    static final class Partition
    {
        final List<Record> records = new ArrayList<>();
        final Set<String> configReceipts = new LinkedHashSet<>();
        Approval approval;
        Batch batch;
        int failures;
        long retryAt;
        long gap;
        long aggregateGap;
        long omitted;
        boolean paused;
        boolean reapprove;
        long heartbeatAt;
        private final long owner;
        private final String selected;
        private final String event;
        private final String receiver;

        Partition(Approval approval, long owner, String selected, String event, String receiver, long heartbeatAt)
        {
            this.approval = approval;
            this.owner = owner;
            this.selected = selected;
            this.event = event;
            this.receiver = receiver;
            this.heartbeatAt = heartbeatAt;
            // Approvals given before the name and account hash were sent do not cover them.
            this.reapprove = !approval.identity;
        }

        long owner()
        {
            return owner;
        }
    }
}
