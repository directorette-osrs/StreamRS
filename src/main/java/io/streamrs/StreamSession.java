package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.streamrs.DeliveryProtocol.Batch;
import io.streamrs.DeliveryQueue.Partition;
import io.streamrs.DeliveryProtocol.ReceiptResponse;
import io.streamrs.DeliveryProtocol.Record;
import io.streamrs.LocalState.Approval;
import io.streamrs.ObservationType.EvidenceAction;
import io.streamrs.StreamRsConfig.ScreenshotChatVisibility;
import static io.streamrs.DeliveryQueue.*;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

// This object's monitor guards all mutable state here and in its DeliveryQueue. Network and capture
// callbacks take it before touching either; no other lock is taken while it is held.
final class StreamSession
{
    static final long MINUTE = TimeUnit.MINUTES.toNanos(1);
    private static final long HOUR = TimeUnit.HOURS.toNanos(1);
    static final long BATCH_DELAY = TimeUnit.SECONDS.toNanos(5);
    private static final long SCREENSHOT_DEADLINE = TimeUnit.SECONDS.toNanos(1);
    private static final int CONFIG_RECEIPT_RESERVE = 16;
    private static final String PLUGIN_VERSION = java.util.ResourceBundle.getBundle("io.streamrs.release").getString("version");

    private final LocalState store;
    private final DeliveryJournal journal;
    private final OkHttpClient http;
    private final Clock clock;
    private final LongSupplier ticker;
    private final Function<String, URI> endpoint;
    private final Consumer<String> diagnostics;
    private final DeliveryQueue queue;
    private final Map<String, String> knownNonces = new java.util.LinkedHashMap<>();
    private final ReportingAggregates aggregates = new ReportingAggregates();
    private final RateWindow observations = new RateWindow(MINUTE, 180);
    private final RateWindow attempts = new RateWindow(MINUTE, 60);
    private final RateWindow outbound = new RateWindow(HOUR, 16 * 1024 * 1024);
    private final RateWindow captureMinute = new RateWindow(MINUTE, 2);
    private final RateWindow captureHour = new RateWindow(HOUR, 20);
    private final RateWindow screenshotMinute = new RateWindow(MINUTE, 2);
    private final RateWindow screenshotHour = new RateWindow(HOUR, 20);
    private Set<String> enabledCategories = Set.of();
    private ScreenshotChatVisibility screenshotVisibility = ScreenshotChatVisibility.HIDE_SPLIT_PMS;
    private PendingScreenshot pendingScreenshot;
    private URI configUrl;
    private EventConfig active;
    private EventConfig pending;
    private byte[] pendingBytes;
    private Long pendingReceiptAccount;
    private Call fetch;
    private Call upload;
    private LiveSocket socket;
    private Batch awaiting;
    private long sentGeneration;
    private long socketDeadline;
    private final RateWindow offers = new RateWindow(MINUTE, 60);
    private Long account;
    private String accountName;
    private UUID sessionId;
    private long sequence;
    private long activationGeneration;
    private long gapsReported;
    private long configFailures;
    private long admitted;
    private long submissionAttempts;
    private long submittedBytes;
    private Instant lastAcknowledgment;
    private boolean lootTrackerActive;
    private boolean running;
    private boolean storeOpen;
    private String status = "";

    StreamSession(LocalState store, OkHttpClient http, Clock clock, LongSupplier ticker)
    {
        this(store, http, clock, ticker, Wire::endpoint);
    }

    StreamSession(LocalState store, OkHttpClient http, Clock clock, LongSupplier ticker,
        Function<String, URI> endpoint)
    {
        this(store, http, clock, ticker, endpoint, message -> {});
    }

    StreamSession(LocalState store, OkHttpClient http, Clock clock, LongSupplier ticker,
        Function<String, URI> endpoint, Consumer<String> diagnostics)
    {
        this.store = store;
        this.journal = new DeliveryJournal(store.directory());
        this.queue = new DeliveryQueue(store, journal, clock, ticker, diagnostics, this::cancelUpload);
        this.http = http;
        this.clock = clock;
        this.ticker = ticker;
        this.endpoint = endpoint;
        this.diagnostics = diagnostics;
    }

    static StreamSession production(LocalState store, OkHttpClient runeLiteHttp)
    {
        return scheduled(store, httpClient(runeLiteHttp.newBuilder()).build(), Wire::endpoint, message -> {});
    }

