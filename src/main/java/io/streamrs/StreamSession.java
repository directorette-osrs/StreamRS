package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.streamrs.DeliveryProtocol.Batch;
import io.streamrs.DeliveryProtocol.ReceiptResponse;
import io.streamrs.DeliveryProtocol.Record;
import io.streamrs.LocalState.Approval;
import io.streamrs.ObservationType.EvidenceAction;
import io.streamrs.StreamRsConfig.ScreenshotChatVisibility;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.ArrayDeque;
import java.util.ArrayList;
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

final class StreamSession
{
    private static final long MINUTE = TimeUnit.MINUTES.toNanos(1);
    private static final long HOUR = TimeUnit.HOURS.toNanos(1);
    private static final long BATCH_DELAY = TimeUnit.SECONDS.toNanos(5);
    private static final long SCREENSHOT_DEADLINE = TimeUnit.SECONDS.toNanos(1);
    private static final int MAX_RECORDS = 1024;
    private static final int PERMISSION_RESERVE = 128;
    private static final int CONFIG_RECEIPT_RESERVE = 16;
    private static final int CONFIG_RECEIPT_HISTORY = 256;
    private static final int MAX_OBSERVATION_BYTES = 32 * 1024 * 1024 - 512 * 1024;
    private static final int MAX_QUEUE_BYTES = 32 * 1024 * 1024;
    private static final String PLUGIN_VERSION = java.util.ResourceBundle.getBundle("io.streamrs.release").getString("version");

    private final LocalState store;
    private final DeliveryJournal journal;
    private final OkHttpClient http;
    private final Clock clock;
    private final LongSupplier ticker;
    private final Function<String, URI> endpoint;
    private final boolean expandedCatalog;
    private final Consumer<String> diagnostics;
    private final URI automaticFixtureUrl;
    private final Map<String, Partition> partitions = new HashMap<>();
    private final Set<String> stopped = new HashSet<>();
    private final Map<String, String> revocations = new HashMap<>();
    private final Map<String, String> knownNonces = new java.util.LinkedHashMap<>();
    private final ReportingAggregates aggregates = new ReportingAggregates();
    private final Window observations = new Window(MINUTE, 180);
    private final Window attempts = new Window(MINUTE, 60);
    private final Window outbound = new Window(HOUR, 16 * 1024 * 1024);
    private final Window captureMinute = new Window(MINUTE, 2);
    private final Window captureHour = new Window(HOUR, 20);
    private final Window screenshotMinute = new Window(MINUTE, 2);
    private final Window screenshotHour = new Window(HOUR, 20);
    private ScreenshotChatVisibility screenshotVisibility = ScreenshotChatVisibility.HIDE_SPLIT_PMS;
    private PendingScreenshot pendingScreenshot;
    private URI configUrl;
    private EventConfig active;
    private byte[] activeConfigToSave;
    private EventConfig pending;
    private byte[] pendingBytes;
    private Long pendingReceiptAccount;
    private Call fetch;
    private Call upload;
    private LiveSocket socket;
    private Batch awaiting;
    private long sentGeneration;
    private long socketDeadline;
    private final Window offers = new Window(MINUTE, 60);
    private Long account;
    private String accountName;
    private UUID sessionId;
    private long sequence;
    private long activationGeneration;
    private long dropped;
    private long gapsReported;
    private long aggregateSummariesDropped;
    private long screenshotsOmitted;
    private long configFailures;
    private long admitted;
    private long submissionAttempts;
    private long submittedBytes;
    private Instant lastAcknowledgment;
    private boolean lootTrackerActive;
    private boolean running;
    private boolean storeOpen;
    private boolean storageFailed;
    private boolean deliveryDirty;
    private boolean deferredFixtureApproval;
    private String storageStatus = "";
    private String status = "";

    StreamSession(LocalState store, OkHttpClient http, Clock clock, LongSupplier ticker)
    {
        this(store, http, clock, ticker, Wire::endpoint, false);
    }

    StreamSession(LocalState store, OkHttpClient http, Clock clock, LongSupplier ticker,
        Function<String, URI> endpoint, boolean expandedCatalog)
    {
        this(store, http, clock, ticker, endpoint, expandedCatalog, null, message -> {});
    }

