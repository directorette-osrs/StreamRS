package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.streamrs.RecordingReceiver.Post;
import io.streamrs.StreamRsConfig.ScreenshotChatVisibility;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import javax.imageio.ImageIO;
import okhttp3.OkHttpClient;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Hitsplat;
import net.runelite.api.InventoryID;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.WorldView;
import net.runelite.api.coords.LocalPoint;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.StatChanged;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.widgets.Widget;
import net.runelite.api.widgets.WidgetInfo;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.events.ServerNpcLoot;
import net.runelite.client.game.ItemStack;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.client.ui.DrawManager;
import net.runelite.http.api.loottracker.LootRecordType;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class StreamSessionTest
{
    private static final String CONFIG = "https://event.example/config";
    private static final String UPLOAD = "https://event.example/ingest";
    private static final String FIXTURE_CONFIG = "http://127.0.0.1:8765/config";
    private static final String FIXTURE_UPLOAD = "http://127.0.0.1:8765/recorded-submissions";
    private static final String OAK = "You get some oak logs.";
    private static final String BARK = "You've been awarded 42 Anima-infused bark.";
    private static final String SMOKE_NONCE = "alpha-smoke-1";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();
    private final TestClock time = new TestClock();
    private final BlockingQueue<Post> posts = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> announcements = new LinkedBlockingQueue<>();
    private RecordingReceiver recorder;
    private OkHttpClient http;
    private StreamSession session;
    private Path directory;

    @Before
    public void open() throws IOException
    {
        directory = folder.newFolder().toPath();
        recorder = new RecordingReceiver(directory.resolve("recorded-screenshots"), posts::add, announcements::add);
        http = new OkHttpClient.Builder().addInterceptor(recorder).build();
        session = new StreamSession(new LocalState(directory), http, time, time.nanoseconds::get);
        session.start();
        session.setAccount(42L, "First player");
    }

    @After
    public void close()
    {
        session.suspend();
        http.dispatcher().executorService().shutdownNow();
    }

    @Test
    public void preapprovalAndPlayerChatAreSilentAndRefreshChangesTheObservation() throws Exception
    {
        observe("GAMEMESSAGE", OAK);
        flush();
        assertNoPost();
        load(oakConfig("first", UPLOAD), CONFIG, "first");
        observe("GAMEMESSAGE", OAK);
        flush();
        assertNoPost();

        approve();
        observe("PUBLICCHAT", OAK);
        observe("GAMEMESSAGE", "Welcome to RuneScape.");
        observe("GAMEMESSAGE", "<col=ff00ff>You  get some oak logs.</col>");
        flush();
        JsonArray initial = take().envelope.getAsJsonArray("messages");
        assertEquals(2, initial.size());
        assertEquals("permission_snapshot", kind(initial, 0));
        assertEquals("observation", kind(initial, 1));
        assertEquals("GAMEMESSAGE", output(initial, 1, "oak-tile").get("message_type").getAsString());
        assertEquals("Player completed oak-tile", announcements.poll(2, TimeUnit.SECONDS));
        assertFalse(initial.toString().contains("oak logs."));

        recorder.config = "{\"broken\":";
        session.refresh();
        await(() -> session.view().status.contains("invalid"));
        observe("SPAM", OAK);
        flush();
        assertEquals("first", take().envelope.get("configNonce").getAsString());
        assertNull(announcements.poll());

        recorder.config = barkConfig("first", UPLOAD);
        session.refresh();
        await(() -> session.view().status.contains("reused a config nonce"));
        assertEquals("first", session.view().active.nonce);

        load(barkConfig("second", UPLOAD), CONFIG, "second");
        observe("GAMEMESSAGE", OAK);
        observe("SPAM", BARK);
        flush();
        JsonArray changed = take().envelope.getAsJsonArray("messages");
        assertEquals(1, changed.size());
        assertEquals(42, output(changed, 0, "bark-tile").getAsJsonObject("bark").get("quantity").getAsInt());
        assertEquals("Player completed bark-tile", announcements.poll(2, TimeUnit.SECONDS));
        assertNoPost();
    }

    @Test
    public void blockingAndAllowingAreOrderedAndAccountSwitchPausesDelivery() throws Exception
    {
        load(oakConfig("first", UPLOAD), CONFIG, "first");
        approve();
        flush();
        JsonObject initial = take().envelope;
        String participant = initial.get("participantId").getAsString();
        String expiry = session.view().approval.expires.toString();
        observe("SPAM", OAK);
        session.setPermission(session.view(), "game_messages", false);
        observe("SPAM", OAK);
        session.setPermission(session.view(), "game_messages", true);
        observe("SPAM", OAK);

        session.setAccount(98L, "Second player");
        observe("SPAM", OAK);
        flush();
        assertNoPost();
        assertNull(session.view().approval);

        approve();
        session.observe(42L, "SPAM", OAK);
        flush();
        JsonObject second = take().envelope;
        assertNotEquals(participant, second.get("participantId").getAsString());
        assertEquals(1, second.getAsJsonArray("messages").size());

        session.setAccount(42L, "First player");
        flush();
        JsonObject resumed = take().envelope;
        assertEquals(participant, resumed.get("participantId").getAsString());
        assertEquals(expiry, session.view().approval.expires.toString());
        JsonArray messages = resumed.getAsJsonArray("messages");
        assertEquals(3, messages.size());
        assertFalse(messages.get(0).getAsJsonObject().get("allowed").getAsBoolean());
        assertTrue(messages.get(1).getAsJsonObject().get("allowed").getAsBoolean());
        assertEquals("observation", kind(messages, 2));
        assertEquals(3, messages.get(2).getAsJsonObject().get("permissionSeq").getAsInt());
    }

    @Test
    public void newDestinationNeedsApprovalAndUrlChangePurgesTheOldQueue() throws Exception
    {
        load(oakConfig("first", UPLOAD), CONFIG, "first");
        approve();
        flush();
        take();
        String changed = "https://other.example/receiver";
        recorder.config = barkConfig("new-receiver", changed);
        session.refresh();
        await(() -> session.view().pending);
        observe("SPAM", BARK);
        observe("SPAM", OAK);
        flush();
        assertEquals(UPLOAD, take().url);

        observe("SPAM", OAK);
        load(barkConfig("new-path", changed), "https://other.example/config", "new-path");
        observe("SPAM", BARK);
        flush();
        assertNoPost();
        approve();
        observe("SPAM", BARK);
        flush();
        Post received = take();
        assertEquals(changed, received.url);
        assertEquals("POST", received.method);
        assertEquals("application/json", received.headers.get("Accept"));
        JsonArray messages = received.envelope.getAsJsonArray("messages");
        assertEquals(2, messages.size());
        assertEquals("permission_snapshot", kind(messages, 0));
        assertTrue(messages.get(1).getAsJsonObject().getAsJsonObject("outputs").has("bark-tile"));

        load(oakConfig("first", UPLOAD), CONFIG, "first");
        assertNull(session.view().approval);
        observe("SPAM", OAK);
        flush();
        assertNoPost();
    }

    @Test
    public void retriesAnUnacknowledgedSubmissionWithoutCompletingTheTileTwice() throws Exception
    {
        load(oakConfig("first", UPLOAD), CONFIG, "first");
        approve();
        recorder.loseNextAcknowledgment = true;
        observe("SPAM", OAK);
        flush();
        Post first = take();
        assertEquals("Player completed oak-tile", announcements.poll(2, TimeUnit.SECONDS));
        Post retried = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (retried == null && System.nanoTime() < deadline)
        {
            flush();
            retried = posts.poll(30, TimeUnit.MILLISECONDS);
        }
        assertNotNull(retried);
        assertEquals(first.wire, retried.wire);
        assertNull(announcements.poll(200, TimeUnit.MILLISECONDS));
    }

    @Test
    public void consentSurvivesRestartAndExpiresWithoutReplayingTheOldQueue() throws Exception
    {
        load(oakConfig("first", UPLOAD), CONFIG, "first");
        approve();
        flush();
        String participant = take().envelope.get("participantId").getAsString();
        String expiry = session.view().approval.expires.toString();
        observe("SPAM", OAK);
        session.suspend();

        session = new StreamSession(new LocalState(directory), http, time, time.nanoseconds::get);
        session.start();
        session.setAccount(42L, "First player");
        await(() -> session.view().active != null && session.view().status.isEmpty());
        assertEquals(expiry, session.view().approval.expires.toString());
        session.pump();
        flush();
        JsonObject restarted = take().envelope;
        assertEquals(participant, restarted.get("participantId").getAsString());
        assertEquals(1, restarted.getAsJsonArray("messages").size());
        assertEquals("observation", kind(restarted.getAsJsonArray("messages"), 0));
        observe("SPAM", OAK);
        time.advance(Duration.ofDays(8));
        session.pump();
        assertNull(session.view().approval);
        assertNoPost();
    }

    @Test
    public void rejectsUnsupportedEvidenceUnknownFieldsAndDuplicateJsonKeys() throws Exception
    {
        String valid = oakConfig("first", UPLOAD);
        assertThrows(IllegalArgumentException.class,
            () -> EventConfig.parse(Wire.bytes(valid.replace("\"output\"", "\"evidence\":[\"screenshot\"],\"output\""))));
        assertThrows(IllegalArgumentException.class,
            () -> EventConfig.parse(Wire.bytes(valid.replace("\"eventId\":\"demo\"", "\"eventId\":\"demo\",\"eventId\":\"other\""))));
        assertThrows(IllegalArgumentException.class,
            () -> EventConfig.parse(Wire.bytes(valid.replace("https://", "http://"))));
        assertThrows(IllegalArgumentException.class,
            () -> EventConfig.parse(Wire.bytes(valid.replace("\"message_type\",\"path\"", "\"text\",\"path\""))));
        assertThrows(IOException.class,
            () -> EventConfig.parse(Wire.bytes(valid.replace(OAK, "You get some\noak logs."))));
    }

    @Test
    public void eventConfigRejectsPlayerScreenshotChatVisibility() throws Exception
    {
        JsonObject config = Wire.object(Wire.bytes(oakConfig("first", UPLOAD)));
        config.addProperty("screenshotChatVisibility", "SHOW_ALL");
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(config.toString())));

        config.remove("screenshotChatVisibility");
        config.getAsJsonArray("rules").get(0).getAsJsonObject()
            .addProperty("screenshotChatVisibility", "SHOW_ALL");
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(config.toString())));
    }

    @Test
    public void screenshotFixtureUsesPlayerVisibilityAndAttachesOnePngToEachMatch() throws Exception
    {
        startFixtureSession();
        String fixture = screenshotConfig();
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(fixture),
            FixtureEndpoint::parse, false));
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(fixture.replace(
            "http://127.0.0.1:8765/recorded-submissions", UPLOAD)), FixtureEndpoint::parse, true));
        load(fixture, "http://127.0.0.1:8765/config", "screenshot-smoke-1");
        approve();
        Widget split = chatWidget(false);
        Widget chat = chatWidget(false);
        DrawManager draws = new DrawManager();
        RuneLiteScreenshot screenshots = new RuneLiteScreenshot(screenshotClient(split, chat), draws, Runnable::run,
            Runnable::run, message -> {});

        for (ScreenshotChatVisibility mode : List.of(ScreenshotChatVisibility.HIDE_SPLIT_PMS,
            ScreenshotChatVisibility.SHOW_ALL, ScreenshotChatVisibility.HIDE_ALL))
        {
            if (mode == ScreenshotChatVisibility.HIDE_SPLIT_PMS)
            {
                session.observe(42L, "GAMEMESSAGE", OAK, screenshots);
            }
            else
            {
                session.setScreenshotChatVisibility(mode);
                session.observe(42L, "SPAM", OAK, screenshots);
            }
            screenshots.beforeRender();
            assertEquals(mode != ScreenshotChatVisibility.SHOW_ALL, split.isHidden());
            assertEquals(mode == ScreenshotChatVisibility.HIDE_ALL, chat.isHidden());
            draws.processDrawComplete(() -> evidenceFrame(split.isHidden(), chat.isHidden(), 64, 64));
            assertFalse(split.isHidden());
            assertFalse(chat.isHidden());
            flush();
            Post post = take();
            assertEquals(1, post.screenshots.size());
            JsonArray messages = post.envelope.getAsJsonArray("messages");
            var observation = java.util.stream.StreamSupport.stream(messages.spliterator(), false)
                .map(JsonElement::getAsJsonObject).filter(message -> message.get("kind").getAsString().equals("observation"))
                .findFirst().orElseThrow();
            assertEquals("oak-screenshot", observation.getAsJsonArray("matchingRuleIds").get(0).getAsString());
            var evidence = observation.getAsJsonArray("evidence").get(0).getAsJsonObject();
            assertEquals("screenshot", evidence.get("kind").getAsString());
            byte[] png = post.screenshots.get(evidence.get("attachmentId").getAsString());
            assertEquals(png.length, evidence.get("bytes").getAsInt());
            Path saved = post.screenshotFiles.get(evidence.get("attachmentId").getAsString());
            assertArrayEquals(png, Files.readAllBytes(saved));
            BufferedImage image = ImageIO.read(saved.toFile());
            assertEquals(Color.GREEN.getRGB(), image.getRGB(40, 4));
            assertEquals((mode == ScreenshotChatVisibility.SHOW_ALL ? Color.RED : Color.GREEN).getRGB(), image.getRGB(8, 8));
            assertEquals((mode == ScreenshotChatVisibility.HIDE_ALL ? Color.GREEN : Color.BLUE).getRGB(), image.getRGB(8, 40));
            time.advance(Duration.ofMinutes(1));
        }
    }

    @Test
    public void uploadsLargeScreenshotsAtFullResolutionInSeparateSubmissions() throws Exception
    {
        session.suspend();
        http.dispatcher().executorService().shutdownNow();
        http = StreamSession.httpClient(new OkHttpClient.Builder()).build();
        Path config = directory.resolve("screenshot-config.json");
        Path screenshots = directory.resolve("server-screenshots");
        Path client = directory.resolve("client-state");
        try (ConfigStub stub = new ConfigStub(config, 0, screenshots))
        {
            Files.writeString(config, screenshotConfig().replace("http://127.0.0.1:8765/recorded-submissions",
                stub.url().resolve("/recorded-submissions").toString()));
            LocalState state = new LocalState(client);
            state.setEventUrl(stub.url().toString());
            session = new StreamSession(state, http, time, time.nanoseconds::get, FixtureEndpoint::parse, true);
            session.start();
            session.setAccount(42L, "First player");
            await(() -> session.view().active != null);
            approve();
            flush();
            await(() -> http.dispatcher().runningCallsCount() == 0);
            assertFalse(Files.exists(screenshots));

            BufferedImage frame = detailedFrame(1600, 850);
            byte[] png = RuneLiteScreenshot.encode(frame);
            assertTrue(png.length > 2 * 1024 * 1024);
            assertTrue(png.length <= DeliveryProtocol.MAX_SCREENSHOT_BYTES);
            StreamSession.ScreenshotSource source = (visibility, allowed, complete) -> complete.accept(png);
            session.observe(42L, "GAMEMESSAGE", OAK, source);
            session.observe(42L, "GAMEMESSAGE", OAK, source);
            flush();
            await(() -> http.dispatcher().runningCallsCount() == 0);
            try (var files = Files.list(screenshots))
            {
                assertEquals(1, files.count());
            }
            flush();
            await(() -> http.dispatcher().runningCallsCount() == 0);
            try (var files = Files.list(screenshots))
            {
                List<Path> saved = files.collect(java.util.stream.Collectors.toList());
                assertEquals(2, saved.size());
                for (Path path : saved)
                {
                    assertTrue(path.getFileName().toString().endsWith(".png"));
                    assertArrayEquals(png, Files.readAllBytes(path));
                }
                BufferedImage recorded = ImageIO.read(saved.get(0).toFile());
                assertEquals(frame.getWidth(), recorded.getWidth());
                assertEquals(frame.getHeight(), recorded.getHeight());
            }
            try (var files = Files.walk(client))
            {
                assertFalse(files.anyMatch(path -> path.toString().endsWith(".png")));
            }
            assertTrue(session.view().status.isEmpty());
        }
    }

    @Test
    public void blockingScreenshotsAndTimingOutPreserveObservationsWithoutTheImage() throws Exception
    {
        startFixtureSession();
        load(screenshotConfig(), "http://127.0.0.1:8765/config", "screenshot-smoke-1");
        approve();
        AtomicReference<Consumer<byte[]>> frame = new AtomicReference<>();
        StreamSession.ScreenshotSource source = (visibility, allowed, done) -> frame.set(done);
        session.observe(42L, "GAMEMESSAGE", OAK, source);
        session.setPermission(session.view(), "screenshots", false);
        frame.getAndSet(null).accept(new byte[]{1});
        session.observe(42L, "GAMEMESSAGE", OAK, source);
        assertNull(frame.get());
        flush();
        Post blocked = take();
        assertTrue(blocked.screenshots.isEmpty());
        JsonArray messages = blocked.envelope.getAsJsonArray("messages");
        assertEquals("observation", kind(messages, 1));
        assertEquals("observation", kind(messages, 3));

        session.setPermission(session.view(), "screenshots", true);
        session.observe(42L, "GAMEMESSAGE", OAK, source);
        flush();
        Post timedOut = take();
        assertTrue(timedOut.screenshots.isEmpty());
        assertEquals("observation", kind(timedOut.envelope.getAsJsonArray("messages"), 1));
        frame.get().accept(new byte[]{1});
        assertEquals(2, session.view().screenshotsOmitted);
    }

    @Test
    public void screenshotRetryKeepsIdentityAndAVisibilityChangeRemovesQueuedEvidence() throws Exception
    {
        startFixtureSession();
        load(screenshotConfig(), "http://127.0.0.1:8765/config", "screenshot-smoke-1");
        approve();
        byte[] image = RuneLiteScreenshot.encode(evidenceFrame(false, false, 64, 64));
        StreamSession.ScreenshotSource source = (visibility, allowed, done) -> done.accept(image);
        recorder.loseNextAcknowledgment = true;
        session.observe(42L, "GAMEMESSAGE", OAK, source);
        flush();
        Post first = take();
        flush();
        Post retry = take();
        assertEquals(first.envelope, retry.envelope);
        String id = first.screenshots.keySet().iterator().next();
        assertArrayEquals(first.screenshots.get(id), retry.screenshots.get(id));
        Path saved = first.screenshotFiles.get(id);
        assertEquals(id + ".png", saved.getFileName().toString());
        assertEquals(saved, retry.screenshotFiles.get(id));
        assertArrayEquals(image, Files.readAllBytes(saved));
        try (var files = Files.list(saved.getParent()))
        {
            assertEquals(1, files.count());
        }

        session.observe(42L, "GAMEMESSAGE", OAK, source);
        session.setScreenshotChatVisibility(ScreenshotChatVisibility.HIDE_ALL);
        flush();
        Post changed = take();
        assertTrue(changed.screenshots.isEmpty());
        assertEquals("observation", kind(changed.envelope.getAsJsonArray("messages"), 0));
        assertEquals(1, session.view().screenshotsOmitted);
    }

    @Test
    public void screenshotCaptureBudgetPreservesMatchesAndKeepsOneImageForOverlappingRules() throws Exception
    {
        startFixtureSession();
        JsonObject config = Wire.object(Wire.bytes(screenshotConfig()));
        JsonArray rules = config.getAsJsonArray("rules");
        JsonObject overlap = rules.get(0).getAsJsonObject().deepCopy();
        overlap.addProperty("id", "second-screenshot");
        rules.add(overlap);
        load(config.toString(), "http://127.0.0.1:8765/config", "screenshot-smoke-1");
        approve();
        byte[] image = RuneLiteScreenshot.encode(evidenceFrame(false, false, 64, 64));
        AtomicLong captureRequests = new AtomicLong();
        for (int index = 0; index < 3; index++)
        {
            session.observe(42L, "GAMEMESSAGE", OAK, (visibility, allowed, done) ->
            {
                captureRequests.incrementAndGet();
                done.accept(image);
            });
        }
        flush();
        Post captured = take();
        assertEquals(2, captureRequests.get());
        assertEquals(2, captured.screenshots.size());
        JsonArray messages = captured.envelope.getAsJsonArray("messages");
        assertEquals(2, messages.get(1).getAsJsonObject().getAsJsonArray("matchingRuleIds").size());
        assertEquals(1, messages.get(1).getAsJsonObject().getAsJsonArray("evidence").size());
        assertEquals(0, messages.get(3).getAsJsonObject().getAsJsonArray("evidence").size());
        assertEquals(1, messages.get(4).getAsJsonObject().get("attachmentsOmitted").getAsInt());
    }

    @Test
    public void screenshotFixtureRequiresOptInAndRecoversAfterAMissingFrame() throws Exception
    {
        String configUrl = "http://127.0.0.1:8765/config";
        session.suspend();
        session = new StreamSession(new LocalState(directory), http, time, time.nanoseconds::get,
            FixtureEndpoint::parse, true, java.net.URI.create(configUrl), message -> {});
        session.start();
        session.setAccount(42L, "First player");
        load(screenshotConfig(), configUrl, "screenshot-smoke-1");
        assertTrue(session.view().approval.allows("game_messages"));
        assertFalse(session.view().approval.allows("screenshots"));
        session.observe(42L, "GAMEMESSAGE", OAK, (visibility, allowed, done) -> fail("Screenshots require opt-in"));
        flush();
        assertTrue(take().screenshots.isEmpty());

        session.setPermission(session.view(), "screenshots", true);
        DrawManager draws = new DrawManager();
        Widget split = chatWidget(false);
        Widget chat = chatWidget(false);
        RuneLiteScreenshot screenshots = new RuneLiteScreenshot(screenshotClient(split, chat), draws, Runnable::run,
            Runnable::run, message -> {});
        session.observe(42L, "GAMEMESSAGE", OAK, screenshots);
        screenshots.beforeRender();
        assertTrue(split.isHidden());
        draws.processDrawComplete(() -> null);
        screenshots.afterClientTick();
        assertFalse(split.isHidden());
        session.observe(42L, "GAMEMESSAGE", OAK, screenshots);
        screenshots.beforeRender();
        draws.processDrawComplete(() -> evidenceFrame(split.isHidden(), chat.isHidden(), 64, 64));
        flush();
        Post recovered = take();
        assertEquals(1, recovered.screenshots.size());
        assertEquals(1, session.view().screenshotsOmitted);
    }

    @Test
    public void stretchedScreenshotUsesRenderedPixelsAndRestoresOnlyWidgetsItHid() throws Exception
    {
        Widget split = chatWidget(false);
        Widget chat = chatWidget(true);
        DrawManager draws = new DrawManager();
        List<String> diagnostics = new java.util.ArrayList<>();
        RuneLiteScreenshot screenshots = new RuneLiteScreenshot(screenshotClient(split, chat), draws, Runnable::run,
            Runnable::run, diagnostics::add);

        AtomicReference<byte[]> png = new AtomicReference<>();
        screenshots.request(ScreenshotChatVisibility.HIDE_ALL, () -> true, png::set);
        screenshots.beforeRender();
        draws.processDrawComplete(() -> evidenceFrame(split.isHidden(), chat.isHidden(), 192, 120));
        assertNotNull(png.get());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png.get()));
        assertEquals(192, image.getWidth());
        assertEquals(120, image.getHeight());
        assertEquals(Color.GREEN.getRGB(), image.getRGB(24, 15));
        assertEquals(Color.GREEN.getRGB(), image.getRGB(24, 75));
        assertFalse(split.isHidden());
        assertTrue(chat.isHidden());

        screenshots.request(ScreenshotChatVisibility.HIDE_SPLIT_PMS, () -> true, png::set);
        screenshots.beforeRender();
        assertTrue(split.isHidden());
        screenshots.cancel();
        assertFalse(split.isHidden());
        draws.processDrawComplete(() -> evidenceFrame(split.isHidden(), chat.isHidden(), 180, 124));
        assertNull(png.get());
        assertEquals(List.of("screenshot omitted: the selected chat visibility could not be verified."), diagnostics);
    }

    @Test
    public void layoutOrCanvasChangeDropsOnlyTheScreenshot() throws Exception
    {
        startFixtureSession();
        load(screenshotConfig(), "http://127.0.0.1:8765/config", "screenshot-smoke-1");
        approve();
        flush();
        take();

        Widget split = chatWidget(false);
        Widget chat = chatWidget(false);
        AtomicInteger layout = new AtomicInteger(WidgetInfo.FIXED_VIEWPORT.getGroupId());
        AtomicInteger width = new AtomicInteger(64);
        DrawManager draws = new DrawManager();
        RuneLiteScreenshot screenshots = new RuneLiteScreenshot(screenshotClient(split, chat, layout::get, width::get),
            draws, Runnable::run, Runnable::run, message -> {});

        session.observe(42L, "GAMEMESSAGE", OAK, screenshots);
        screenshots.beforeRender();
        assertTrue(split.isHidden());
        width.set(80);
        draws.processDrawComplete(() -> evidenceFrame(split.isHidden(), chat.isHidden(), width.get(), 64));
        assertFalse(split.isHidden());

        session.observe(42L, "GAMEMESSAGE", OAK, screenshots);
        screenshots.beforeRender();
        assertTrue(split.isHidden());
        layout.set(WidgetInfo.RESIZABLE_VIEWPORT_BOTTOM_LINE.getGroupId());
        draws.processDrawComplete(() -> evidenceFrame(split.isHidden(), chat.isHidden(), width.get(), 64));
        assertFalse(split.isHidden());

        flush();
        Post post = take();
        assertTrue(post.screenshots.isEmpty());
        JsonArray messages = post.envelope.getAsJsonArray("messages");
        assertEquals(3, messages.size());
        assertEquals("observation", kind(messages, 0));
        assertEquals("observation", kind(messages, 1));
        assertEquals("gap_report", kind(messages, 2));
        assertEquals(2, messages.get(2).getAsJsonObject().get("attachmentsOmitted").getAsInt());
    }

    @Test
    public void resizesAnOversizedPngToFitTheBudgetWithoutHalvingTheFrame() throws Exception
    {
        BufferedImage frame = detailedFrame(1600, 1000);
        byte[] png = RuneLiteScreenshot.encode(frame);
        assertTrue(png.length <= DeliveryProtocol.MAX_SCREENSHOT_BYTES);
        BufferedImage resized = ImageIO.read(new ByteArrayInputStream(png));
        assertTrue(resized.getWidth() > frame.getWidth() / 2 && resized.getWidth() < frame.getWidth());
        assertTrue(resized.getHeight() > frame.getHeight() / 2 && resized.getHeight() < frame.getHeight());
    }

    private static BufferedImage detailedFrame(int width, int height)
    {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        int[] pixels = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        Random colors = new Random(0);
        for (int index = 0; index < pixels.length; index++)
        {
            pixels[index] = colors.nextInt();
        }
        return image;
    }

    private static BufferedImage evidenceFrame(boolean splitHidden, boolean chatHidden, int width, int height)
    {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.scale(width / 64.0, height / 64.0);
        graphics.setColor(Color.GREEN);
        graphics.fillRect(0, 0, 64, 64);
        if (!splitHidden)
        {
            graphics.setColor(Color.RED);
            graphics.fillRect(4, 4, 20, 12);
        }
        if (!chatHidden)
        {
            graphics.setColor(Color.BLUE);
            graphics.fillRect(4, 32, 24, 20);
        }
        graphics.dispose();
        return image;
    }

    private static Client screenshotClient(Widget split, Widget chat)
    {
        return screenshotClient(split, chat, () -> WidgetInfo.FIXED_VIEWPORT.getGroupId(), () -> 64);
    }

    private static Client screenshotClient(Widget split, Widget chat, IntSupplier layout, IntSupplier width)
    {
        return mock(Client.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "isClientThread": return true;
                case "getGameState": return GameState.LOGGED_IN;
                case "getAccountHash": return 42L;
                case "getWorld": return 301;
                case "getTopLevelInterfaceId": return layout.getAsInt();
                case "getCanvasWidth": return width.getAsInt();
                case "getCanvasHeight": return 64;
                case "getWidget":
                    return args[0] == WidgetInfo.PRIVATE_CHAT_MESSAGE ? split : args[0] == WidgetInfo.CHATBOX ? chat : null;
                default: throw new AssertionError(method);
            }
        });
    }

    private static Widget chatWidget(boolean initiallyHidden)
    {
        java.util.concurrent.atomic.AtomicBoolean hidden = new java.util.concurrent.atomic.AtomicBoolean(initiallyHidden);
        return mock(Widget.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "isHidden": return hidden.get();
                case "setHidden": hidden.set((boolean) args[0]); return proxy;
                default: throw new AssertionError(method);
            }
        });
    }

    @Test
    public void overlappingRulesShareAnObservationAndKeepTheirOutputsSeparate() throws Exception
    {
        JsonObject config = Wire.object(Wire.bytes(oakConfig("overlap", UPLOAD)));
        JsonArray rules = config.getAsJsonArray("rules");
        JsonObject second = rules.get(0).getAsJsonObject().deepCopy();
        second.addProperty("id", "second-tile");
        second.getAsJsonArray("output").get(0).getAsJsonObject().getAsJsonArray("path").add("detail");
        rules.add(second);
        load(config.toString(), CONFIG, "overlap");
        approve();
        observe("SPAM", OAK);
        flush();
        JsonArray messages = take().envelope.getAsJsonArray("messages");
        assertEquals(2, messages.size());
        JsonObject observation = messages.get(1).getAsJsonObject();
        assertEquals(2, observation.getAsJsonArray("matchingRuleIds").size());
        assertEquals("SPAM", output(messages, 1, "oak-tile").get("message_type").getAsString());
        assertEquals("SPAM", output(messages, 1, "second-tile")
            .getAsJsonObject("message_type").get("detail").getAsString());
    }

    @Test
    public void limitsAdmissionsAndReportsTheGapInBatchesOfAtMostSixtyFour() throws Exception
    {
        load(oakConfig("pressure", UPLOAD), CONFIG, "pressure");
        approve();
        for (int index = 0; index < 182; index++)
        {
            observe("SPAM", OAK);
        }
        int observations = 0;
        int dropped = 0;
        for (int batch = 0; batch < 3; batch++)
        {
            flush();
            JsonArray messages = take().envelope.getAsJsonArray("messages");
            assertTrue(messages.size() <= 64);
            for (var element : messages)
            {
                JsonObject message = element.getAsJsonObject();
                if (message.get("kind").getAsString().equals("observation"))
                {
                    observations++;
                    assertEquals(observations, message.get("sequence").getAsInt());
                }
                if (message.get("kind").getAsString().equals("gap_report"))
                {
                    dropped += message.get("observationsDropped").getAsInt();
                }
            }
        }
        assertEquals(180, observations);
        assertEquals(2, dropped);
        assertEquals(2, session.view().dropped);
        time.advance(Duration.ofMinutes(1));
        observe("SPAM", OAK);
        flush();
        assertEquals(181, take().envelope.getAsJsonArray("messages").get(0).getAsJsonObject()
            .get("sequence").getAsInt());
    }

    @Test
    public void smokeFixtureFiltersEachRuneLiteSourceAndStreamsOnlyRequestedFields() throws Exception
    {
        startFixtureSession();
        replayCatalog(smokeConfig(), FIXTURE_CONFIG);
    }

    @Test
    public void remoteV2ReplaysEverySource() throws Exception
    {
        JsonObject config = Wire.object(Wire.bytes(smokeConfig()));
        config.addProperty("catalogVersion", 2);
        config.addProperty("uploadUrl", UPLOAD);
        replayCatalog(config.toString(), CONFIG);
    }

    private void replayCatalog(String config, String url) throws Exception
    {
        load(config, url, SMOKE_NONCE);
        approve();
        flush();
        assertEquals(7, take().envelope.getAsJsonArray("messages").get(0).getAsJsonObject()
            .getAsJsonObject("categories").size());

        AtomicReference<WorldPoint> position = new AtomicReference<>(WorldPoint.fromRegion(12594, 1, 1, 0));
        WorldView worldView = mock(WorldView.class, (proxy, method, args) -> false);
        Player player = mock(Player.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "getWorldLocation": return position.get();
                case "getWorldView": return worldView;
                case "getInteracting": return null;
                default: throw new AssertionError(method);
            }
        });
        Client client = mock(Client.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "getAccountHash": return 42L;
                case "getGameState": return GameState.LOGGED_IN;
                case "getWorld": return 301;
                case "getTickCount": return 20;
                case "getLocalPlayer": return player;
                case "getSkillExperience": return 1000;
                case "getItemContainer": return container();
                default: throw new AssertionError(method);
            }
        });
        RuneLiteObservations adapter = new RuneLiteObservations(client, session);
        NPC target = npc(655, player);
        NPC unrelated = npc(656, null);
        NPCComposition lootSource = mock(NPCComposition.class, (proxy, method, args) -> {
            assertEquals("getId", method.getName());
            return 655;
        });
        NPCComposition unmatchedLootSource = mock(NPCComposition.class, (proxy, method, args) -> 0);
        adapter.onGameTick();
        adapter.onGameTick();
        observe("PUBLICCHAT", OAK);
        observe("SPAM", "You get some willow logs.");
        observe("SPAM", "You've been awarded 0 Anima-infused bark.");
        adapter.onItemContainerChanged(new ItemContainerChanged(InventoryID.BANK.getId(), container(new Item(1521, 1))));
        adapter.onItemContainerChanged(new ItemContainerChanged(InventoryID.INVENTORY.getId(),
            container(new Item(1511, 1))));
        adapter.onItemContainerChanged(new ItemContainerChanged(InventoryID.EQUIPMENT.getId(),
            container(new Item(1353, 1))));
        adapter.onStatChanged(new StatChanged(Skill.WOODCUTTING, 1000, 20, 21));
        adapter.onStatChanged(new StatChanged(Skill.FISHING, 1050, 20, 20));
        JsonObject withoutInstance = new JsonObject();
        withoutInstance.addProperty("to_region_id", 12850);
        session.observe(42L, ObservationType.REGION_TRANSITION, withoutInstance);
        adapter.onHitsplatApplied(hit(target, 0, true));
        adapter.onHitsplatApplied(hit(target, 100, true));
        adapter.onHitsplatApplied(hit(target, 1, false));
        adapter.onActorDeath(new ActorDeath(unrelated));
        adapter.onNpcLootReceived(new NpcLootReceived(target, List.of()));
        adapter.onServerNpcLoot(new ServerNpcLoot(lootSource, List.of()));
        adapter.onServerNpcLoot(new ServerNpcLoot(lootSource,
            Collections.nCopies(ObservationType.MAX_LOOT_STACKS + 1, new ItemStack(995, 1))));
        adapter.onServerNpcLoot(new ServerNpcLoot(unmatchedLootSource, List.of(new ItemStack(995, 1))));
        flush();
        assertNoPost();

        observe("GAMEMESSAGE", OAK);
        observe("SPAM", BARK);
        adapter.onItemContainerChanged(new ItemContainerChanged(InventoryID.INVENTORY.getId(),
            container(new Item(1521, 1))));
        adapter.onItemContainerChanged(new ItemContainerChanged(InventoryID.INVENTORY.getId(), container()));
        adapter.onItemContainerChanged(new ItemContainerChanged(InventoryID.EQUIPMENT.getId(),
            container(new Item(1351, 1))));
        adapter.onItemContainerChanged(new ItemContainerChanged(InventoryID.EQUIPMENT.getId(),
            container(new Item(1351, 2))));
        adapter.onStatChanged(new StatChanged(Skill.WOODCUTTING, 1037, 20, 20));
        position.set(WorldPoint.fromRegion(12850, 1, 1, 0));
        adapter.onGameTick();
        adapter.onGameTick();
        adapter.onActorDeath(new ActorDeath(target));
        adapter.onHitsplatApplied(hit(target, 1, true));
        adapter.onNpcLootReceived(new NpcLootReceived(unrelated, List.of(new ItemStack(995, 7))));
        adapter.onNpcLootReceived(new NpcLootReceived(unrelated, List.of(new ItemStack(995, 7))));
        List<ItemStack> scriptItems = new ArrayList<>(List.of(new ItemStack(995, 8), new ItemStack(526, 1)));
        adapter.onServerNpcLoot(new ServerNpcLoot(lootSource, scriptItems));
        scriptItems.clear();
        flush();
        JsonArray messages = take().envelope.getAsJsonArray("messages");
        List<String> types = List.of("game_message", "game_message", "inventory_changed", "equipment_changed",
            "skill_xp", "region_transition", "actor_death", "npc_hit", "npc_ground_loot", "npc_ground_loot",
            "server_npc_loot");
        assertEquals(types.size(), messages.size());
        for (int index = 0; index < types.size(); index++)
        {
            JsonObject message = messages.get(index).getAsJsonObject();
            assertEquals(types.get(index), message.get("eventType").getAsString());
            assertEquals(index + 1, message.get("sequence").getAsInt());
            assertEquals(SMOKE_NONCE, message.get("matchedConfigNonce").getAsString());
            assertEquals(1, message.getAsJsonArray("matchingRuleIds").size());
        }
        assertEquals("GAMEMESSAGE", output(messages, 0, "oak-message").get("message_type").getAsString());
        assertEquals(42, output(messages, 1, "bark-award").getAsJsonObject("bark").get("quantity").getAsInt());
        assertEquals(1521, output(messages, 2, "oak-inventory").getAsJsonObject("item").get("id").getAsInt());
        assertEquals(1, output(messages, 2, "oak-inventory").getAsJsonObject("item").get("added").getAsInt());
        assertEquals(1351, output(messages, 3, "equip-bronze-axe").get("item_id").getAsInt());
        assertEquals(37, output(messages, 4, "woodcutting-xp").get("xp_gained").getAsInt());
        assertEquals(12594, output(messages, 5, "region-entry").getAsJsonObject("region").get("previous").getAsInt());
        assertEquals(12850, output(messages, 5, "region-entry").getAsJsonObject("region").get("current").getAsInt());
        assertFalse(output(messages, 5, "region-entry").has("instanced"));
        assertFalse(output(messages, 6, "nearby-death").getAsJsonObject("npc").has("view"));
        assertEquals(1, output(messages, 7, "local-hit").get("damage").getAsInt());
        JsonObject groundLoot = output(messages, 8, "npc-loot");
        assertEquals(656, groundLoot.getAsJsonObject("npc").get("id").getAsInt());
        assertEquals(groundLoot, output(messages, 9, "npc-loot"));
        assertNotEquals(messages.get(8).getAsJsonObject().get("id"), messages.get(9).getAsJsonObject().get("id"));
        JsonObject stack = groundLoot.getAsJsonArray("loot").get(0).getAsJsonObject();
        assertEquals(995, stack.get("itemId").getAsInt());
        assertEquals(7, stack.get("quantity").getAsInt());
        JsonObject serverLoot = output(messages, 10, "server-npc-loot");
        assertEquals(655, serverLoot.getAsJsonObject("npc").get("id").getAsInt());
        assertEquals(2, serverLoot.getAsJsonArray("loot").size());
        assertEquals(ObservationType.stack(995, 8), serverLoot.getAsJsonArray("loot").get(0));
        assertEquals(ObservationType.stack(526, 1), serverLoot.getAsJsonArray("loot").get(1));
        assertFalse(messages.toString().contains(OAK));
        assertNoPost();

        session.setPermission(session.view(), "loot", false);
        adapter.onNpcLootReceived(new NpcLootReceived(target, List.of(new ItemStack(995, 7))));
        adapter.onServerNpcLoot(new ServerNpcLoot(lootSource, List.of(new ItemStack(995, 8))));
        flush();
        JsonArray blocked = take().envelope.getAsJsonArray("messages");
        assertEquals(1, blocked.size());
        assertEquals("permission_change", kind(blocked, 0));

        JsonObject replacement = Wire.object(Wire.bytes(config));
        replacement.addProperty("configNonce", "ground-loot-only");
        JsonArray groundOnly = new JsonArray();
        for (var entry : replacement.getAsJsonArray("rules"))
        {
            JsonObject rule = entry.getAsJsonObject();
            if (rule.get("event").getAsString().equals("npc_ground_loot"))
            {
                JsonObject predicate = rule.getAsJsonArray("where").get(0).getAsJsonObject();
                predicate.addProperty("op", "eq");
                predicate.addProperty("value", 655);
                groundOnly.add(rule);
            }
        }
        replacement.add("rules", groundOnly);
        load(replacement.toString(), url, "ground-loot-only");
        session.setPermission(session.view(), "loot", true);
        adapter.onNpcLootReceived(new NpcLootReceived(unrelated, List.of(new ItemStack(995, 6))));
        adapter.onServerNpcLoot(new ServerNpcLoot(lootSource, List.of(new ItemStack(995, 8))));
        adapter.onNpcLootReceived(new NpcLootReceived(target, List.of(new ItemStack(995, 7))));
        flush();
        JsonArray narrowed = take().envelope.getAsJsonArray("messages");
        assertEquals(2, narrowed.size());
        assertEquals("permission_change", kind(narrowed, 0));
        assertEquals(655, output(narrowed, 1, "npc-loot").getAsJsonObject("npc").get("id").getAsInt());
        assertEquals("ground-loot-only", narrowed.get(1).getAsJsonObject().get("matchedConfigNonce").getAsString());
    }

    @Test
    public void eventBusReportsYewMessagesRepeatedHitsAndInstanceRegionsAcrossWorldHop() throws Exception
    {
        startFixtureSession();
        load(smokeConfig(), FIXTURE_CONFIG, SMOKE_NONCE);
        approve();
        flush();
        take();

        AtomicInteger world = new AtomicInteger(301);
        AtomicReference<GameState> gameState = new AtomicReference<>(GameState.LOGGED_IN);
        AtomicReference<LocalPoint> local = new AtomicReference<>(LocalPoint.fromScene(0, 0));
        WorldPoint firstTemplate = WorldPoint.fromRegion(12594, 0, 0, 0);
        WorldPoint secondTemplate = WorldPoint.fromRegion(12850, 0, 0, 0);
        int[][][] chunks = {{{(firstTemplate.getX() / 8 << 14) | (firstTemplate.getY() / 8 << 3)},
            {(secondTemplate.getX() / 8 << 14) | (secondTemplate.getY() / 8 << 3)}}};
        WorldView instance = mock(WorldView.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "getId": return WorldView.TOPLEVEL;
                case "isInstance": return true;
                case "getPlane": return 0;
                case "getInstanceTemplateChunks": return chunks;
                default: throw new AssertionError(method);
            }
        });
        Player player = mock(Player.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "getName": return "First player";
                case "getLocalLocation": return local.get();
                case "getWorldView": return instance;
                case "getInteracting": return null;
                default: throw new AssertionError(method);
            }
        });
        Client client = mock(Client.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "getAccountHash": return 42L;
                case "getGameState": return gameState.get();
                case "getWorld": return world.get();
                case "getWorldView": return instance;
                case "getTickCount": return 20;
                case "getLocalPlayer": return player;
                case "getSkillExperience": return 1000;
                case "getItemContainer": return container();
                default: throw new AssertionError(method);
            }
        });

        StreamRsPlugin plugin = new StreamRsPlugin();
        setPluginField(plugin, "client", client);
        setPluginField(plugin, "session", session);
        setPluginField(plugin, "observations", new RuneLiteObservations(client, session));
        setPluginField(plugin, "world", world.get());
        setPluginField(plugin, "enabled", true);
        EventBus events = new EventBus(error -> { throw new AssertionError(error); });
        events.register(plugin);

        events.post(new GameTick());
        events.post(new GameTick());
        events.post(chat(ChatMessageType.PUBLICCHAT, "You get some yew logs."));
        events.post(new StatChanged(Skill.FISHING, 1020, 20, 20));
        events.post(chat(ChatMessageType.SPAM, "You swing your axe at the tree."));
        flush();
        assertNoPost();

        NPC npc = npc(655, player);
        events.post(new ActorDeath(npc));
        events.post(hit(npc, 3, true));
        events.post(hit(npc, 3, true));
        events.post(chat(ChatMessageType.SPAM, "You get some yew logs."));
        local.set(LocalPoint.fromScene(8, 0));
        events.post(new GameTick());
        events.post(new GameTick());
        flush();
        JsonArray firstWorld = take().envelope.getAsJsonArray("messages");
        assertEquals(5, firstWorld.size());
        assertEquals(655, output(firstWorld, 0, "nearby-death").getAsJsonObject("npc").get("id").getAsInt());
        assertEquals(output(firstWorld, 1, "local-hit"), output(firstWorld, 2, "local-hit"));
        assertEquals(301, output(firstWorld, 2, "local-hit").get("world").getAsInt());
        assertEquals(20, output(firstWorld, 2, "local-hit").get("tick").getAsInt());
        assertNotEquals(firstWorld.get(1).getAsJsonObject().get("id"), firstWorld.get(2).getAsJsonObject().get("id"));
        assertEquals("SPAM", output(firstWorld, 3, "yew-message").get("message_type").getAsString());
        JsonObject transition = output(firstWorld, 4, "instance-region-entry");
        assertTrue(transition.get("instanced").getAsBoolean());
        assertEquals(12594, transition.getAsJsonObject("region").get("previous").getAsInt());
        assertEquals(12850, transition.getAsJsonObject("region").get("current").getAsInt());

        gameState.set(GameState.HOPPING);
        GameStateChanged hop = new GameStateChanged();
        hop.setGameState(GameState.HOPPING);
        events.post(hop);
        world.set(302);
        local.set(LocalPoint.fromScene(0, 0));
        gameState.set(GameState.LOGGED_IN);
        events.post(hit(npc, 3, true));
        events.post(chat(ChatMessageType.GAMEMESSAGE, "You get some yew logs."));
        events.post(new GameTick());
        events.post(new GameTick());
        flush();
        JsonArray secondWorld = take().envelope.getAsJsonArray("messages");
        assertEquals(2, secondWorld.size());
        assertEquals(302, output(secondWorld, 0, "local-hit").get("world").getAsInt());
        assertEquals("GAMEMESSAGE", output(secondWorld, 1, "yew-message").get("message_type").getAsString());
        JsonObject afterHop = secondWorld.get(0).getAsJsonObject();
        assertEquals(1, afterHop.get("sequence").getAsInt());
        assertEquals(afterHop.get("sessionId"), secondWorld.get(1).getAsJsonObject().get("sessionId"));
        assertNotEquals(firstWorld.get(0).getAsJsonObject().get("sessionId"), afterHop.get("sessionId"));
        assertNoPost();
    }

    private static void setPluginField(StreamRsPlugin plugin, String name, Object value) throws ReflectiveOperationException
    {
        var field = StreamRsPlugin.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(plugin, value);
    }

    private static ChatMessage chat(ChatMessageType type, String text)
    {
        return new ChatMessage(null, type, "", text, "", 0);
    }

    @Test
    public void inventoryRefreshCanChangeTheItemFilterAndNeedsCategoryApproval() throws Exception
    {
        startFixtureSession();
        load(oakConfig("oak", FIXTURE_UPLOAD), FIXTURE_CONFIG, "oak");
        approve();
        flush();
        take();
        String smoke = smokeConfig();
        recorder.config = smoke;
        session.refresh();
        await(() -> session.view().pending);
        assertFalse(session.wants(42L, ObservationType.INVENTORY_CHANGED));
        approve();
        flush();
        take();

        JsonObject oak = inventoryAdded(1521);
        JsonObject willow = inventoryAdded(1519);
        session.observe(42L, ObservationType.INVENTORY_CHANGED, oak);
        session.setPermission(session.view(), "inventory", false);
        observe("SPAM", OAK);
        flush();
        JsonArray blocked = take().envelope.getAsJsonArray("messages");
        assertEquals(2, blocked.size());
        assertEquals("permission_change", kind(blocked, 0));
        assertEquals("inventory", blocked.get(0).getAsJsonObject().get("category").getAsString());
        assertEquals("game_message", blocked.get(1).getAsJsonObject().get("eventType").getAsString());
        session.setPermission(session.view(), "inventory", true);
        load(smoke.replace(SMOKE_NONCE, "willow-smoke").replace("oak-inventory", "willow-inventory")
            .replace("1521", "1519"), FIXTURE_CONFIG, "willow-smoke");
        session.observe(42L, ObservationType.INVENTORY_CHANGED, oak);
        session.observe(42L, ObservationType.INVENTORY_CHANGED, willow);
        flush();
        JsonArray changed = take().envelope.getAsJsonArray("messages");
        assertEquals(2, changed.size());
        assertEquals(1519, output(changed, 1, "willow-inventory").getAsJsonObject("item").get("id").getAsInt());
    }

    @Test
    public void rejectsFixtureOnlyEventsInProductionAndIllTypedFiltersInFixture() throws Exception
    {
        String smoke = smokeConfig();
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(smoke),
            FixtureEndpoint::parse, false));
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(smoke.replace("1521", "\"1521\"")),
            FixtureEndpoint::parse, true));
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(smoke.replace("\"ne\"", "\"gt\"")),
            FixtureEndpoint::parse, true));
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(smoke.replace("\"inventory\", ", "")),
            FixtureEndpoint::parse, true));
    }

    @Test
    public void localhostFixtureReportsConfigLoadAndAutomaticallyApprovesAfterLogin() throws Exception
    {
        session.suspend();
        BlockingQueue<String> diagnostics = new LinkedBlockingQueue<>();
        try (ConfigStub stub = new ConfigStub(Path.of("fixtures", "smoke.json"), 0, directory.resolve("screenshots")))
        {
            LocalState state = new LocalState(directory);
            state.setEventUrl(stub.url().toString());
            session = new StreamSession(state, http, time, time.nanoseconds::get,
                FixtureEndpoint::parse, true, stub.url(), diagnostics::add);
            session.start();
            assertEquals("plugin enabled.", diagnostics.poll(2, TimeUnit.SECONDS));
            assertEquals("Loading event config…", diagnostics.poll(2, TimeUnit.SECONDS));
            assertEquals("config loaded (" + SMOKE_NONCE + ").", diagnostics.poll(2, TimeUnit.SECONDS));
            assertEquals("waiting for OSRS login to enable localhost sharing.", diagnostics.poll(2, TimeUnit.SECONDS));
            assertNotNull(session.view().offered);
            flush();
            assertNoPost();

            session.setAccount(42L, "First player");
            assertEquals("sharing approved for combat, equipment, game_messages, inventory, location, loot, xp.",
                diagnostics.poll());
            flush();
            JsonArray messages = take().envelope.getAsJsonArray("messages");
            assertEquals("permission_snapshot", kind(messages, 0));
            assertTrue(messages.get(0).getAsJsonObject().getAsJsonObject("categories").get("inventory").getAsBoolean());

            session.setPermission(session.view(), "inventory", false);
            session.setAccount(null, null);
            session.setAccount(42L, "First player");
            assertFalse(session.view().approval.allows("inventory"));
            session.stopSharing(session.view());
            session.setAccount(null, null);
            session.setAccount(42L, "First player");
            observe("SPAM", OAK);
            flush();
            assertNull(session.view().approval);
            assertNoPost();
        }
    }

    @Test
    public void canRestartTheConfigServerAndReloadWithoutRestartingTheClient() throws Exception
    {
        session.suspend();
        Path original = directory.resolve("oak-config.json");
        String uploadUrl = "http://127.0.0.1:8765/recorded-submissions";
        Files.writeString(original, oakConfig("oak-before-restart", uploadUrl));
        java.net.URI url;
        String participant;
        try (ConfigStub stub = new ConfigStub(original, 0, directory.resolve("screenshots")))
        {
            url = stub.url();
            LocalState state = new LocalState(directory);
            state.setEventUrl(url.toString());
            session = new StreamSession(state, http, time, time.nanoseconds::get,
                FixtureEndpoint::parse, true, url, message -> {});
            session.start();
            session.setAccount(42L, "First player");
            await(() -> session.view().approval != null);
            flush();
            participant = take().envelope.get("participantId").getAsString();
        }

        session.refresh();
        await(() -> session.view().status.equals("Could not fetch event config."));
        observe("SPAM", OAK);
        flush();
        assertEquals("oak-before-restart", take().envelope.get("configNonce").getAsString());

        Path replacement = directory.resolve("bark-config.json");
        Files.writeString(replacement, barkConfig("bark-after-restart", uploadUrl));
        try (ConfigStub restarted = new ConfigStub(replacement, url.getPort(), directory.resolve("screenshots")))
        {
            assertEquals(url, restarted.url());
            session.refresh();
            await(() -> session.view().active != null && session.view().active.nonce.equals("bark-after-restart"));
            observe("SPAM", OAK);
            observe("SPAM", BARK);
            flush();
            Post post = take();
            assertEquals(participant, post.envelope.get("participantId").getAsString());
            JsonArray messages = post.envelope.getAsJsonArray("messages");
            assertEquals(1, messages.size());
            assertEquals(42, output(messages, 0, "bark-tile").getAsJsonObject("bark").get("quantity").getAsInt());
        }
    }

    @Test
    public void fixtureAutoApprovalRequiresItsOwnConfigUrlAndALoopbackReceiver() throws Exception
    {
        session.suspend();
        java.net.URI fixture = java.net.URI.create(FIXTURE_CONFIG);
        session = new StreamSession(new LocalState(directory), http, time, time.nanoseconds::get,
            FixtureEndpoint::parse, true, fixture, message -> {});
        session.start();
        session.setAccount(42L, "First player");
        String smoke = smokeConfig();
        load(oakConfig("remote-receiver", UPLOAD), fixture.toString(), "remote-receiver");
        assertNull(session.view().approval);
        observe("SPAM", OAK);
        flush();
        assertNoPost();
        approve();
        flush();
        assertEquals(UPLOAD, take().url);

        load(smoke, "http://127.0.0.1:8766/config", SMOKE_NONCE);
        assertNull(session.view().approval);
        flush();
        assertNoPost();

        load(smoke, fixture.toString(), SMOKE_NONCE);
        assertNotNull(session.view().approval);
        flush();
        assertEquals("permission_snapshot", kind(take().envelope.getAsJsonArray("messages"), 0));
    }

    @Test
    public void cowAndCalfNeedBothKindsWithinTenSecondsAcrossPosts() throws Exception
    {
        startFixtureSession();
        load(Files.readString(Path.of("fixtures", "cow-and-calf.json")), FIXTURE_CONFIG, "cow-and-calf-1");
        approve();
        flush();
        take();
        reportCowLoot(2790);
        reportCowLoot(2793);
        flush();
        assertEquals(2, take().envelope.getAsJsonArray("messages").size());
        assertNull(announcements.poll());
        time.advance(Duration.ofSeconds(4).plusNanos(1));
        reportCowLoot(2792);
        reportCowLoot(2794);
        flush();
        take();
        assertNull(announcements.poll());
        time.advance(Duration.ofSeconds(4));
        reportCowLoot(2791);
        flush();
        take();
        assertEquals("Player completed cow-and-calf", announcements.poll());
        reportCowLoot(2792);
        flush();
        take();
        assertNull(announcements.poll());
    }

    @Test
    public void adultThenCalfInOnePostCompletesOnce() throws Exception
    {
        startFixtureSession();
        load(Files.readString(Path.of("fixtures", "cow-and-calf.json")), FIXTURE_CONFIG, "cow-and-calf-1");
        approve();
        flush();
        take();
        reportCowLoot(2789);
        reportCowLoot(2796);
        reportCowLoot(2795);
        time.advance(Duration.ofSeconds(2));
        reportCowLoot(2794);
        flush();
        assertEquals(2, take().envelope.getAsJsonArray("messages").size());
        assertEquals("Player completed cow-and-calf", announcements.poll());
        assertNull(announcements.poll());
    }

    private void reportCowLoot(int npcId)
    {
        JsonObject fields = new JsonObject();
        fields.addProperty("npc_id", npcId);
        session.observe(42L, ObservationType.NPC_GROUND_LOOT, fields);
    }

    @Test
    public void heartbeatSwitchesFishingToRedwoodWithoutAnotherGet() throws Exception
    {
        session.suspend();
        Path live = directory.resolve("live.json");
        try (ConfigStub stub = new ConfigStub(live, 0, directory.resolve("screenshots")))
        {
            String receiver = stub.url().resolve("/recorded-submissions").toString();
            Files.writeString(live, Files.readString(Path.of("fixtures", "fishing-loot.json"))
                .replace(FIXTURE_UPLOAD, receiver));
            LocalState state = new LocalState(directory);
            state.setEventUrl(stub.url().toString());
            List<String> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
            OkHttpClient client = StreamSession.httpClient(new OkHttpClient.Builder())
                .dispatcher(http.dispatcher()).addInterceptor(chain -> {
                    requests.add(chain.request().method());
                    return chain.proceed(chain.request());
                }).build();
            session = new StreamSession(state, client, time, time.nanoseconds::get,
                FixtureEndpoint::parse, true, stub.url(), ignored -> {});
            session.start();
            session.setAccount(42L, "First player");
            await(() -> session.view().approval != null);
            flush();
            await(() -> session.view().queueDepth == 0);
            assertEquals("fishing-1", session.view().active.nonce);
            Files.writeString(live, Files.readString(Path.of("fixtures", "redwood.json"))
                .replace(FIXTURE_UPLOAD, receiver));
            time.advance(Duration.ofMinutes(1));
            session.pump();
            flush();
            await(() -> session.view().active.nonce.equals("redwood-1"));
            assertNotNull(session.view().approval);
            assertEquals(1, session.view().queueDepth);
            flush();
            await(() -> session.view().queueDepth == 0);
            assertEquals(List.of("GET", "POST", "POST", "POST"), requests);
        }
    }

    @Test
    public void refreshFishingToRedwoodKeepsApprovalAndReplacesRules() throws Exception
    {
        startFixtureSession();
        load(Files.readString(Path.of("fixtures", "fishing-loot.json")), FIXTURE_CONFIG, "fishing-1");
        approve();
        flush();
        take();
        load(Files.readString(Path.of("fixtures", "redwood.json")), FIXTURE_CONFIG, "redwood-1");
        JsonObject xp = new JsonObject();
        xp.addProperty("skill", "FISHING");
        xp.addProperty("xp_delta", 350);
        session.observe(42L, ObservationType.SKILL_XP, xp);
        xp.addProperty("skill", "FIREMAKING");
        xp.addProperty("xp_delta", 349);
        session.observe(42L, ObservationType.SKILL_XP, xp);
        xp.addProperty("xp_delta", 350);
        session.observe(42L, ObservationType.SKILL_XP, xp);
        flush();
        JsonArray messages = take().envelope.getAsJsonArray("messages");
        assertEquals(1, messages.size());
        assertEquals(350, output(messages, 0, "redwood-burn").get("xp_delta").getAsInt());
    }

    private EventBus variableEvents() throws Exception
    {
        Client client = mock(Client.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "getAccountHash": return 42L;
                case "getGameState": return GameState.LOGGED_IN;
                case "getWorld": return 301;
                default: throw new AssertionError(method);
            }
        });
        StreamRsPlugin plugin = new StreamRsPlugin();
        setPluginField(plugin, "client", client);
        setPluginField(plugin, "world", 301);
        setPluginField(plugin, "observations", new RuneLiteObservations(client, session));
        setPluginField(plugin, "enabled", true);
        EventBus events = new EventBus(error -> { throw new AssertionError(error); });
        events.register(plugin);
        return events;
    }

    @Test
    public void varplayersReportOnlyApprovedMatchingRawChanges() throws Exception
    {
        String json = Files.readString(Path.of("fixtures", "varplayer.json")).replace(FIXTURE_UPLOAD, UPLOAD);
        load(json, CONFIG, "varplayer-1");
        EventBus events = variableEvents();
        VarbitChanged change = new VarbitChanged();
        change.setVarpId(173);
        change.setLongValue(1);
        events.post(change);
        flush();
        assertNoPost();
        approve();
        flush();
        take();

        change.setVarbitId(173);
        events.post(change);
        change.setVarbitId(-1);
        change.setVarpId(174);
        events.post(change);
        change.setVarpId(173);
        change.setLongValue(1L << 32);
        events.post(change);
        change.setLongValue(Integer.MIN_VALUE);
        events.post(change);
        change.setLongValue(0);
        events.post(change);
        flush();
        JsonArray sent = take().envelope.getAsJsonArray("messages");
        assertEquals(2, sent.size());
        assertEquals("varplayer_changed", sent.get(0).getAsJsonObject().get("eventType").getAsString());
        assertEquals(173, output(sent, 0, "diagnostic.run").get("varplayer_id").getAsInt());
        assertEquals(Integer.MIN_VALUE, output(sent, 0, "diagnostic.run").get("value").getAsInt());
        assertEquals(0, output(sent, 1, "diagnostic.run").get("value").getAsInt());
    }

    @Test
    public void varbitsReportOnlyApprovedMatchingChanges() throws Exception
    {
        String json = Files.readString(Path.of("fixtures", "varbit.json")).replace(FIXTURE_UPLOAD, UPLOAD);
        load(json, CONFIG, "varbit-1");
        EventBus events = variableEvents();
        VarbitChanged change = new VarbitChanged();
        change.setVarbitId(4104);
        change.setLongValue(1);
        events.post(change);
        flush();
        assertNoPost();
        approve();
        flush();
        take();
        VarbitChanged varp = new VarbitChanged();
        varp.setVarpId(4104);
        events.post(varp);
        change.setVarbitId(4103);
        events.post(change);
        change.setVarbitId(4104);
        change.setLongValue(1L << 32);
        events.post(change);
        change.setLongValue(1);
        events.post(change);
        change.setLongValue(0);
        events.post(change);
        flush();
        JsonArray sent = take().envelope.getAsJsonArray("messages");
        assertEquals(2, sent.size());
        assertEquals("varbit_changed", sent.get(0).getAsJsonObject().get("eventType").getAsString());
        assertEquals(4104, output(sent, 0, "diagnostic.thick-skin").get("varbit_id").getAsInt());
        assertEquals(1, output(sent, 0, "diagnostic.thick-skin").get("value").getAsInt());
        assertEquals(0, output(sent, 1, "diagnostic.thick-skin").get("value").getAsInt());
    }

    @Test
    public void activityLootUsesSeparateConsentAndProjectsEachRulesMatchingStacks() throws Exception
    {
        String json = Files.readString(Path.of("fixtures", "barrows.json")).replace(FIXTURE_UPLOAD, UPLOAD);
        JsonObject config = Wire.object(Wire.bytes(json));
        JsonArray rules = config.getAsJsonArray("rules");
        // Exercise only item-qualified rules, without the fixture's source-only diagnostic.
        rules.remove(0);
        JsonObject coins = rules.get(0).getAsJsonObject().deepCopy();
        coins.addProperty("id", "coins");
        JsonArray where = coins.getAsJsonArray("where");
        JsonArray ids = new JsonArray();
        ids.add(995);
        where.get(1).getAsJsonObject().add("value", ids);
        where.get(2).getAsJsonObject().addProperty("value", 10);
        rules.add(coins);
        load(config.toString(), CONFIG, "barrows-1");
        Client client = mock(Client.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "getAccountHash": return 42L;
                case "getGameState": return GameState.LOGGED_IN;
                case "getWorld": return 301;
                default: throw new AssertionError(method);
            }
        });
        StreamRsPlugin plugin = new StreamRsPlugin();
        setPluginField(plugin, "observations", new RuneLiteObservations(client, session));
        setPluginField(plugin, "enabled", true);
        EventBus events = new EventBus(error -> { throw new AssertionError(error); });
        events.register(plugin);
        List<ItemStack> items = List.of(new ItemStack(4708, 1), new ItemStack(995, 11),
            new ItemStack(4710, 1), new ItemStack(526, 50));
        LootReceived reward = new LootReceived("Barrows", -1, LootRecordType.EVENT, items, 1, "private");
        events.post(reward);
        flush();
        assertNoPost();
        approve();
        flush();
        take();
        time.advance(Duration.ofMinutes(1));
        session.pump();
        flush();
        assertFalse(messages(take(), "heartbeat").get(0).get("lootTrackerActive").getAsBoolean());
        session.setLootTrackerActive(true);
        for (LootRecordType type : LootRecordType.values())
        {
            if (type != LootRecordType.EVENT)
            {
                events.post(new LootReceived("Barrows", -1, type, items, 1, null));
            }
        }
        events.post(new LootReceived("Lunar Chest", -1, LootRecordType.EVENT, items, 1, null));
        events.post(new LootReceived("Barrows", -1, LootRecordType.EVENT,
            List.of(new ItemStack(995, 1), new ItemStack(526, 50)), 1, null));
        events.post(reward);
        events.post(new LootReceived("Barrows", -1, LootRecordType.EVENT, items, 1, null));
        flush();
        JsonArray sent = take().envelope.getAsJsonArray("messages");
        assertEquals(2, sent.size());
        assertNotEquals(sent.get(0).getAsJsonObject().get("id"), sent.get(1).getAsJsonObject().get("id"));
        for (int i = 0; i < 2; i++)
        {
            assertEquals("activity_loot", sent.get(i).getAsJsonObject().get("eventType").getAsString());
            JsonObject ahrim = output(sent, i, "ahrim");
            assertEquals("barrows", ahrim.get("source").getAsString());
            JsonArray pieces = ahrim.getAsJsonArray("items");
            assertEquals(2, pieces.size());
            assertEquals(ObservationType.stack(4708, 1), pieces.get(0));
            assertEquals(ObservationType.stack(4710, 1), pieces.get(1));
            JsonArray money = output(sent, i, "coins").getAsJsonArray("items");
            assertEquals(1, money.size());
            assertEquals(ObservationType.stack(995, 11), money.get(0));
        }
        JsonObject all = Wire.object(Wire.bytes(json));
        all.addProperty("configNonce", "activities-2");
        JsonArray diagnostic = all.getAsJsonArray("rules");
        diagnostic.remove(1);
        JsonObject source = diagnostic.get(0).getAsJsonObject().getAsJsonArray("where").get(0).getAsJsonObject();
        source.addProperty("op", "matches");
        source.addProperty("value", ".*");
        load(all.toString(), CONFIG, "activities-2");
        events.post(new LootReceived("Unreviewed activity", -1, LootRecordType.EVENT, items, 1, null));
        events.post(new LootReceived("Barrows", -1, LootRecordType.EVENT, List.of(), 1, null));
        events.post(new LootReceived("Barrows", -1, LootRecordType.EVENT,
            Collections.nCopies(33, items.get(0)), 1, null));
        JsonArray sources = Wire.object(Files.readAllBytes(Path.of("design", "catalog-v2.json")))
            .getAsJsonObject("events").getAsJsonObject("activity_loot").getAsJsonArray("sources");
        for (String name : List.of("Barrows", "Chambers of Xeric", "Theatre of Blood", "Tombs of Amascut",
            "Lunar Chest", "Fortis Colosseum", "Doom of Mokhaiotl", "Guardians of the Rift",
            "Reward pool (Tempoross)", "Reward cart (Wintertodt)"))
        {
            events.post(new LootReceived(name, -1, LootRecordType.EVENT, items, 1, null));
        }
        flush();
        JsonArray activities = take().envelope.getAsJsonArray("messages");
        assertEquals(sources.size(), activities.size());
        for (int i = 0; i < sources.size(); i++)
        {
            JsonObject projection = output(activities, i, "diagnostic.barrows");
            assertEquals(1, projection.size());
            assertEquals(sources.get(i), projection.get("source"));
        }
        session.setPermission(session.view(), "activity_loot", false);
        flush();
        take();
        events.post(reward);
        flush();
        assertNoPost();
    }

    @Test
    public void remoteFishingFiltersCapturesAndRequiresOneMatchingLootStack() throws Exception
    {
        String json = Files.readString(Path.of("fixtures", "fishing-loot.json")).replace(FIXTURE_UPLOAD, UPLOAD);
        load(json, CONFIG, "fishing-1");
        observe("SPAM", "You catch some shrimps.");
        flush();
        assertNoPost();
        approve();
        flush();
        assertEquals(UPLOAD, take().url);
        observe("PUBLICCHAT", "You catch some shrimps.");
        observe("SPAM", "Your kill count is: 9.");
        JsonObject loot = new JsonObject();
        loot.addProperty("npc_id", 655);
        JsonArray stacks = new JsonArray();
        stacks.add(ObservationType.stack(995, 1));
        stacks.add(ObservationType.stack(526, 20));
        loot.add("items", stacks);
        session.observe(42L, ObservationType.NPC_GROUND_LOOT, loot);
        flush();
        assertNoPost();
        observe("GAMEMESSAGE", "You catch some <col=ffffff>shrimps</col>.");
        observe("SPAM", "Your kill count is: 10.");
        stacks.add(ObservationType.stack(995, 10));
        session.observe(42L, ObservationType.NPC_GROUND_LOOT, loot);
        JsonObject xp = new JsonObject();
        xp.addProperty("skill", "FISHING");
        xp.addProperty("xp_delta", 10);
        session.observe(42L, ObservationType.SKILL_XP, xp);
        flush();
        JsonArray messages = take().envelope.getAsJsonArray("messages");
        assertEquals(4, messages.size());
        assertEquals("GAMEMESSAGE", output(messages, 0, "catch").get("message_type").getAsString());
        assertEquals(10, output(messages, 1, "kill-count").get("quantity").getAsInt());
        assertEquals(655, output(messages, 2, "coins").get("npc_id").getAsInt());
        assertEquals(10, output(messages, 3, "fishing").get("xp_delta").getAsInt());
        assertFalse(messages.toString().contains("shrimps"));
    }

    @Test
    public void wideningMessageCatalogNeedsFreshApproval() throws Exception
    {
        load(oakConfig("old", UPLOAD), CONFIG, "old");
        approve();
        flush();
        take();
        JsonObject next = Wire.object(Wire.bytes(oakConfig("new", UPLOAD)));
        next.addProperty("catalogVersion", 2);
        recorder.config = next.toString().replace(OAK, "You catch some shrimps.");
        session.refresh();
        await(() -> session.view().pending);
        assertEquals(1, session.view().active.catalogVersion);
        observe("SPAM", "You catch some shrimps.");
        flush();
        assertNoPost();
        approve();
        assertEquals(2, session.view().active.catalogVersion);
    }

    @Test
    public void expandedCatalogRequiresLiteralLoopbackConfigSourceAndReceiver() throws Exception
    {
        startFixtureSession();
        String smoke = smokeConfig();
        recorder.config = smoke;
        session.setEventUrl(CONFIG);
        await(() -> session.view().configFailures == 1);
        assertNull(session.view().active);

        recorder.config = smoke.replace(FIXTURE_UPLOAD, UPLOAD);
        session.setEventUrl(FIXTURE_CONFIG);
        await(() -> session.view().configFailures == 2);
        assertNull(session.view().active);

        load(smoke, FIXTURE_CONFIG, SMOKE_NONCE);
        assertTrue(session.view().active.requests(ObservationType.INVENTORY_CHANGED));
    }

    @Test
    public void remoteReceiverCannotIntroduceExpandedCatalogThroughAResponse() throws Exception
    {
        startFixtureSession();
        load(oakConfig("game-only", UPLOAD), FIXTURE_CONFIG, "game-only");
        String replacement = smokeConfig();
        recorder.responseBody = body -> optional(body, "replacementConfig", replacement);
        approve();
        flush();
        assertEquals("permission_snapshot", kind(take().envelope.getAsJsonArray("messages"), 0));
        assertEquals("game-only", session.view().active.nonce);
        assertFalse(session.view().pending);
        flush();
        Post response = take();
        assertEquals(UPLOAD, response.url);
        JsonObject receipt = messages(response, "config_receipt").get(0);
        assertEquals(SMOKE_NONCE, receipt.get("candidateConfigNonce").getAsString());
        assertEquals("rejected", receipt.get("outcome").getAsString());
        assertEquals("invalid_config", receipt.get("reason").getAsString());
    }

    @Test
    public void regularPlanCannotResumeLegacyExpandedApprovalAndQueueOnRemoteReceiver() throws Exception
    {
        startFixtureSession();
        String config = oakConfig("game-only", UPLOAD);
        load(config, FIXTURE_CONFIG, "game-only");
        approve();
        observe("GAMEMESSAGE", OAK);
        session.suspend();

        LocalState state = new LocalState(directory);
        String binding = LocalState.binding(42L, FixtureEndpoint.parse(FIXTURE_CONFIG), EventConfig.parse(Wire.bytes(config)));
        LocalState.Approval regular = state.approval(binding);
        LocalState.Approval legacy = new LocalState.Approval(regular.participant, regular.expires,
            Map.of("game_messages", true, "combat", true), regular.sequence, regular.selection, Set.of());
        JsonObject saved = Wire.object(Base64.getDecoder().decode(state.queues().get(binding)));
        JsonArray records = saved.getAsJsonArray("records");
        JsonObject hit = records.get(1).getAsJsonObject().getAsJsonObject("message");
        hit.addProperty("eventType", "npc_hit");
        records.set(1, new DeliveryJournal(directory).encode(new DeliveryProtocol.Record(hit, time.nanoseconds.get()),
            new java.util.HashSet<>()));
        String queue = Base64.getEncoder().encodeToString(Wire.bytes(saved.toString()));
        state.commitDelivery(Map.of(binding, queue), binding, legacy, false, null);

        restartFixture(42L);
        assertNull(session.view().approval);
        assertTrue(new LocalState(directory).queues().isEmpty());
        approve();
        flush();
        JsonArray sent = take().envelope.getAsJsonArray("messages");
        assertEquals(1, sent.size());
        assertEquals("permission_snapshot", kind(sent, 0));
        assertEquals(1, sent.get(0).getAsJsonObject().getAsJsonObject("categories").size());
    }

    @Test
    public void pairedCombatUsesHitGearAndDeathTimeWithoutRequiringLoot() throws Exception
    {
        startFixtureSession();
        load(Files.readString(Path.of("fixtures", "cow-gear.json")), FIXTURE_CONFIG, "cow-gear-1");
        approve();
        flush();
        take();
        Player player = mock(Player.class, (proxy, method, args) -> null);
        NPC cow = npc(2793, player);
        NPC calf = npc(2801, player);
        AtomicReference<ItemContainer> worn = new AtomicReference<>(container(new Item(31113, 1)));
        AtomicInteger tick = new AtomicInteger(100);
        Client client = mock(Client.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "getGameState": return GameState.LOGGED_IN;
                case "getAccountHash": return 42L;
                case "getWorld": return 337;
                case "getTickCount": return tick.get();
                case "getLocalPlayer": return player;
                case "getItemContainer": return worn.get();
                default: throw new AssertionError(method);
            }
        });
        RuneLiteObservations adapter = new RuneLiteObservations(client, session);
        adapter.onHitsplatApplied(hit(calf, 6, true)); // right item, wrong slot
        adapter.onActorDeath(new ActorDeath(calf));
        worn.set(container(null, null, null, new Item(12926, 1)));
        adapter.onHitsplatApplied(hit(calf, 6, true)); // wrong item
        adapter.onActorDeath(new ActorDeath(calf));
        adapter.onHitsplatApplied(hit(cow, 8, true));
        worn.set(container(null, null, null, new Item(31113, 1)));
        adapter.onActorDeath(new ActorDeath(cow));
        adapter.onNpcLootReceived(new NpcLootReceived(calf, List.of(new ItemStack(1739, 1))));
        flush();
        take();
        assertNull(announcements.poll());
        tick.addAndGet(10);
        adapter.onActorDeath(new ActorDeath(calf));
        adapter.onHitsplatApplied(hit(calf, 6, false));
        assertNull(announcements.poll());
        adapter.onHitsplatApplied(hit(calf, 6, true));
        flush();
        take();
        assertEquals("Player completed cow-gear", announcements.poll());
        assertNull(announcements.poll());
    }

    @Test
    public void betaEvidenceUsesEventTimeSlotsAndStandaloneDeathAndAcquisition() throws Exception
    {
        startFixtureSession();
        load(Files.readString(Path.of("fixtures", "beta.json")), "http://127.0.0.1:8765/config", "beta-evidence-1");
        approve();
        Player player = mock(Player.class, (proxy, method, args) -> null);
        NPC cow = npc(2793, player);
        AtomicReference<ItemContainer> worn = new AtomicReference<>(container());
        AtomicReference<ItemContainer> bag = new AtomicReference<>();
        Client client = mock(Client.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "getGameState": return GameState.LOGGED_IN;
                case "getAccountHash": return 42L;
                case "getWorld": return 337;
                case "getTickCount": return 42;
                case "getLocalPlayer": return player;
                case "getItemContainer": return (int) args[0] == InventoryID.EQUIPMENT.getId() ? worn.get() : bag.get();
                default: throw new AssertionError(method);
            }
        });
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<String> watermark = new AtomicReference<>();
        byte[] image = RuneLiteScreenshot.encode(evidenceFrame(false, false, 640, 80));
        StreamSession.ScreenshotSource frames = new StreamSession.ScreenshotSource()
        {
            @Override
            public void request(ScreenshotChatVisibility mode, BooleanSupplier allowed, Consumer<byte[]> complete)
            {
                assertTrue(allowed.getAsBoolean());
                requests.incrementAndGet();
                complete.accept(image);
            }

            @Override
            public void request(ScreenshotChatVisibility mode, String id, BooleanSupplier allowed, Consumer<byte[]> complete)
            {
                if (id != null)
                {
                    watermark.set(id);
                }
                request(mode, allowed, complete);
            }
        };
        RuneLiteObservations adapter = new RuneLiteObservations(client, session, frames);
        adapter.onActorDeath(new ActorDeath(cow));
        Item[] gear = {null, new Item(1351, 1)};
        worn.set(container(gear));
        adapter.onHitsplatApplied(hit(cow, 2, true));
        gear[1] = new Item(1321, 1);
        adapter.onHitsplatApplied(hit(cow, 2, true));
        gear[1] = new Item(1, 1);

        bag.set(container(new Item(1521, 1)));
        adapter.onGameTick();
        inventory(adapter, new Item(1521, 1), new Item(995, 5));
        inventory(adapter);
        inventory(adapter, new Item(1521, 1));
        inventory(adapter, new Item(1521, 1), new Item(995, 2));
        inventory(adapter);
        inventory(adapter, new Item(1521, 1));
        flush();
        Post post = take();
        List<JsonObject> observations = messages(post, "observation");
        assertEquals(5, observations.size());
        JsonObject death = observations.get(0);
        assertEquals(List.of("death-evidence", "death-gear"), java.util.stream.StreamSupport.stream(
            death.getAsJsonArray("matchingRuleIds").spliterator(), false).map(JsonElement::getAsString)
            .collect(java.util.stream.Collectors.toList()));
        assertEquals(death.get("id").getAsString(), watermark.get());
        assertEquals("unavailable", evidence(death, "inventory").get("status").getAsString());
        assertFalse(evidence(death, "inventory").has("items"));
        assertEquals(0, evidence(death, "equipment").getAsJsonArray("items").size());
        assertEquals(2, post.screenshots.size());
        assertEquals(2, requests.get());
        for (int index = 1; index <= 2; index++)
        {
            JsonObject item = evidence(observations.get(index), "equipment").getAsJsonArray("items").get(0).getAsJsonObject();
            assertEquals(1, item.get("slot").getAsInt());
            assertEquals(index == 1 ? 1351 : 1321, item.get("itemId").getAsInt());
            assertEquals(1, item.get("quantity").getAsInt());
        }
        assertNotEquals(observations.get(1).get("id"), observations.get(2).get("id"));
        assertNotNull(evidence(observations.get(3), "screenshot"));
        assertNull(evidence(observations.get(4), "screenshot"));
        assertEquals(1, session.view().screenshotsOmitted);

        byte[] marked = RuneLiteScreenshot.encode(evidenceFrame(false, false, 640, 80),
            death.get("id").getAsString() + "  " + time.instant());
        BufferedImage measured = ImageIO.read(new ByteArrayInputStream(marked));
        assertNotEquals(ImageIO.read(new ByteArrayInputStream(image)).getRGB(2, 79), measured.getRGB(2, 79));
    }

    @Test
    public void betaOnlyAllowsLoopbackCatalogPredicatesAndExplicitSnapshotDisclosure() throws Exception
    {
        startFixtureSession();
        String beta = Files.readString(Path.of("fixtures", "beta.json"));
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(beta)));
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(beta.replace("\"gte\"", "\"lte\"")),
            FixtureEndpoint::parse, true));
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(
            Wire.bytes(beta.replace("\"inventory\", \"screenshot\", \"watermark\"", "\"inventory\", \"watermark\"")),
            FixtureEndpoint::parse, true));
        String alpha = beta.replace("beta-evidence-1", "alpha-scope")
            .replaceAll(",\\s*\"evidence\"\\s*:\\s*\\[[^\\]]*\\]", "");
        load(alpha, "http://127.0.0.1:8765/config", "alpha-scope");
        // Simulate an Alpha-era approval, where equipment and inventory referred to changes only.
        approve();
        flush();
        take();
        recorder.responseBody = body -> optional(body, "replacementConfig", beta);
        JsonObject death = new JsonObject();
        death.addProperty("npc_id", 2793);
        session.observe(42L, ObservationType.ACTOR_DEATH, death);
        flush();
        take();
        assertTrue(session.view().pending);
        assertEquals("alpha-scope", session.view().active.nonce);
        assertTrue(session.view().approval.containerScope.isEmpty());
        approve();
        assertEquals("beta-evidence-1", session.view().active.nonce);
        assertEquals(java.util.Set.of("equipment", "inventory"), session.view().approval.containerScope);
        flush();
        assertEquals(2, messages(take(), "permission_snapshot").get(0).get("permissionSeq").getAsInt());
    }

    @Test
    public void betaReconcilesOptionalUpdatesAndFencesOldResponseAfterNonceCycles() throws Exception
    {
        load(oakConfig("one", UPLOAD), CONFIG, "one");
        approve();
        flush();
        take();
        recorder.responseBody = body -> optional(optional(body, "status", "\"Replacement applied\""), "replacementConfig",
            barkConfig("two", UPLOAD));
        observe("SPAM", OAK);
        flush();
        assertEquals("one", take().envelope.get("configNonce").getAsString());
        assertEquals("two", session.view().active.nonce);
        assertEquals("Replacement applied", session.view().status);
        flush();
        assertEquals("active", messages(take(), "config_receipt").get(0).get("outcome").getAsString());

        recorder.responseBody = body -> optional(optional(body, "status", "true"), "replacementConfig",
            "{\"schemaVersion\":1,\"schemaVersion\":1}");
        observe("SPAM", BARK);
        flush();
        JsonObject updated = take().envelope;
        assertEquals("two", updated.get("configNonce").getAsString());
        assertEquals(42, output(updated.getAsJsonArray("messages"), 0, "bark-tile")
            .getAsJsonObject("bark").get("quantity").getAsInt());
        flush();
        assertEquals("rejected", messages(take(), "config_receipt").get(0).get("outcome").getAsString());
        assertEquals(0, session.view().queueDepth);
        assertEquals("two", session.view().active.nonce);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        recorder.responseBody = body -> {
            entered.countDown();
            try
            {
                if (!release.await(5, TimeUnit.SECONDS))
                {
                    throw new AssertionError("Test never released the delayed response");
                }
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return optional(optional(body, "status", "\"stale\""), "replacementConfig", oakConfig("stale", UPLOAD));
        };
        try
        {
            observe("SPAM", BARK);
            flush();
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            load(oakConfig("one", UPLOAD), CONFIG, "one");
            load(barkConfig("two", UPLOAD), CONFIG, "two");
        }
        finally
        {
            release.countDown();
        }
        take();
        assertEquals("two", session.view().active.nonce);
        assertNotEquals("stale", session.view().status);
        assertEquals(0, session.view().queueDepth);
        recorder.responseBody = body -> optional(body, "replacementConfig", barkConfig("two", UPLOAD));
        time.advance(Duration.ofSeconds(61));
        session.pump();
        flush();
        Post heartbeat = take();
        assertEquals("two", heartbeat.envelope.get("configNonce").getAsString());
        JsonObject message = messages(heartbeat, "heartbeat").get(0);
        assertEquals("two", message.get("configNonce").getAsString());
        assertEquals("0.3.0-rc.3", message.get("pluginVersion").getAsString());
        assertFalse(message.has("lootTrackerActive"));
        assertTrue(message.get("createdAt").getAsString().endsWith("Z"));
    }

    @Test
    public void betaRestartsWithExactMultipartAttemptAndReceiverProcessesIdOnce() throws Exception
    {
        startFixtureSession();
        load(screenshotConfig(), "http://127.0.0.1:8765/config", "screenshot-smoke-1");
        approve();
        byte[] png = RuneLiteScreenshot.encode(evidenceFrame(false, false, 64, 64));
        recorder.loseNextAcknowledgment = true;
        session.observe(42L, "SPAM", OAK, (mode, allowed, done) -> done.accept(png));
        flush();
        Post first = take();
        assertEquals(1, recorder.processedObservations());
        assertEquals("Player completed oak-screenshot", announcements.poll(2, TimeUnit.SECONDS));
        restartFixture(98L);
        flush();
        assertNoPost();
        session.setAccount(42L, "First player");
        flush();
        Post retry = take();
        assertEquals(first.digest, retry.digest);
        assertEquals(first.envelope, retry.envelope);
        assertEquals(1, recorder.processedObservations());
        retry.acknowledgment.getAsJsonArray("receipts").forEach(receipt ->
            assertEquals("duplicate", receipt.getAsJsonObject().get("result").getAsString()));
        assertNull(announcements.poll(100, TimeUnit.MILLISECONDS));
        assertEquals(0, session.view().queueDepth);
    }

    @Test
    public void betaActivatesApprovedCategoryAndSupersedesOnlyUnsentHeartbeat() throws Exception
    {
        startFixtureSession();
        String initial = oakConfig("before", FIXTURE_UPLOAD).replace("[\"game_messages\"]", "[\"game_messages\",\"combat\"]");
        load(initial, FIXTURE_CONFIG, "before");
        approve();
        flush();
        take();
        String replacement = initial.replace("\"before\"", "\"after\"");
        replacement = replacement.substring(0, replacement.indexOf("\"rules\"")) + "\"rules\":["
            + "{\"id\":\"new-combat\",\"event\":\"actor_death\","
            + "\"where\":[{\"field\":\"npc_id\",\"op\":\"eq\",\"value\":2793}],\"output\":[]}]}";
        final String next = replacement;
        time.advance(Duration.ofSeconds(61));
        session.pump();
        assertEquals(1, session.view().queueDepth);
        // Use GET to supersede a heartbeat still in its batching window.
        load(initial.replace("\"before\"", "\"intermediate\""), FIXTURE_CONFIG, "intermediate");
        assertEquals(0, session.view().queueDepth);
        recorder.responseBody = body -> optional(body, "replacementConfig", next);
        observe("SPAM", OAK);
        flush();
        assertEquals("intermediate", take().envelope.get("configNonce").getAsString());
        assertEquals("after", session.view().active.nonce);
        assertFalse(session.view().pending);
        JsonObject death = new JsonObject();
        death.addProperty("npc_id", 2793);
        session.observe(42L, ObservationType.ACTOR_DEATH, death);
        flush();
        Post observation = take();
        assertEquals("after", observation.envelope.get("configNonce").getAsString());
        assertEquals("new-combat", messages(observation, "observation").get(0)
            .getAsJsonArray("matchingRuleIds").get(0).getAsString());

        recorder.loseNextAcknowledgment = true;
        time.advance(Duration.ofSeconds(61));
        session.pump();
        flush();
        Post heartbeat = take();
        time.advance(Duration.ofSeconds(61));
        session.pump();
        Post retry = take();
        assertEquals(1, messages(heartbeat, "heartbeat").size());
        assertEquals(1, messages(retry, "heartbeat").size());
        assertEquals(heartbeat.digest, retry.digest);
    }

    @Test
    public void betaReportsDamagedAttachmentsAndReplaysOtherEligibleRecords() throws Exception
    {
        startFixtureSession();
        load(screenshotConfig(), "http://127.0.0.1:8765/config", "screenshot-smoke-1");
        approve();
        flush();
        take();
        byte[] png = RuneLiteScreenshot.encode(evidenceFrame(false, false, 64, 64));
        session.observe(42L, "SPAM", OAK, (mode, allowed, done) -> done.accept(png));
        observe("SPAM", OAK);
        session.suspend();
        Path store = directory.resolve("streamrs-delivery");
        try (var files = Files.list(store))
        {
            Path blob = files.filter(path -> path.toString().endsWith(".png")).findFirst().orElseThrow();
            Files.write(blob, new byte[] {1});
        }
        restartFixture(42L);
        assertTrue(session.view().status.contains("damaged"));
        flush();
        Post restored = take();
        assertEquals(1, messages(restored, "observation").size());
        assertTrue(restored.screenshots.isEmpty());
        assertEquals(1, session.view().dropped);
    }

    @Test
    public void betaRecoversCommittedStateAroundInterruptedWriteAndPurge() throws Exception
    {
        startFixtureSession();
        load(screenshotConfig(), "http://127.0.0.1:8765/config", "screenshot-smoke-1");
        approve();
        flush();
        take();
        byte[] png = RuneLiteScreenshot.encode(evidenceFrame(false, false, 64, 64));
        session.observe(42L, "SPAM", OAK, (mode, allowed, done) -> done.accept(png));
        session.pump();
        String key = LocalState.binding(42L, java.net.URI.create(session.view().configUrl), session.view().active);
        long revision = session.view().approval.sequence;
        Path store = directory.resolve("streamrs-delivery");
        Path orphan = Files.write(store.resolve(UUID.randomUUID() + ".png"), png);
        Path unfinished = Files.write(store.resolve("blob-123.tmp"), new byte[] {1});
        Path metadata = directory.resolve("streamrs-consent.properties");
        Path saved = Files.move(metadata, directory.resolve("committed-copy"));
        Files.createDirectory(metadata);
        session.setPermission(session.view(), "screenshots", false);
        assertNull(session.view().approval);
        assertTrue(session.view().status.contains("Could not save"));
        assertTrue(Files.isRegularFile(store.resolve(key + "." + revision + ".revoked")));
        session.suspend();
        Files.delete(metadata);
        Files.move(saved, metadata);
        restartFixture(42L);
        flush();
        assertNoPost();
        assertNull(session.view().approval);
        assertFalse(Files.exists(orphan));
        assertFalse(Files.exists(unfinished));
        try (var files = Files.list(store))
        {
            assertFalse(files.anyMatch(file -> file.toString().endsWith(".png")));
        }
        approve();
        flush();
        assertTrue(messages(take(), "observation").isEmpty());

        session.observe(42L, "SPAM", OAK, (mode, allowed, done) -> done.accept(png));
        session.pump();
        session.suspend();
        time.advance(Duration.ofDays(8));
        restartFixture(42L);
        flush();
        assertNoPost();
        assertNull(session.view().approval);
        assertTrue(new LocalState(directory).queues().isEmpty());
    }

    private void restartFixture(long account) throws Exception
    {
        session.suspend();
        session = new StreamSession(new LocalState(directory), http, time, time.nanoseconds::get,
            FixtureEndpoint::parse, true);
        session.start();
        session.setAccount(account, "Fixture player");
        await(() -> http.dispatcher().runningCallsCount() == 0);
    }

    private static List<JsonObject> messages(Post post, String kind)
    {
        return java.util.stream.StreamSupport.stream(post.envelope.getAsJsonArray("messages").spliterator(), false)
            .map(JsonElement::getAsJsonObject).filter(message -> kind.equals(message.get("kind").getAsString()))
            .collect(java.util.stream.Collectors.toList());
    }

    private static JsonObject evidence(JsonObject observation, String kind)
    {
        return java.util.stream.StreamSupport.stream(observation.getAsJsonArray("evidence").spliterator(), false)
            .map(JsonElement::getAsJsonObject).filter(item -> kind.equals(item.get("kind").getAsString()))
            .findFirst().orElse(null);
    }

    private static String optional(String body, String field, String json)
    {
        return body.substring(0, body.length() - 1) + ",\"" + field + "\":" + json + "}";
    }

    private static void inventory(RuneLiteObservations adapter, Item... items)
    {
        adapter.onItemContainerChanged(new ItemContainerChanged(InventoryID.INVENTORY.getId(), container(items)));
    }

    private void startFixtureSession() throws IOException
    {
        session.suspend();
        session = new StreamSession(new LocalState(directory), http, time, time.nanoseconds::get,
            FixtureEndpoint::parse, true);
        session.start();
        session.setAccount(42L, "First player");
    }

    private static String smokeConfig() throws IOException
    {
        return Files.readString(Path.of("fixtures", "smoke.json"));
    }

    private static String screenshotConfig() throws IOException
    {
        return Files.readString(Path.of("fixtures", "screenshot.json"));
    }

    private static <T> T mock(Class<T> type, InvocationHandler methods)
    {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, methods));
    }

    private static ItemContainer container(Item... items)
    {
        return mock(ItemContainer.class, (proxy, method, args) -> items);
    }

    private static NPC npc(int id, Player player)
    {
        return mock(NPC.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "getId": return id;
                case "getIndex": return 2;
                case "getWorldView": return null;
                case "getInteracting": return player;
                default: throw new AssertionError(method);
            }
        });
    }

    private static HitsplatApplied hit(NPC npc, int amount, boolean isMine)
    {
        HitsplatApplied event = new HitsplatApplied();
        event.setActor(npc);
        event.setHitsplat(mock(Hitsplat.class, (proxy, method, args) -> {
            switch (method.getName())
            {
                case "isMine": return isMine;
                case "getAmount": return amount;
                case "getHitsplatType": return 1;
                default: throw new AssertionError(method);
            }
        }));
        return event;
    }

    private static JsonObject inventoryAdded(int id)
    {
        JsonObject fields = new JsonObject();
        fields.addProperty("item_id", id);
        fields.addProperty("count_before", 0);
        fields.addProperty("count_after", 1);
        fields.addProperty("delta", 1);
        return fields;
    }

    private void load(String config, String url, String nonce) throws Exception
    {
        recorder.config = config;
        if (session.view().configUrl.equals(url))
        {
            session.refresh();
        }
        else
        {
            session.setEventUrl(url);
        }
        await(() -> session.view().active != null && session.view().active.nonce.equals(nonce));
    }

    private void approve()
    {
        StreamSession.View view = session.view();
        Map<String, Boolean> permissions = new java.util.LinkedHashMap<>();
        view.offered.categories.forEach(category -> permissions.put(category, true));
        session.approve(view, time.instant().plus(Duration.ofDays(7)), permissions);
        assertNotNull(session.view().approval);
    }

    private void observe(String type, String message)
    {
        session.observe(session.view().account, type, message);
    }

    private void flush()
    {
        time.advance(Duration.ofSeconds(6));
        session.pump();
    }

    private void assertNoPost() throws InterruptedException
    {
        assertNull(posts.poll(200, TimeUnit.MILLISECONDS));
    }

    private Post take() throws InterruptedException
    {
        Post post = posts.poll(2, TimeUnit.SECONDS);
        assertNotNull("Expected an approved submission", post);
        await(() -> http.dispatcher().runningCallsCount() == 0);
        return post;
    }

    private static void await(BooleanSupplier ready) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline)
        {
            Thread.sleep(10);
        }
        assertTrue("Timed out waiting for asynchronous transfer", ready.getAsBoolean());
    }

    private static String kind(JsonArray array, int index)
    {
        return array.get(index).getAsJsonObject().get("kind").getAsString();
    }

    private static JsonObject output(JsonArray array, int index, String rule)
    {
        return array.get(index).getAsJsonObject().getAsJsonObject("outputs").getAsJsonObject(rule);
    }

    private static String oakConfig(String nonce, String receiver)
    {
        String rule = "{\"id\":\"oak-tile\",\"event\":\"game_message\",\"where\":["
            + "{\"field\":\"text\",\"op\":\"eq\",\"value\":\"" + OAK + "\"}],"
            + "\"output\":[{\"field\":\"message_type\",\"path\":[\"message_type\"]}]}";
        return config(nonce, receiver, rule);
    }

    private static String barkConfig(String nonce, String receiver)
    {
        String rule = "{\"id\":\"bark-tile\",\"event\":\"game_message\",\"where\":["
            + "{\"field\":\"text\",\"op\":\"matches\",\"value\":\"You've been awarded ([0-9]+) Anima-infused bark\\\\.\","
            + "\"captures\":{\"quantity\":1}}],\"output\":[{\"field\":\"quantity\",\"path\":[\"bark\",\"quantity\"]}]}";
        return config(nonce, receiver, rule);
    }

    private static String config(String nonce, String receiver, String rule)
    {
        return "{\"schemaVersion\":1,\"catalogVersion\":1,\"eventId\":\"demo\",\"uploadUrl\":\"" + receiver
            + "\",\"configNonce\":\"" + nonce + "\",\"offeredCategories\":[\"game_messages\"],\"rules\":[" + rule + "]}";
    }

    private static final class TestClock extends Clock
    {
        private final AtomicLong nanoseconds = new AtomicLong();

        private void advance(Duration duration)
        {
            nanoseconds.addAndGet(duration.toNanos());
        }

        @Override
        public ZoneId getZone()
        {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone)
        {
            return this;
        }

        @Override
        public Instant instant()
        {
            return Instant.EPOCH.plusNanos(nanoseconds.get());
        }
    }

}