    static OkHttpClient.Builder httpClient(OkHttpClient.Builder builder)
    {
        return builder.cache(null).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS);
    }

    static StreamSession scheduled(LocalState store, OkHttpClient http, Function<String, URI> endpoint,
        Consumer<String> diagnostics)
    {
        StreamSession session = new StreamSession(store, http, Clock.systemUTC(), System::nanoTime, endpoint,
            diagnostics);
        var worker = Executors.newSingleThreadScheduledExecutor(task ->
        {
            Thread thread = new Thread(task, "streamrs-delivery");
            thread.setDaemon(true);
            return thread;
        });
        worker.scheduleWithFixedDelay(session::pump, 0, 200, TimeUnit.MILLISECONDS);
        return session;
    }

    synchronized void start()
    {
        if (running)
        {
            return;
        }
        running = true;
        diagnostics.accept("plugin enabled.");
        try
        {
            journal.open();
            store.reload();
            storeOpen = true;
        }
        catch (IOException | IllegalArgumentException e)
        {
            try
            {
                journal.close();
            }
            catch (IOException closeError)
            {
                e.addSuppressed(closeError);
            }
            queue.unavailable("Could not open the local delivery queue. Sharing is paused.");
            return;
        }
        configUrl = null;
        active = null;
        clearPending();
        knownNonces.clear();
        queue.reset();
        if (!store.eventUrl().isBlank())
        {
            try
            {
                configUrl = endpoint.apply(store.eventUrl());
                byte[] bytes = store.cachedConfig();
                if (bytes.length > 0)
                {
                    active = EventConfig.parse(bytes, endpoint);
                    knownNonces.put(active.nonce, active.fingerprint);
                }
            }
            catch (IOException | IllegalArgumentException e)
            {
                status = "Saved event settings could not be loaded.";
            }
        }
        queue.recover(urlText(configUrl), active, screenshotVisibility);
        // Commit expiry and revocation before any account can resume delivery.
        queue.persist();
        refresh();
    }

    synchronized void suspend()
    {
        finishCurrentAggregates(active, clock.instant());
        running = false;
        cancelFetch();
        cancelUpload();
        setAccount(null, null);
        if (storeOpen)
        {
            queue.persist();
            try
            {
                journal.close();
            }
            catch (IOException e)
            {
                diagnostics.accept("could not close the local delivery queue.");
            }
            storeOpen = false;
        }
    }

    synchronized void setEventUrl(String input)
    {
        if (!running || !storeOpen)
        {
            return;
        }
        URI url;
        try
        {
            url = input.isBlank() ? null : endpoint.apply(input.strip());
        }
        catch (IllegalArgumentException e)
        {
            status = e.getMessage();
            return;
        }
        if (!java.util.Objects.equals(urlText(configUrl), urlText(url)))
        {
            cancelFetch();
            cancelUpload();
            try
            {
                store.setEventUrl(urlText(url));
            }
            catch (IOException e)
            {
                status = "Could not save the event URL.";
                return;
            }
            aggregates.clear();
            queue.discardAll();
            queue.persist();
            knownNonces.clear();
            configUrl = url;
            active = null;
            activationGeneration++;
            clearPending();
            status = "";
        }
        refresh();
    }

    synchronized void refresh()
    {
        if (!running || !storeOpen || configUrl == null)
        {
            return;
        }
        cancelFetch();
        status = "Loading event config…";
        diagnostics.accept(status);
        fetch = http.newCall(new Request.Builder().url(configUrl.toASCIIString())
            .header("Accept", "application/json").get().build());
        fetch.enqueue(new Callback()
        {
            @Override
            public void onFailure(Call call, IOException error)
            {
                finishFetch(call, null, null, "Could not fetch event config.");
            }

            @Override
            public void onResponse(Call call, Response response)
            {
                try (Response closeable = response)
                {
                    byte[] bytes = readJson(closeable, EventConfig.MAX_CONFIG_BYTES);
                    finishFetch(call, EventConfig.parse(bytes, endpoint), bytes, null);
                }
                catch (IOException | IllegalArgumentException e)
                {
                    finishFetch(call, null, null, "Event config was invalid or unavailable.");
                }
            }
        });
    }

    private synchronized void finishFetch(Call call, EventConfig config, byte[] bytes, String failure)
    {
        if (fetch != call)
        {
            return;
        }
        fetch = null;
        if (failure != null)
        {
            configFailures++;
            status = failure;
            diagnostics.accept(status);
            return;
        }
        applyConfig(config, bytes, true);
        queue.persist();
    }

    private ConfigOutcome applyConfig(EventConfig config, byte[] bytes, boolean refresh)
    {
        String prior = active != null && active.nonce.equals(config.nonce)
            ? active.fingerprint : knownNonces.get(config.nonce);
        if (prior != null && !prior.equals(config.fingerprint))
        {
            configFailures++;
            status = "The event reused a config nonce with different rules.";
            diagnostics.accept(status);
            return ConfigOutcome.NONCE_CONFLICT;
        }
        if (active != null && active.nonce.equals(config.nonce))
        {
            if (refresh)
            {
                status = pending == null ? "" : "Review sharing to authorize the pending config.";
                resumePausedPartition();
            }
            return ConfigOutcome.ACTIVE;
        }
        // Retain a bounded history of nonce fingerprints for this selected URL.
        if (prior == null && knownNonces.size() >= 256)
        {
            knownNonces.remove(knownNonces.keySet().iterator().next());
        }
        knownNonces.put(config.nonce, config.fingerprint);
        if (active != null)
        {
            Approval approval = approval(active);
            Set<String> reviewed = approval == null ? active.categories : approval.permissions.keySet();
            Set<String> containers = approval == null ? active.containerEvidence : approval.containerScope;
            boolean sameBinding = sameReceiver(active, config);
            if (!sameBinding || !reviewed.containsAll(config.categories)
                || !containers.containsAll(config.containerEvidence))
            {
                // Same destination with a valid approval: settings decide the new categories, not a new review.
                if (sameBinding && approval != null && !store.requiresReview(key(active)))
                {
                    Partition current = partition(active);
                    if (current == null || !current.reapprove)
                    {
                        pending = config;
                        pendingBytes = bytes;
                        pendingReceiptAccount = null;
                        Map<String, Boolean> widened = new HashMap<>();
                        config.categories.forEach(category -> widened.put(category, approval.permissions.containsKey(category)
                            ? approval.allows(category) : enabledCategories.contains(category)));
                        approve(new View(), approval.expires, widened);
                        if (pending == null)
                        {
                            return ConfigOutcome.ACTIVE;
                        }
                    }
                }
                if (pending == null || !pending.fingerprint.equals(config.fingerprint))
                {
                    pending = config;
                    pendingBytes = bytes;
                    pendingReceiptAccount = null;
                }
                if (!refresh)
                {
                    pendingReceiptAccount = account;
                }
                status = !sameBinding ? "The event is requesting approval for a new catalog, receiver or event ID."
                    : "The event is requesting approval for additional sharing categories or evidence.";
                diagnostics.accept(status);
                return sameBinding ? ConfigOutcome.PENDING_SCOPE : ConfigOutcome.PENDING_BINDING;
            }
        }
        queue.configToSave = bytes;
        status = "";
        activate(config);
        clearPending();
        resumePausedPartition();
        diagnostics.accept("config loaded (" + config.nonce + ").");
        if (approval(config) == null)
        {
            diagnostics.accept(account == null ? "sharing is off. Log into OSRS and select Review sharing."
                : "sharing is off. Select Review sharing to approve categories.");
        }
        return ConfigOutcome.ACTIVE;
    }

    private void clearPending()
    {
        pending = null;
        pendingBytes = null;
        pendingReceiptAccount = null;
    }

    private void resumePausedPartition()
    {
        Partition partition = partition(active);
        if (partition != null && !partition.reapprove)
        {
            partition.paused = false;
        }
    }

    private void activate(EventConfig config)
    {
        if (active != null && sameReceiver(active, config))
        {
            finishCurrentAggregates(config, clock.instant());
        }
        aggregates.clear();
        active = config;
        activationGeneration++;
        for (Partition partition : queue.partitions.values())
        {
            partition.records.removeIf(record -> record.heartbeat && !record.attempted
                && !config.nonce.equals(record.value.get("configNonce").getAsString()));
            partition.batch = null;
            partition.heartbeatAt = ticker.getAsLong() + MINUTE;
        }
        queue.dirty = true;
    }

    private static boolean sameReceiver(EventConfig left, EventConfig right)
    {
        return left.catalogVersion == right.catalogVersion
            && left.eventId.equals(right.eventId) && urlText(left.uploadUrl).equals(urlText(right.uploadUrl));
    }

    private static String urlText(URI uri)
    {
        return uri == null ? "" : uri.toASCIIString();
    }

    synchronized void setAccount(Long key, String name)
    {
        accountName = name;
        if (!java.util.Objects.equals(account, key))
        {
            finishCurrentAggregates(active, clock.instant());
            cancelUpload();
            aggregates.clear();
            account = key;
            sessionId = key == null ? null : UUID.randomUUID();
            sequence = 0;
            if (key != null && active != null && approval(active) == null)
            {
                diagnostics.accept("sharing is off for this account. Select Review sharing to approve categories.");
            }
        }
    }

    synchronized View view()
    {
        return new View();
    }

    private String connection(Partition partition)
    {
        if (active == null || !EventConfig.isSocket(active.uploadUrl))
        {
            return "";
        }
        String state = socket == null ? (partition != null && partition.failures > 0 ? "retrying" : "offline")
            : !socket.ready() ? "connecting" : awaiting == null ? "connected" : "waiting for receipts";
        return "\nWebSocket " + state;
    }

    synchronized void approve(View view, Instant expires)
    {
        EventConfig offered = pending == null ? active : pending;
        if (account == null || !account.equals(view.account) || offered == null || offered != view.offered)
        {
            status = "Account or event changed. Review the current offer.";
            return;
        }
        approve(view, expires, permissionsFor(offered));
    }

    synchronized boolean categoryEnabled(String category)
    {
        return enabledCategories.contains(category);
    }

    /** Settings are the only source of category choices; the server never changes them. */
    private Map<String, Boolean> permissionsFor(EventConfig offered)
    {
        Map<String, Boolean> permissions = new HashMap<>();
        offered.categories.forEach(category -> permissions.put(category, enabledCategories.contains(category)));
        return permissions;
    }

    /** Applies the player's plugin settings. Changes to an approved event are reported like any permission change. */
    synchronized void setEnabledCategories(Set<String> categories)
    {
        if (categories.equals(enabledCategories))
        {
            return;
        }
        enabledCategories = Set.copyOf(categories);
        Approval approval = approval(active);
        if (approval == null)
        {
            return;
        }
        View view = new View();
        for (Map.Entry<String, Boolean> entry : new java.util.TreeMap<>(approval.permissions).entrySet())
        {
            boolean allowed = enabledCategories.contains(entry.getKey());
            if (entry.getValue() != allowed)
            {
                setPermission(view, entry.getKey(), allowed);
            }
        }
    }

    synchronized void approve(View view, Instant expires, Map<String, Boolean> permissions)
    {
        EventConfig offered = pending == null ? active : pending;
        if (!running || !storeOpen || account == null || !account.equals(view.account) || offered == null || offered != view.offered
            || !expires.isAfter(clock.instant()) || !offered.categories.equals(permissions.keySet()))
        {
            status = "Account or event changed. Review the current offer.";
            return;
        }
        String key = key(offered);
        Approval previous = store.approval(key);
        Set<String> containers = new HashSet<>(offered.containerEvidence);
        if (previous != null && previous.selection.equals(store.selection()))
        {
            previous.containerScope.stream().filter(permissions::containsKey).forEach(containers::add);
        }
        Approval next = new Approval(previous == null ? UUID.randomUUID() : previous.participant, expires, permissions,
            previous == null ? 1 : previous.sequence + 1, store.selection(), containers, true);
        cancelUpload();
        Map<String, Partition> previousPartitions = new HashMap<>(queue.partitions);
        Partition old = queue.partitions.get(key);
        boolean replacesBinding = active != null && !sameReceiver(active, offered);
        boolean windowsStillApproved = !replacesBinding && !queue.failed && approval(active) != null
            && old != null && !old.reapprove;
        if (replacesBinding)
        {
            queue.partitions.clear();
        }
        Partition partition = newPartition(next, offered);
        if (old != null && !old.reapprove && previous != null && previous.validAt(clock.instant())
            && !queue.stopped.contains(key))
        {
            partition.records.addAll(old.records);
            partition.configReceipts.addAll(old.configReceipts);
        }
        if (previous != null && previous.validAt(clock.instant()) && previous.selection.equals(store.selection())
            && previous.permissions.keySet().stream().anyMatch(category -> previous.allows(category) && !next.allows(category)))
        {
            queue.fenceRevocation(key, previous);
            queue.purgeAggregateGaps(partition);
        }
        queue.partitions.put(key, partition);
        queue.purgeObservations(partition);
        snapshot(partition);
        if (pending != null && account.equals(pendingReceiptAccount) && !partition.reapprove)
        {
            enqueueConfigReceipt(partition, pending.nonce, pending.nonce, ConfigOutcome.ACTIVE);
        }
        if (!queue.persist(key, next, partition.reapprove, pendingBytes))
        {
            queue.partitions.clear();
            queue.partitions.putAll(previousPartitions);
            return;
        }
        if (replacesBinding)
        {
            previousPartitions.values().forEach(queue::countDiscarded);
        }
        if (!windowsStillApproved || !previous.validAt(clock.instant()))
        {
            aggregates.clear();
        }
        else
        {
            aggregates.retainAllowed(next);
        }
        if (pending != null)
        {
            activate(pending);
            clearPending();
        }
        if (!partition.reapprove)
        {
            status = "";
        }
        String allowed = next.permissions.keySet().stream().filter(next::allows).collect(Collectors.joining(", "));
        diagnostics.accept(allowed.isEmpty() ? "approval saved. All categories are blocked."
            : "sharing approved for " + allowed + ".");
    }

    synchronized void setPermission(View view, String category, boolean allowed)
    {
        if (!current(view))
        {
            return;
        }
        Approval approval = approval(active);
        if (approval == null || !approval.permissions.containsKey(category) || approval.allows(category) == allowed)
        {
            return;
        }
        String key = key(active);
        Partition partition = queue.partitions.get(key);
        if (store.requiresReview(key) || partition != null && partition.reapprove)
        {
            return;
        }
        long revision = approval.sequence + (partition == null ? 2 : 1);
        Map<String, Boolean> permissions = new HashMap<>(approval.permissions);
        permissions.put(category, allowed);
        Approval next = new Approval(approval.participant, approval.expires, permissions, revision, approval.selection,
            approval.containerScope, approval.identity);
        cancelUpload();
        if (!allowed)
        {
            queue.fenceRevocation(key, approval);
        }
        Partition previous = partition;
        if (partition == null)
        {
            partition = newPartition(new Approval(approval.participant, approval.expires, approval.permissions,
                revision - 1, approval.selection, approval.containerScope, approval.identity), active);
            queue.partitions.put(key, partition);
            snapshot(partition);
        }
        else
        {
            partition = newPartition(next, active);
            partition.records.addAll(previous.records);
            partition.configReceipts.addAll(previous.configReceipts);
            partition.heartbeatAt = previous.heartbeatAt;
            partition.gap = previous.gap;
            partition.aggregateGap = previous.aggregateGap;
            partition.omitted = previous.omitted;
            queue.partitions.put(key, partition);
        }
        partition.approval = next;
        if (!allowed)
        {
            aggregates.retainAllowed(next);
            queue.purgeAggregateGaps(partition);
            queue.purgeObservations(partition);
        }
        JsonObject change = Wire.message("permission_change", clock.instant());
        change.addProperty("permissionSeq", next.sequence);
        change.addProperty("category", category);
        change.addProperty("allowed", allowed);
        appendPermission(partition, change);
        if (queue.persist(key, next, partition.reapprove, null))
        {
            diagnostics.accept(category + " sharing " + (allowed ? "allowed." : "blocked."));
        }
        else if (previous == null)
        {
            queue.partitions.remove(key);
        }
        else
        {
            queue.partitions.put(key, previous);
        }
    }

    synchronized void stopSharing(View view)
    {
        if (!current(view) || approval(active) == null)
        {
            return;
        }
        String key = key(active);
        Approval previous = store.approval(key);
        cancelUpload();
        aggregates.clear();
        queue.fenceRevocation(key, previous);
        queue.countDiscarded(queue.partitions.remove(key));
        queue.dirty = true;
        if (queue.persist(key, new Approval(previous.participant, Instant.EPOCH, previous.permissions,
            previous.sequence + 1, previous.selection, previous.containerScope, previous.identity), false, null))
        {
            status = "Sharing stopped. Queued data cleared.";
        }
    }

    private boolean current(View view)
    {
        return running && account != null && account.equals(view.account) && active != null && view.active != null
            && urlText(configUrl).equals(view.configUrl) && sameReceiver(active, view.active);
    }

    private String key(EventConfig config)
    {
        return LocalState.binding(account, configUrl, config);
    }

    private Approval approval(EventConfig config)
    {
        if (!running || !storeOpen || config == null || account == null)
        {
            return null;
        }
        String key = key(config);
        if (queue.stopped.contains(key))
        {
            return null;
        }
        Approval approval = store.approval(key);
        return queue.current(approval) && approval.permissions.keySet().containsAll(config.categories)
            && approval.containerScope.containsAll(config.containerEvidence)
            ? approval : null;
    }

    private Partition newPartition(Approval approval, EventConfig config)
    {
        return new Partition(approval, account, urlText(configUrl), config.eventId, urlText(config.uploadUrl),
            ticker.getAsLong() + MINUTE);
    }

    private Partition partition(EventConfig config)
    {
        return config == null || account == null ? null : queue.partitions.get(key(config));
    }

    private void snapshot(Partition partition)
    {
        JsonObject snapshot = Wire.message("permission_snapshot", clock.instant());
        snapshot.addProperty("permissionSeq", partition.approval.sequence);
        JsonObject categories = new JsonObject();
        partition.approval.permissions.forEach(categories::addProperty);
        snapshot.add("categories", categories);
        appendPermission(partition, snapshot);
    }

    private void appendPermission(Partition partition, JsonObject message)
    {
        Record record = new Record(message, ticker.getAsLong());
        if (queue.count() >= MAX_RECORDS || queue.bytes() + record.bytes > MAX_QUEUE_BYTES)
        {
            requireReapproval(partition, "Permission queue full. Review sharing to resume.");
            return;
        }
        partition.records.add(record);
        queue.dirty = true;
    }

    /** Applying a config can replace the partition, for example when settings widen an approval. */
    private Partition receiptPartition(Partition sent)
    {
        Partition current = partition(active);
        return current == null ? sent : current;
    }

    private void enqueueConfigReceipt(Partition partition, String candidateNonce, String activeNonce, ConfigOutcome outcome)
    {
        String key = Wire.digest(Wire.bytes(outcome.name() + "|" + activeNonce + "|"
            + (candidateNonce == null ? "" : candidateNonce)));
        if (partition.configReceipts.contains(key)
            || partition.records.stream().filter(record -> record.configReceipt).count() >= CONFIG_RECEIPT_RESERVE
            || queue.count() >= MAX_RECORDS - PERMISSION_RESERVE + CONFIG_RECEIPT_RESERVE
            || queue.bytes() + 512 > MAX_OBSERVATION_BYTES + CONFIG_RECEIPT_RESERVE * 512)
        {
            return;
        }
        JsonObject message = Wire.message("config_receipt", clock.instant());
        if (candidateNonce != null)
        {
            message.addProperty("candidateConfigNonce", candidateNonce);
        }
        message.addProperty("activeConfigNonce", activeNonce);
        message.addProperty("outcome", outcome.wireName);
        if (outcome.reason != null)
        {
            message.addProperty("reason", outcome.reason);
        }
        if (partition.configReceipts.size() == CONFIG_RECEIPT_HISTORY)
        {
            partition.configReceipts.remove(partition.configReceipts.iterator().next());
        }
        partition.configReceipts.add(key);
        partition.records.add(new Record(message, ticker.getAsLong()));
        queue.dirty = true;
    }

    private void requireReapproval(Partition partition, String reason)
    {
        aggregates.clear();
        cancelUpload();
        partition.reapprove = true;
        partition.batch = null;
        status = reason;
    }

    void observe(long sourceAccount, String messageType, String message)
    {
        observe(sourceAccount, messageType, message, null);
    }

    void observe(long sourceAccount, String messageType, String message, ScreenshotSource screenshots)
    {
        if (wants(sourceAccount, ObservationType.GAME_MESSAGE))
        {
            JsonObject fields = EventConfig.gameMessage(messageType, message);
            if (fields != null)
            {
                observe(sourceAccount, ObservationType.GAME_MESSAGE, fields, screenshots, null);
            }
        }
    }

    synchronized void setLootTrackerActive(boolean active)
    {
        lootTrackerActive = active;
    }

    synchronized boolean isLootTrackerActive()
    {
        return lootTrackerActive;
    }

    synchronized boolean wants(long sourceAccount, ObservationType type)
    {
        Approval approval = approval(active);
        return account != null && account == sourceAccount && approval != null && approval.allows(type.category)
            && active.requests(type);
    }

    void observe(long sourceAccount, ObservationType type, JsonObject fields)
    {
        observe(sourceAccount, type, fields, null, null);
    }

    void observe(long sourceAccount, ObservationType type, JsonObject fields, ScreenshotSource screenshots,
        Function<EvidenceAction, JsonObject> containers)
    {
        EventConfig config;
        Partition partition;
        UUID originSession;
        long permission;
        synchronized (this)
        {
            if (!wants(sourceAccount, type))
            {
                return;
            }
            config = active;
            partition = partition(config);
            Approval approval = approval(config);
            if (queue.failed || partition == null || partition.reapprove || partition.paused)
            {
                return;
            }
            permission = approval.sequence;
            originSession = sessionId;
        }
        EventConfig.Match matches = config.evaluate(type, fields);
        JsonObject outputs = matches.outputs;
        if (outputs.size() == 0 && matches.aggregates.isEmpty())
        {
            return;
        }
        synchronized (this)
        {
            Approval approval = approval(active);
            if (config != active || sessionId != originSession || approval == null || !approval.allows(type.category)
                || approval.sequence != permission || partition(config) != partition || partition.reapprove
                || partition.paused || queue.failed)
            {
                return;
            }
            long now = ticker.getAsLong();
            Instant observedAt = clock.instant();
            finishAggregates(config, partition, approval, observedAt, now);
            aggregates.add(type, matches.aggregates, observedAt);
            if (outputs.size() == 0)
            {
                return;
            }
            if (!observations.allows(now, 1) || queue.count() >= MAX_RECORDS - PERMISSION_RESERVE)
            {
                queue.recordDrop(partition);
                return;
            }
            JsonObject observation = Wire.message("observation", observedAt);
            observation.addProperty("eventType", type.key);
            observation.addProperty("sessionId", originSession.toString());
            observation.addProperty("sequence", sequence + 1);
            observation.addProperty("permissionSeq", permission);
            observation.addProperty("matchedConfigNonce", config.nonce);
            JsonArray rules = new JsonArray();
            outputs.entrySet().forEach(rule -> rules.add(rule.getKey()));
            observation.add("matchingRuleIds", rules);
            observation.add("outputs", outputs);
            observation.add("evidence", new JsonArray());
            Record record = new Record(observation, now);
            if (queue.bytes() + record.bytes > MAX_OBSERVATION_BYTES)
            {
                queue.recordDrop(partition);
                return;
            }
            sequence++;
            admitted++;
            observations.charge(now, 1);
            partition.records.add(record);
            queue.dirty = true;
            for (EvidenceAction action : List.of(EvidenceAction.EQUIPMENT, EvidenceAction.INVENTORY))
            {
                if (matches.actions.contains(action) && approval.allows(action.category))
                {
                    try
                    {
                        JsonObject snapshot = containers == null ? null : containers.apply(action);
                        if (snapshot != null && queue.bytes() + Wire.bytes(snapshot.toString()).length + 1 <= MAX_OBSERVATION_BYTES)
                        {
                            record.addEvidence(snapshot);
                        }
                    }
                    catch (RuntimeException e)
                    {
                        reportDiagnostic(action.key + " evidence omitted: the container could not be copied.");
                    }
                }
            }
            if (matches.actions.contains(EvidenceAction.SCREENSHOT) && approval.allows(ObservationType.SCREENSHOTS))
            {
                requestScreenshot(config, partition, record, originSession, permission, now, screenshots,
                    matches.actions.contains(EvidenceAction.WATERMARK));
            }
        }
    }

    private void requestScreenshot(EventConfig config, Partition partition, Record record, UUID originSession,
        long permission, long now, ScreenshotSource source, boolean watermark)
    {
        if (source == null || pendingScreenshot != null || !captureMinute.allows(now, 1) || !captureHour.allows(now, 1))
        {
            reportDiagnostic(source == null ? "screenshot omitted: capture was unavailable."
                : pendingScreenshot != null ? "screenshot omitted: a capture was already pending."
                : "screenshot omitted: the capture budget was spent.");
            queue.recordOmission(partition);
            return;
        }
        captureMinute.charge(now, 1);
        captureHour.charge(now, 1);
        record.awaitingScreenshot = true;
        PendingScreenshot capture = new PendingScreenshot(config, partition, record, originSession, permission);
        pendingScreenshot = capture;
        try
        {
            source.request(screenshotVisibility, watermark ? record.value.get("id").getAsString() : null,
                () -> screenshotAllowed(capture), image -> finishScreenshot(capture, image));
        }
        catch (RuntimeException error)
        {
            reportDiagnostic("screenshot omitted: the capture could not be scheduled.");
            finishScreenshot(capture, null);
        }
    }

    void reportDiagnostic(String message)
    {
        diagnostics.accept(message);
    }

    private synchronized boolean screenshotAllowed(PendingScreenshot capture)
    {
        Approval approval = approval(active);
        return !queue.failed && capture.record.awaitingScreenshot && capture.config == active && capture.session == sessionId
            && approval != null && approval.sequence == capture.permission && approval.allows(ObservationType.SCREENSHOTS)
            && partition(active) == capture.partition && !capture.partition.reapprove
            && ticker.getAsLong() - capture.record.queuedAt < SCREENSHOT_DEADLINE;
    }

    private synchronized void finishScreenshot(PendingScreenshot capture, byte[] image)
    {
        if (pendingScreenshot != capture)
        {
            return;
        }
        pendingScreenshot = null;
        if (!capture.record.awaitingScreenshot)
        {
            return;
        }
        if (screenshotAllowed(capture) && image != null && image.length > 0 && image.length <= DeliveryProtocol.MAX_SCREENSHOT_BYTES
            && capture.record.bytes + image.length + 2048 <= DeliveryProtocol.MAX_SUBMISSION_BYTES
            && queue.bytes() + image.length + 256 <= MAX_OBSERVATION_BYTES)
        {
            capture.record.attachScreenshot(image, screenshotVisibility);
        }
        else
        {
            queue.recordOmission(capture.partition);
        }
        capture.record.awaitingScreenshot = false;
        queue.dirty = true;
    }

    synchronized void setScreenshotChatVisibility(ScreenshotChatVisibility visibility)
    {
        if (visibility != screenshotVisibility)
        {
            screenshotVisibility = visibility;
            Partition partition = partition(active);
            if (partition != null && partition.batch != null && partition.batch.screenshots > 0)
            {
                cancelUpload();
            }
            queue.partitions.values().forEach(queue::purgeScreenshots);
            queue.dirty = true;
        }
    }

    private void finishCurrentAggregates(EventConfig consentConfig, Instant time)
    {
        Approval approval = approval(consentConfig);
        Partition partition = partition(active);
        if (!queue.failed && approval != null && partition != null && !partition.reapprove)
        {
            finishAggregates(active, partition, approval, time, ticker.getAsLong());
        }
    }

    private void finishAggregates(EventConfig config, Partition partition, Approval approval, Instant time, long now)
    {
        if (!approval.validAt(time))
        {
            return;
        }
        aggregates.finish(time, config.nonce, approval, message ->
        {
            Record record = new Record(message, now);
            if (!queue.hasRoom(record.bytes))
            {
                queue.recordAggregateDrop(partition);
                return;
            }
            partition.records.add(record);
            queue.dirty = true;
        });
    }

    synchronized void pump()
    {
        if (!running || !storeOpen)
        {
            return;
        }
        if (pendingScreenshot != null && pendingScreenshot.record.awaitingScreenshot && !screenshotAllowed(pendingScreenshot))
        {
            reportDiagnostic("screenshot omitted: the capture expired or sharing changed.");
            pendingScreenshot.record.awaitingScreenshot = false;
            queue.recordOmission(pendingScreenshot.partition);
            queue.dirty = true;
        }
        Approval approval = approval(active);
        if (approval == null)
        {
            cancelUpload();
            aggregates.clear();
        }
        Instant now = clock.instant();
        queue.partitions.values().removeIf(partition ->
        {
            if (partition.approval.validAt(now))
            {
                return false;
            }
            queue.countDiscarded(partition);
            queue.dirty = true;
            return true;
        });
        Partition activePartition = partition(active);
        if (!queue.failed && approval != null && approval.validAt(now) && activePartition != null
            && !activePartition.paused && !activePartition.reapprove)
        {
            finishAggregates(active, activePartition, approval, now, ticker.getAsLong());
        }
        if (!queue.persist() || queue.failed)
        {
            return;
        }
        if (approval == null || upload != null)
        {
            return;
        }
        String key = key(active);
        if (store.requiresReview(key))
        {
            return;
        }
        Partition partition = queue.partitions.get(key);
        if (partition == null)
        {
            Approval resumed = new Approval(approval.participant, approval.expires, approval.permissions,
                approval.sequence + 1, approval.selection, approval.containerScope, approval.identity);
            partition = newPartition(resumed, active);
            queue.partitions.put(key, partition);
            snapshot(partition);
            if (!queue.persist(key, resumed, partition.reapprove, null))
            {
                queue.partitions.remove(key);
            }
            return;
        }
        long elapsed = ticker.getAsLong();
        if (elapsed - partition.heartbeatAt >= 0 && approval.permissions.containsValue(true)
            && !partition.paused && !partition.reapprove && partition.records.stream().noneMatch(record -> record.heartbeat)
            && queue.hasRoom(512))
        {
            JsonObject heartbeat = Wire.message("heartbeat", now);
            heartbeat.addProperty("pluginVersion", PLUGIN_VERSION);
            heartbeat.addProperty("configNonce", active.nonce);
            if (active.requests(ObservationType.ACTIVITY_LOOT) && approval.allows(ObservationType.ACTIVITY_LOOT.category))
            {
                heartbeat.addProperty("lootTrackerActive", lootTrackerActive);
            }
            partition.records.add(new Record(heartbeat, elapsed));
            partition.heartbeatAt = elapsed + MINUTE;
            queue.dirty = true;
        }
        if (partition.paused || partition.reapprove || elapsed - partition.retryAt < 0 && partition.failures > 0)
        {
            return;
        }
        if (EventConfig.isSocket(active.uploadUrl))
        {
            if (!approval.permissions.containsValue(true) && partition.records.isEmpty())
            {
                closeSocket();
                return;
            }
            if (socket == null)
            {
                socket = new LiveSocket(this);
                socketDeadline = elapsed + TimeUnit.SECONDS.toNanos(15);
                socket.connect(active.uploadUrl);
                return;
            }
            if (!socket.ready() || awaiting != null)
            {
                if (elapsed - socketDeadline >= 0)
                {
                    disconnected(socket, "no reply within 15 seconds");
                }
                return;
            }
        }
        if ((partition.gap > 0 || partition.aggregateGap > 0 || partition.omitted > 0)
            && queue.hasRoom(512))
        {
            JsonObject gap = Wire.message("gap_report", now);
            gap.addProperty("observationsDropped", partition.gap);
            gap.addProperty("attachmentsOmitted", partition.omitted);
            if (partition.aggregateGap > 0)
            {
                gap.addProperty("aggregateSummariesDropped", partition.aggregateGap);
            }
            partition.records.add(new Record(gap, elapsed));
            queue.dirty = true;
            partition.gap = 0;
            partition.aggregateGap = 0;
            partition.omitted = 0;
        }
        if (partition.records.isEmpty() || elapsed - partition.records.get(0).queuedAt < BATCH_DELAY
            && partition.records.size() < 64)
        {
            return;
        }
        if (partition.batch == null || !partition.batch.nonce.equals(active.nonce))
        {
            if (accountName == null || !account.equals(partition.owner()))
            {
                return;
            }
            partition.batch = DeliveryProtocol.prepare(active, approval.participant, partition.owner(), accountName,
                partition.records, now);
        }
        Batch batch = partition.batch;
        if (batch == null || !attempts.allows(elapsed, 1) || !outbound.allows(elapsed, batch.bytes)
            || !screenshotMinute.allows(elapsed, batch.screenshots) || !screenshotHour.allows(elapsed, batch.screenshots))
        {
            return;
        }
        batch.members.forEach(record -> record.attempted = true);
        queue.dirty = true;
        if (!queue.persist() || !approval.validAt(clock.instant()))
        {
            return;
        }
        attempts.charge(elapsed, 1);
        outbound.charge(elapsed, (int) batch.bytes);
        submissionAttempts++;
        submittedBytes += batch.bytes;
        if (batch.screenshots > 0)
        {
            screenshotMinute.charge(elapsed, batch.screenshots);
            screenshotHour.charge(elapsed, batch.screenshots);
        }
        if (socket != null)
        {
            awaiting = batch;
            sentGeneration = activationGeneration;
            socketDeadline = elapsed + TimeUnit.SECONDS.toNanos(15);
            socket.send(batch.text);
            return;
        }
        dispatch(partition, batch, activationGeneration);
    }

    private void dispatch(Partition partition, Batch batch, long generation)
    {
        upload = http.newCall(new Request.Builder().url(active.uploadUrl.toASCIIString())
            .header("Accept", "application/json").post(batch.bodyForAttempt()).build());
        upload.enqueue(new Callback()
        {
            @Override
            public void onFailure(Call call, IOException error)
            {
                finishUpload(call, partition, batch, null, null, generation, 0, false);
            }

            @Override
            public void onResponse(Call call, Response response)
            {
                try (Response closeable = response)
                {
                    int code = closeable.code();
                    if (code != 200)
                    {
                        finishUpload(call, partition, batch, null, null, generation,
                            retryAfter(closeable.header("Retry-After")),
                            code != 429 && (code < 500 || code >= 600));
                        return;
                    }
                    ReceiptResponse receipts = DeliveryProtocol.receipts(batch,
                        readJson(closeable, DeliveryProtocol.MAX_RESPONSE_BYTES));
                    EventConfig replacement = replacement(receipts.replacement);
                    finishUpload(call, partition, batch, receipts, replacement, generation, 0, false);
                }
                catch (IOException | IllegalArgumentException e)
                {
                    finishUpload(call, partition, batch, null, null, generation, 0, false);
                }
            }
        });
    }

    private synchronized void finishUpload(Call call, Partition partition, Batch batch, ReceiptResponse response,
        EventConfig replacement, long generation, long delay, boolean pause)
    {
        if (upload != call)
        {
            return;
        }
        upload = null;
        complete(partition, batch, response, replacement, generation, delay, pause);
    }

    private void complete(Partition partition, Batch batch, ReceiptResponse response,
        EventConfig replacement, long generation, long delay, boolean pause)
    {
        if (approval(active) == null || partition(active) != partition)
        {
            return;
        }
        if (pause)
        {
            partition.paused = true;
            status = "Receiver refused this submission. Refresh the event config to retry.";
            return;
        }
        if (response == null)
        {
            retry(partition, delay);
            return;
        }
        boolean progress = false;
        boolean retry = false;
        for (int index = 0; index < response.results.size(); index++)
        {
            String result = response.results.get(index);
            Record record = batch.members.get(index);
            if (result.equals("retry"))
            {
                retry = true;
                continue;
            }
            partition.records.remove(record);
            progress = true;
            if (result.equals("accepted") || result.equals("duplicate"))
            {
                lastAcknowledgment = clock.instant();
                if ("gap_report".equals(record.value.get("kind").getAsString()))
                {
                    gapsReported++;
                }
            }
            if (result.equals("rejected") && record.permission)
            {
                requireReapproval(partition, "Receiver rejected permission state. Review sharing to resume.");
            }
            if (result.equals("rejected") && record.observation)
            {
                queue.recordDrop(partition);
            }
            if (result.equals("rejected") && record.aggregate)
            {
                queue.recordAggregateDrop(partition);
            }
        }
        if (progress)
        {
            partition.batch = null;
            partition.failures = 0;
            queue.dirty = true;
        }
        if (retry)
        {
            retry(partition, 0);
        }
        if (!partition.reapprove && generation == activationGeneration && batch.nonce.equals(active.nonce))
        {
            if (response.replacement != null)
            {
                ConfigOutcome outcome;
                if (replacement == null)
                {
                    configFailures++;
                    status = "Receiver offered an invalid event config.";
                    diagnostics.accept(status);
                    outcome = ConfigOutcome.INVALID;
                }
                else
                {
                    outcome = applyConfig(replacement, response.replacement.bytes, false);
                }
                enqueueConfigReceipt(receiptPartition(partition), response.replacement.nonce, active.nonce, outcome);
            }
            if (response.status != null && pending == null)
            {
                status = response.status;
            }
        }
        if (partition.reapprove)
        {
            queue.persist(key(active), null, true, null);
        }
        else
        {
            queue.persist();
        }
    }

    private void retry(Partition partition, long minimumSeconds)
    {
        long seconds = Math.min(60, 1L << Math.min(6, partition.failures++));
        long jitter = ThreadLocalRandom.current().nextLong(250);
        long delay = Math.max(TimeUnit.SECONDS.toMillis(minimumSeconds), seconds * 1000 + jitter);
        partition.retryAt = ticker.getAsLong() + TimeUnit.MILLISECONDS.toNanos(delay);
    }

    private long retryAfter(String header)
    {
        if (header == null)
        {
            return 0;
        }
        try
        {
            long seconds = header.matches("[0-9]{1,10}") ? Long.parseLong(header)
                : clock.instant().until(ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant(),
                    ChronoUnit.SECONDS);
            // A consent decision cannot authorize sends past its own expiry.
            return Math.max(0, Math.min(TimeUnit.DAYS.toSeconds(366), seconds));
        }
        catch (RuntimeException e)
        {
            return 0;
        }
    }

    private static byte[] readJson(Response response, int limit) throws IOException
    {
        if (response.code() != 200 || response.body() == null || response.body().contentType() == null
            || !response.body().contentType().type().equals("application")
            || !response.body().contentType().subtype().equals("json"))
        {
            throw new IOException("Expected an HTTP 200 JSON response");
        }
        byte[] bytes = response.body().byteStream().readNBytes(limit + 1);
        if (bytes.length > limit)
        {
            throw new IOException("Response exceeds size limit");
        }
        return bytes;
    }

    private void cancelFetch()
    {
        if (fetch != null)
        {
            fetch.cancel();
            fetch = null;
        }
    }

    private void closeSocket()
    {
        LiveSocket previous = socket;
        socket = null;
        awaiting = null;
        if (previous != null)
        {
            previous.abort();
        }
    }

    synchronized boolean connected(LiveSocket source)
    {
        return socket == source && approval(active) != null && !queue.failed;
    }

    synchronized void disconnected(LiveSocket source)
    {
        disconnected(source, null);
    }

    synchronized void disconnected(LiveSocket source, String reason)
    {
        if (socket == source)
        {
            closeSocket();
            Partition partition = partition(active);
            if (partition != null && approval(active) != null)
            {
                retry(partition, 0);
                diagnostics.accept("WebSocket disconnected" + (reason == null ? "" : " (" + reason + ")") + ". Retrying.");
            }
        }
    }

    synchronized void receive(LiveSocket source, byte[] bytes)
    {
        if (!connected(source))
        {
            return;
        }
        Partition partition = partition(active);
        try
        {
            Wire.require(bytes.length <= DeliveryProtocol.MAX_RESPONSE_BYTES, "Oversized message");
            Set<String> invalid = new HashSet<>();
            JsonObject body = Wire.object(bytes, Set.of("replacementConfig", "status"), invalid);
            if (body.has("baseConfigNonce"))
            {
                Wire.keys(body, Set.of("schemaVersion", "baseConfigNonce", "replacementConfig"), Set.of());
                Wire.integer(body.get("schemaVersion"), 1, 1);
                Wire.require(!invalid.contains("status"), "Unknown push field");
                long now = ticker.getAsLong();
                Wire.require(offers.allows(now, 1), "Too many offers");
                offers.charge(now, 1);
                DeliveryProtocol.Replacement offer = DeliveryProtocol.Replacement.read(
                    body.get("replacementConfig"), invalid.contains("replacementConfig"));
                ConfigOutcome outcome = ConfigOutcome.STALE;
                if (active.nonce.equals(Wire.token(body.get("baseConfigNonce"))))
                {
                    EventConfig config = replacement(offer);
                    if (config == null)
                    {
                        configFailures++;
                        outcome = ConfigOutcome.INVALID;
                    }
                    else
                    {
                        cancelFetch();
                        outcome = applyConfig(config, offer.bytes, false);
                        if (outcome == ConfigOutcome.PENDING_BINDING || outcome == ConfigOutcome.PENDING_SCOPE)
                        {
                            // Ignore older in-flight status/config while the player reviews this offer.
                            activationGeneration++;
                        }
                    }
                }
                enqueueConfigReceipt(receiptPartition(partition), offer.nonce, active.nonce, outcome);
                queue.persist();
                return;
            }
            Wire.require(awaiting != null, "Unexpected receipts");
            Batch batch = awaiting;
            ReceiptResponse response = DeliveryProtocol.receipts(batch, body, invalid);
            EventConfig config = replacement(response.replacement);
            awaiting = null;
            complete(partition, batch, response, config, sentGeneration, 0, false);
        }
        catch (IOException | IllegalArgumentException error)
        {
            disconnected(source, "invalid receipt: " + error.getMessage());
        }
    }

    private EventConfig replacement(DeliveryProtocol.Replacement offer)
    {
        if (offer != null && offer.bytes != null)
        {
            try
            {
                return EventConfig.parse(offer.bytes, endpoint);
            }
            catch (IOException | IllegalArgumentException ignored)
            {
                // Invalid optional configs do not invalidate receipts.
            }
        }
        return null;
    }

    private void cancelUpload()
    {
        closeSocket();
        if (upload != null)
        {
            upload.cancel();
            upload = null;
        }
    }

    /** A snapshot for the panel and tests. Construct only while holding the session's monitor. */
    final class View
    {
        private final Partition partition = partition(StreamSession.this.active);
        private final long now = ticker.getAsLong();
        final String configUrl = urlText(StreamSession.this.configUrl);
        final EventConfig offered = StreamSession.this.pending == null ? StreamSession.this.active : StreamSession.this.pending;
        final EventConfig active = StreamSession.this.active;
        final Long account = StreamSession.this.account;
        final String name = accountName;
        final Approval approval = approval(StreamSession.this.active);
        final boolean reapprove = partition != null && partition.reapprove
            || approval != null && store.requiresReview(key(StreamSession.this.active));
        final boolean pending = StreamSession.this.pending != null;
        final String status = queue.problem.isEmpty() ? StreamSession.this.status : queue.problem;
        final long dropped = queue.dropped;
        final long aggregateSummariesDropped = queue.aggregateSummariesDropped;
        final long screenshotsOmitted = queue.screenshotsOmitted;
        final long configFailures = StreamSession.this.configFailures;
        final long admitted = StreamSession.this.admitted;
        final long submissionAttempts = StreamSession.this.submissionAttempts;
        final long submittedBytes = StreamSession.this.submittedBytes;
        final int queueDepth = approval == null || partition == null ? 0 : partition.records.size();
        final long oldestSeconds = queueDepth == 0 ? 0
            : TimeUnit.NANOSECONDS.toSeconds(now - partition.records.get(0).queuedAt);
        final long retryMillis = partition == null || partition.failures == 0 ? 0
            : TimeUnit.NANOSECONDS.toMillis(Math.max(0, partition.retryAt - now));
        final Instant lastAcknowledgment = StreamSession.this.lastAcknowledgment;
        final String connection = connection(partition);
        final long gapsReported = StreamSession.this.gapsReported;
    }

    private enum ConfigOutcome
    {
        ACTIVE("active", null),
        PENDING_SCOPE("pending_approval", "sharing_scope"),
        PENDING_BINDING("pending_approval", "receiver_change"),
        STALE("rejected", "stale_config"),
        INVALID("rejected", "invalid_config"),
        NONCE_CONFLICT("rejected", "nonce_conflict");

        private final String wireName;
        private final String reason;

        ConfigOutcome(String wireName, String reason)
        {
            this.wireName = wireName;
            this.reason = reason;
        }
    }

    interface ScreenshotSource
    {
        void request(ScreenshotChatVisibility visibility, BooleanSupplier allowed, Consumer<byte[]> complete);

        default void request(ScreenshotChatVisibility visibility, String watermarkId, BooleanSupplier allowed,
            Consumer<byte[]> complete)
        {
            request(visibility, allowed, complete);
        }
    }

    private static final class PendingScreenshot
    {
        private final EventConfig config;
        private final Partition partition;
        private final Record record;
        private final UUID session;
        private final long permission;

        private PendingScreenshot(EventConfig config, Partition partition, Record record, UUID session, long permission)
        {
            this.config = config;
            this.partition = partition;
            this.record = record;
            this.session = session;
            this.permission = permission;
        }
    }
}