    StreamSession(LocalState store, OkHttpClient http, Clock clock, LongSupplier ticker,
        Function<String, URI> endpoint, boolean expandedCatalog, URI automaticFixtureUrl, Consumer<String> diagnostics)
    {
        this.store = store;
        this.journal = new DeliveryJournal(store.directory());
        this.http = http;
        this.clock = clock;
        this.ticker = ticker;
        this.endpoint = endpoint;
        this.expandedCatalog = expandedCatalog;
        this.automaticFixtureUrl = automaticFixtureUrl;
        this.diagnostics = diagnostics;
    }

    static StreamSession production(LocalState store, OkHttpClient runeLiteHttp)
    {
        return scheduled(store, httpClient(runeLiteHttp.newBuilder()).build(), Wire::endpoint, false, null, message -> {});
    }

    static OkHttpClient.Builder httpClient(OkHttpClient.Builder builder)
    {
        return builder.cache(null).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS);
    }

    static StreamSession scheduled(LocalState store, OkHttpClient http, Function<String, URI> endpoint,
        boolean expandedCatalog, URI automaticFixtureUrl, Consumer<String> diagnostics)
    {
        StreamSession session = new StreamSession(store, http, Clock.systemUTC(), System::nanoTime, endpoint,
            expandedCatalog, automaticFixtureUrl, diagnostics);
        session.deferredFixtureApproval = true;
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
            storageFailed = true;
            storageStatus = "Could not open the local delivery queue. Sharing is paused.";
            diagnostics.accept(storageStatus);
            return;
        }
        configUrl = null;
        active = null;
        activeConfigToSave = null;
        pending = null;
        pendingBytes = null;
        pendingReceiptAccount = null;
        knownNonces.clear();
        stopped.clear();
        revocations.clear();
        partitions.clear();
        storageFailed = false;
        storageStatus = "";
        if (!store.eventUrl().isBlank())
        {
            try
            {
                configUrl = endpoint.apply(store.eventUrl());
                byte[] bytes = store.cachedConfig();
                if (bytes.length > 0)
                {
                    active = parseConfig(bytes, configUrl, configUrl);
                    knownNonces.put(active.nonce, active.fingerprint);
                }
            }
            catch (IOException | IllegalArgumentException e)
            {
                status = "Saved event settings could not be loaded.";
            }
        }
        recover();
        // Commit expiry and revocation before any account can resume delivery.
        persist();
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
            persist();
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
            discardPartitions();
            stopped.clear();
            revocations.clear();
            activeConfigToSave = null;
            deliveryDirty = true;
            persist();
            knownNonces.clear();
            configUrl = url;
            active = null;
            activationGeneration++;
            pending = null;
            pendingBytes = null;
            pendingReceiptAccount = null;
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
                    finishFetch(call, parseConfig(bytes, call.request().url().uri(), closeable.request().url().uri()), bytes, null);
                }
                catch (IOException | IllegalArgumentException e)
                {
                    finishFetch(call, null, null, "Event config was invalid or unavailable.");
                }
            }
        });
    }

    private EventConfig parseConfig(byte[] bytes, URI selected, URI source) throws IOException
    {
        return EventConfig.parse(bytes, endpoint, allowsExpandedCatalog(selected, source));
    }

    private boolean allowsExpandedCatalog(URI selected, URI peer)
    {
        return expandedCatalog && selected != null && Wire.isLoopback(selected) && Wire.isLoopback(peer);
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
        persist();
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
        activeConfigToSave = bytes;
        status = "";
        activate(config);
        pending = null;
        pendingBytes = null;
        pendingReceiptAccount = null;
        resumePausedPartition();
        diagnostics.accept("config loaded (" + config.nonce + ").");
        approveFixtureIfNeeded();
        if (approval(config) == null)
        {
            if (account == null && isLocalFixture(config))
            {
                diagnostics.accept("waiting for OSRS login to enable localhost sharing.");
            }
            else
            {
                diagnostics.accept(account == null ? "sharing is off. Log into OSRS and select Review sharing."
                    : "sharing is off. Select Review sharing to approve categories.");
            }
        }
        return ConfigOutcome.ACTIVE;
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
        for (Partition partition : partitions.values())
        {
            partition.records.removeIf(record -> record.heartbeat && !record.attempted
                && !config.nonce.equals(record.value.get("configNonce").getAsString()));
            partition.batch = null;
            partition.heartbeatAt = ticker.getAsLong() + MINUTE;
        }
        deliveryDirty = true;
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
            if (!deferredFixtureApproval)
            {
                approveFixtureIfNeeded();
            }
            if (key != null && active != null && approval(active) == null)
            {
                diagnostics.accept("sharing is off for this account. Select Review sharing to approve categories.");
            }
        }
    }

    private boolean isLocalFixture(EventConfig config)
    {
        return automaticFixtureUrl != null && automaticFixtureUrl.equals(configUrl)
            && Wire.isLoopback(configUrl) && Wire.isLoopback(config.uploadUrl);
    }

    private void approveFixtureIfNeeded()
    {
        if (!running || account == null || active == null || !active.containerEvidence.isEmpty()
            || pending != null || EventConfig.isSocket(active.uploadUrl) || !isLocalFixture(active)
            || store.approval(key(active)) != null)
        {
            return;
        }
        Map<String, Boolean> permissions = new HashMap<>();
        active.categories.forEach(category -> permissions.put(category, !category.equals(ObservationType.SCREENSHOTS)));
        approve(view(), clock.instant().plus(7, ChronoUnit.DAYS), permissions);
    }

    synchronized View view()
    {
        EventConfig offered = pending == null ? active : pending;
        Approval approval = approval(active);
        Partition partition = partition(active);
        boolean reapprove = partition != null && partition.reapprove
            || approval != null && store.requiresReview(key(active));
        long now = ticker.getAsLong();
        int queueDepth = approval == null || partition == null ? 0 : partition.records.size();
        long oldestSeconds = queueDepth == 0 ? 0 : TimeUnit.NANOSECONDS.toSeconds(now - partition.records.get(0).queuedAt);
        long retryMillis = partition == null || partition.failures == 0 ? 0
            : TimeUnit.NANOSECONDS.toMillis(Math.max(0, partition.retryAt - now));
        return new View(urlText(configUrl), offered, active, account, accountName,
            approval, reapprove, pending != null, storageStatus.isEmpty() ? status : storageStatus,
            dropped, aggregateSummariesDropped, screenshotsOmitted,
            configFailures, admitted, submissionAttempts, submittedBytes, queueDepth, oldestSeconds, retryMillis,
            lastAcknowledgment, connection(partition), gapsReported);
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
            previous == null ? 1 : previous.sequence + 1, store.selection(), containers);
        cancelUpload();
        Map<String, Partition> previousPartitions = new HashMap<>(partitions);
        Partition old = partitions.get(key);
        boolean replacesBinding = active != null && !sameReceiver(active, offered);
        boolean windowsStillApproved = !replacesBinding && !storageFailed && approval(active) != null
            && old != null && !old.reapprove;
        if (replacesBinding)
        {
            partitions.clear();
        }
        Partition partition = new Partition(next, offered);
        if (old != null && !old.reapprove && previous != null && previous.validAt(clock.instant())
            && !stopped.contains(key))
        {
            partition.records.addAll(old.records);
            partition.configReceipts.addAll(old.configReceipts);
        }
        if (previous != null && previous.validAt(clock.instant()) && previous.selection.equals(store.selection())
            && previous.permissions.keySet().stream().anyMatch(category -> previous.allows(category) && !next.allows(category)))
        {
            fenceRevocation(key, previous);
            purgeAggregateGaps(partition);
        }
        partitions.put(key, partition);
        purgeObservations(partition);
        snapshot(partition);
        if (pending != null && account.equals(pendingReceiptAccount) && !partition.reapprove)
        {
            enqueueConfigReceipt(partition, pending.nonce, pending.nonce, ConfigOutcome.ACTIVE);
        }
        if (!persist(key, next, partition.reapprove, pendingBytes))
        {
            partitions.clear();
            partitions.putAll(previousPartitions);
            return;
        }
        if (replacesBinding)
        {
            previousPartitions.values().forEach(this::countDiscarded);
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
            pending = null;
            pendingBytes = null;
            pendingReceiptAccount = null;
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
        Partition partition = partitions.get(key);
        if (store.requiresReview(key) || partition != null && partition.reapprove)
        {
            return;
        }
        long revision = approval.sequence + (partition == null ? 2 : 1);
        Map<String, Boolean> permissions = new HashMap<>(approval.permissions);
        permissions.put(category, allowed);
        Approval next = new Approval(approval.participant, approval.expires, permissions, revision, approval.selection,
            approval.containerScope);
        cancelUpload();
        if (!allowed)
        {
            fenceRevocation(key, approval);
        }
        Partition previous = partition;
        if (partition == null)
        {
            partition = new Partition(new Approval(approval.participant, approval.expires, approval.permissions,
                revision - 1, approval.selection, approval.containerScope), active);
            partitions.put(key, partition);
            snapshot(partition);
        }
        else
        {
            partition = new Partition(next, active);
            partition.records.addAll(previous.records);
            partition.configReceipts.addAll(previous.configReceipts);
            partition.heartbeatAt = previous.heartbeatAt;
            partition.gap = previous.gap;
            partition.aggregateGap = previous.aggregateGap;
            partition.omitted = previous.omitted;
            partitions.put(key, partition);
        }
        partition.approval = next;
        if (!allowed)
        {
            aggregates.retainAllowed(next);
            purgeAggregateGaps(partition);
            purgeObservations(partition);
        }
        JsonObject change = Wire.message("permission_change", clock.instant());
        change.addProperty("permissionSeq", next.sequence);
        change.addProperty("category", category);
        change.addProperty("allowed", allowed);
        appendPermission(partition, change);
        if (persist(key, next, partition.reapprove, null))
        {
            diagnostics.accept(category + " sharing " + (allowed ? "allowed." : "blocked."));
        }
        else if (previous == null)
        {
            partitions.remove(key);
        }
        else
        {
            partitions.put(key, previous);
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
        fenceRevocation(key, previous);
        countDiscarded(partitions.remove(key));
        deliveryDirty = true;
        if (persist(key, new Approval(previous.participant, Instant.EPOCH, previous.permissions,
            previous.sequence + 1, previous.selection, previous.containerScope), false, null))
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
        if (stopped.contains(key))
        {
            return null;
        }
        Approval approval = store.approval(key);
        return approval != null && approval.selection.equals(store.selection()) && approval.validAt(clock.instant())
            && approval.permissions.keySet().containsAll(config.categories)
            && approval.containerScope.containsAll(config.containerEvidence)
            && supportsStoredApproval(approval, config.uploadUrl, config.catalogVersion)
            ? approval : null;
    }

    private boolean supportsStoredApproval(Approval approval, URI receiver, int catalogVersion)
    {
        return catalogVersion == 2 || approval.permissions.size() == 1 && approval.permissions.containsKey(ObservationType.GAME_MESSAGE.category)
            || allowsExpandedCatalog(configUrl, receiver);
    }

    private Partition partition(EventConfig config)
    {
        return config == null || account == null ? null : partitions.get(key(config));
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
        if (queuedCount() >= MAX_RECORDS || queueBytes() + record.bytes > MAX_QUEUE_BYTES)
        {
            requireReapproval(partition, "Permission queue full. Review sharing to resume.");
            return;
        }
        partition.records.add(record);
        deliveryDirty = true;
    }

    private void enqueueConfigReceipt(Partition partition, String candidateNonce, String activeNonce, ConfigOutcome outcome)
    {
        String key = Wire.digest(Wire.bytes(outcome.name() + "|" + activeNonce + "|"
            + (candidateNonce == null ? "" : candidateNonce)));
        if (partition.configReceipts.contains(key)
            || partition.records.stream().filter(record -> record.configReceipt).count() >= CONFIG_RECEIPT_RESERVE
            || queuedCount() >= MAX_RECORDS - PERMISSION_RESERVE + CONFIG_RECEIPT_RESERVE
            || queueBytes() + 512 > MAX_OBSERVATION_BYTES + CONFIG_RECEIPT_RESERVE * 512)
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
        deliveryDirty = true;
    }

    private void requireReapproval(Partition partition, String reason)
    {
        aggregates.clear();
        cancelUpload();
        partition.reapprove = true;
        partition.batch = null;
        status = reason;
    }

    private void purgeObservations(Partition partition)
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

    private void purgeAggregateGaps(Partition partition)
    {
        // Aggregate drop counts can reveal that an otherwise hidden rule matched.
        partition.aggregateGap = 0;
        if (partition.records.removeIf(record -> record.value.has("aggregateSummariesDropped")))
        {
            partition.batch = null;
        }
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
            if (storageFailed || partition == null || partition.reapprove || partition.paused)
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
                || partition.paused || storageFailed)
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
            if (!observations.allows(now, 1) || queuedCount() >= MAX_RECORDS - PERMISSION_RESERVE)
            {
                recordDrop(partition);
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
            if (queueBytes() + record.bytes > MAX_OBSERVATION_BYTES)
            {
                recordDrop(partition);
                return;
            }
            sequence++;
            admitted++;
            observations.charge(now, 1);
            partition.records.add(record);
            deliveryDirty = true;
            for (EvidenceAction action : List.of(EvidenceAction.EQUIPMENT, EvidenceAction.INVENTORY))
            {
                if (matches.actions.contains(action) && approval.allows(action.category))
                {
                    try
                    {
                        JsonObject snapshot = containers == null ? null : containers.apply(action);
                        if (snapshot != null && queueBytes() + Wire.bytes(snapshot.toString()).length + 1 <= MAX_OBSERVATION_BYTES)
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
            recordOmission(partition);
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
        return !storageFailed && capture.record.awaitingScreenshot && capture.config == active && capture.session == sessionId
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
            && queueBytes() + image.length + 256 <= MAX_OBSERVATION_BYTES)
        {
            capture.record.attachScreenshot(image, screenshotVisibility);
        }
        else
        {
            recordOmission(capture.partition);
        }
        capture.record.awaitingScreenshot = false;
        deliveryDirty = true;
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
            partitions.values().forEach(this::purgeScreenshots);
            deliveryDirty = true;
        }
    }

    private void purgeScreenshots(Partition partition)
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

    private void recordOmission(Partition partition)
    {
        screenshotsOmitted++;
        partition.omitted++;
    }

    private void recordDrop(Partition partition)
    {
        dropped++;
        partition.gap++;
    }

    private void recordAggregateDrop(Partition partition)
    {
        aggregateSummariesDropped++;
        partition.aggregateGap++;
    }

    private void finishCurrentAggregates(EventConfig consentConfig, Instant time)
    {
        Approval approval = approval(consentConfig);
        Partition partition = partition(active);
        if (!storageFailed && approval != null && partition != null && !partition.reapprove)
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
            if (queuedCount() >= MAX_RECORDS - PERMISSION_RESERVE || queueBytes() + record.bytes > MAX_OBSERVATION_BYTES)
            {
                recordAggregateDrop(partition);
                return;
            }
            partition.records.add(record);
            deliveryDirty = true;
        });
    }

    private void recover()
    {
        try
        {
            for (String fence : journal.revocations())
            {
                String[] fields = fence.split("\\.");
                Approval approval = store.approval(fields[0]);
                if (approval != null && approval.selection.equals(store.selection())
                    && approval.validAt(clock.instant()) && Long.toString(approval.sequence).equals(fields[1]))
                {
                    stopped.add(fields[0]);
                    revocations.put(fields[0], fence);
                    noteStorageIssue("An interrupted revocation was enforced. Review sharing to resume.");
                }
            }
        }
        catch (IOException e)
        {
            storageFailed = true;
            storageStatus = "Could not check saved revocations. Sharing is paused.";
            diagnostics.accept(storageStatus);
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
            if (approval == null || !approval.selection.equals(store.selection()) || !approval.validAt(clock.instant())
                || stopped.contains(key))
            {
                continue;
            }
            try
            {
                recoverPartition(key, approval, Wire.object(Base64.getDecoder().decode(saved.getValue())));
            }
            catch (IOException | RuntimeException e)
            {
                stopped.add(key);
                // An unreadable permission stream needs an explicit resync even after a later restart.
                fenceRevocation(key, approval);
                noteStorageIssue("Invalid local delivery partition. Review sharing to resume.");
            }
        }
        deliveryDirty = true;
    }

    private void recoverPartition(String key, Approval approval, JsonObject saved) throws IOException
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
        if (!selected.equals(urlText(configUrl))
            || active != null && (!active.eventId.equals(event) || !urlText(active.uploadUrl).equals(receiver))
            || !supportsStoredApproval(approval, EventConfig.receiver(receiver, endpoint), catalogVersion))
        {
            return;
        }
        Wire.require(Long.toString(approval.sequence).equals(Wire.string(saved.get("permissionSeq"), 16)),
            "Stored permission revision does not match its notice stream");
        Partition partition = new Partition(approval, owner, selected, event, receiver);
        if (saved.has("requiresReview"))
        {
            Wire.require(saved.getAsJsonPrimitive("requiresReview").isBoolean(), "Invalid review state");
        }
        partition.reapprove = store.requiresReview(key) || saved.has("requiresReview") && saved.get("requiresReview").getAsBoolean();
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
        int bytes = queueBytes();
        int count = queuedCount();
        for (var item : Wire.array(saved.get("records"), 0, MAX_RECORDS))
        {
            JsonObject entry = Wire.object(item);
            try
            {
                int room = MAX_QUEUE_BYTES - bytes;
                Record record = journal.recover(entry, ticker.getAsLong() - BATCH_DELAY, room);
                Wire.require(ids.add(record.id()), "Repeated saved message ID");
                if (!record.authorizedBy(approval))
                {
                    continue;
                }
                if (record.hasScreenshot() && record.screenshotVisibility() != screenshotVisibility)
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
            if (active.nonce.equals(Wire.token(batch.get("nonce"))))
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
                        partition.batch = DeliveryProtocol.prepare(active, approval.participant, prefix,
                            DeliveryJournal.timestamp(Wire.string(batch.get("createdAt"), 64)),
                            DeliveryJournal.uuid(Wire.string(batch.get("id"), 36)).toString());
                    }
                }
            }
        }
        partitions.put(key, partition);
    }

    private boolean fenceRevocation(String key, Approval approval)
    {
        stopped.add(key);
        try
        {
            journal.fenceRevocation(key, approval.sequence);
            revocations.put(key, key + "." + approval.sequence + ".revoked");
            return true;
        }
        catch (IOException e)
        {
            storageFailed = true;
            noteStorageIssue("Sharing is paused. The local revocation could not be saved.");
            return false;
        }
    }

    private void noteStorageIssue(String message)
    {
        if (!message.equals(storageStatus))
        {
            storageStatus = message;
            diagnostics.accept(message);
        }
    }

    private boolean persist()
    {
        return !deliveryDirty || persist(null, null, null, null);
    }

    private boolean persist(String binding, Approval approval, Boolean review, byte[] config)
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
                    attempted.addProperty("createdAt", batch.createdAt.toString());
                    JsonArray ids = new JsonArray();
                    batch.members.forEach(record -> ids.add(record.id()));
                    attempted.add("ids", ids);
                    saved.add("batch", attempted);
                }
                snapshots.put(key, Base64.getEncoder().encodeToString(Wire.bytes(saved.toString())));
            }
            store.commitDelivery(snapshots, binding, approval, review, config == null ? activeConfigToSave : config);
            activeConfigToSave = null;
            boolean resolvedRevocation = approval != null && revocations.containsKey(binding);
            if (approval != null)
            {
                stopped.remove(binding);
                revocations.remove(binding);
            }
            if (storageFailed || resolvedRevocation)
            {
                storageStatus = "";
            }
            storageFailed = false;
            deliveryDirty = false;
        }
        catch (IOException | RuntimeException e)
        {
            storageFailed = true;
            cancelUpload();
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
            deliveryDirty = true;
            noteStorageIssue("Could not reclaim unused local attachment files.");
        }
        return true;
    }

    private void countDiscarded(Partition partition)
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

    private void discardPartitions()
    {
        aggregates.clear();
        partitions.values().forEach(this::countDiscarded);
        partitions.clear();
        deliveryDirty = true;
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
            recordOmission(pendingScreenshot.partition);
            deliveryDirty = true;
        }
        Approval approval = approval(active);
        if (approval == null)
        {
            cancelUpload();
            aggregates.clear();
        }
        Instant now = clock.instant();
        partitions.values().removeIf(partition ->
        {
            if (partition.approval.validAt(now))
            {
                return false;
            }
            countDiscarded(partition);
            deliveryDirty = true;
            return true;
        });
        Partition activePartition = partition(active);
        if (!storageFailed && approval != null && approval.validAt(now) && activePartition != null
            && !activePartition.paused && !activePartition.reapprove)
        {
            finishAggregates(active, activePartition, approval, now, ticker.getAsLong());
        }
        if (!persist() || storageFailed)
        {
            return;
        }
        if (deferredFixtureApproval && approval == null)
        {
            approveFixtureIfNeeded();
            approval = approval(active);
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
        Partition partition = partitions.get(key);
        if (partition == null)
        {
            Approval resumed = new Approval(approval.participant, approval.expires, approval.permissions,
                approval.sequence + 1, approval.selection, approval.containerScope);
            partition = new Partition(resumed, active);
            partitions.put(key, partition);
            snapshot(partition);
            if (!persist(key, resumed, partition.reapprove, null))
            {
                partitions.remove(key);
            }
            return;
        }
        long elapsed = ticker.getAsLong();
        if (elapsed - partition.heartbeatAt >= 0 && approval.permissions.containsValue(true)
            && !partition.paused && !partition.reapprove && partition.records.stream().noneMatch(record -> record.heartbeat)
            && queuedCount() < MAX_RECORDS - PERMISSION_RESERVE && queueBytes() + 512 <= MAX_OBSERVATION_BYTES)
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
            deliveryDirty = true;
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
                    disconnected(socket);
                }
                return;
            }
        }
        if ((partition.gap > 0 || partition.aggregateGap > 0 || partition.omitted > 0)
            && queuedCount() < MAX_RECORDS - PERMISSION_RESERVE
            && queueBytes() + 512 <= MAX_OBSERVATION_BYTES)
        {
            JsonObject gap = Wire.message("gap_report", now);
            gap.addProperty("observationsDropped", partition.gap);
            gap.addProperty("attachmentsOmitted", partition.omitted);
            if (partition.aggregateGap > 0)
            {
                gap.addProperty("aggregateSummariesDropped", partition.aggregateGap);
            }
            partition.records.add(new Record(gap, elapsed));
            deliveryDirty = true;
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
            partition.batch = DeliveryProtocol.prepare(active, approval.participant, partition.records, now);
        }
        Batch batch = partition.batch;
        if (batch == null || !attempts.allows(elapsed, 1) || !outbound.allows(elapsed, batch.bytes)
            || !screenshotMinute.allows(elapsed, batch.screenshots) || !screenshotHour.allows(elapsed, batch.screenshots))
        {
            return;
        }
        batch.members.forEach(record -> record.attempted = true);
        deliveryDirty = true;
        if (!persist() || !approval.validAt(clock.instant()))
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
        Request request = new Request.Builder().url(active.uploadUrl.toASCIIString())
            .header("Accept", "application/json").post(batch.bodyForAttempt()).build();
        upload = http.newCall(request);
        dispatch(upload, partition, batch, activationGeneration, configUrl);
    }

    private void dispatch(Call request, Partition partition, Batch batch, long generation, URI configSource)
    {
        request.enqueue(new Callback()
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
                    EventConfig replacement = replacement(receipts.replacement, configSource, closeable.request().url().uri());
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
                recordDrop(partition);
            }
            if (result.equals("rejected") && record.aggregate)
            {
                recordAggregateDrop(partition);
            }
        }
        if (progress)
        {
            partition.batch = null;
            partition.failures = 0;
            deliveryDirty = true;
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
                enqueueConfigReceipt(partition, response.replacement.nonce, active.nonce, outcome);
            }
            if (response.status != null && pending == null)
            {
                status = response.status;
            }
        }
        if (partition.reapprove)
        {
            persist(key(active), null, true, null);
        }
        else
        {
            persist();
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

    private int queuedCount()
    {
        return partitions.values().stream().mapToInt(partition -> partition.records.size()).sum();
    }

    private int queueBytes()
    {
        return partitions.values().stream().flatMap(partition -> partition.records.stream())
            .mapToInt(record -> record.bytes).sum();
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
        return socket == source && approval(active) != null && !storageFailed;
    }

    synchronized void disconnected(LiveSocket source)
    {
        if (socket == source)
        {
            closeSocket();
            Partition partition = partition(active);
            if (partition != null && approval(active) != null)
            {
                retry(partition, 0);
                diagnostics.accept("WebSocket disconnected. Retrying.");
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
                    EventConfig config = replacement(offer, configUrl, active.uploadUrl);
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
                enqueueConfigReceipt(partition, offer.nonce, active.nonce, outcome);
                persist();
                return;
            }
            Wire.require(awaiting != null, "Unexpected receipts");
            Batch batch = awaiting;
            ReceiptResponse response = DeliveryProtocol.receipts(batch, body, invalid);
            EventConfig config = replacement(response.replacement, configUrl, active.uploadUrl);
            awaiting = null;
            complete(partition, batch, response, config, sentGeneration, 0, false);
        }
        catch (IOException | IllegalArgumentException error)
        {
            disconnected(source);
        }
    }

    private EventConfig replacement(DeliveryProtocol.Replacement offer, URI selected, URI peer)
    {
        if (offer != null && offer.bytes != null)
        {
            try
            {
                return parseConfig(offer.bytes, selected, peer);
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

    static final class View
    {
        final String configUrl;
        final EventConfig offered;
        final EventConfig active;
        final Long account;
        final String name;
        final Approval approval;
        final boolean reapprove;
        final boolean pending;
        final String status;
        final long dropped;
        final long aggregateSummariesDropped;
        final long screenshotsOmitted;
        final long configFailures;
        final long admitted;
        final long submissionAttempts;
        final long submittedBytes;
        final int queueDepth;
        final long oldestSeconds;
        final long retryMillis;
        final Instant lastAcknowledgment;
        final String connection;
        final long gapsReported;

        View(String configUrl, EventConfig offered, EventConfig active, Long account, String name,
            Approval approval, boolean reapprove, boolean pending, String status, long dropped, long aggregateSummariesDropped,
            long screenshotsOmitted,
            long configFailures, long admitted, long submissionAttempts, long submittedBytes, int queueDepth,
            long oldestSeconds, long retryMillis, Instant lastAcknowledgment, String connection, long gapsReported)
        {
            this.configUrl = configUrl;
            this.offered = offered;
            this.active = active;
            this.account = account;
            this.name = name;
            this.approval = approval;
            this.reapprove = reapprove;
            this.pending = pending;
            this.status = status;
            this.dropped = dropped;
            this.aggregateSummariesDropped = aggregateSummariesDropped;
            this.screenshotsOmitted = screenshotsOmitted;
            this.configFailures = configFailures;
            this.admitted = admitted;
            this.submissionAttempts = submissionAttempts;
            this.submittedBytes = submittedBytes;
            this.queueDepth = queueDepth;
            this.oldestSeconds = oldestSeconds;
            this.retryMillis = retryMillis;
            this.lastAcknowledgment = lastAcknowledgment;
            this.connection = connection;
            this.gapsReported = gapsReported;
        }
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

    private final class Partition
    {
        private final List<Record> records = new ArrayList<>();
        private final Set<String> configReceipts = new java.util.LinkedHashSet<>();
        private Approval approval;
        private Batch batch;
        private int failures;
        private long retryAt;
        private long gap;
        private long aggregateGap;
        private long omitted;
        private boolean paused;
        private boolean reapprove;
        private long heartbeatAt = ticker.getAsLong() + MINUTE;
        private final long owner;
        private final String selected;
        private final String event;
        private final String receiver;

        private Partition(Approval approval, EventConfig config)
        {
            this(approval, account, urlText(configUrl), config.eventId, urlText(config.uploadUrl));
        }

        private Partition(Approval approval, long owner, String selected, String event, String receiver)
        {
            this.approval = approval;
            this.owner = owner;
            this.selected = selected;
            this.event = event;
            this.receiver = receiver;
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

    private static final class Window
    {
        private final ArrayDeque<Charge> charges = new ArrayDeque<>();
        private final long duration;
        private final int capacity;
        private int spent;

        private Window(long duration, int capacity)
        {
            this.duration = duration;
            this.capacity = capacity;
        }

        private boolean allows(long now, long amount)
        {
            while (!charges.isEmpty() && now - charges.peek().time >= duration)
            {
                spent -= charges.remove().amount;
            }
            return spent + amount <= capacity;
        }

        private void charge(long time, int amount)
        {
            charges.add(new Charge(time, amount));
            spent += amount;
        }
    }

    private static final class Charge
    {
        private final long time;
        private final int amount;

        private Charge(long time, int amount)
        {
            this.time = time;
            this.amount = amount;
        }
    }
}
