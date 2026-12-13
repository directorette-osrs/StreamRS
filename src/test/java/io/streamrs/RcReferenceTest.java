package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.streamrs.ObservationType.EvidenceAction;
import io.streamrs.RecordingReceiver.Post;
import io.streamrs.StreamRsConfig.ScreenshotChatVisibility;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import okhttp3.OkHttpClient;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class RcReferenceTest
{
    private static final long ACCOUNT = 42;
    private static final String START = "2026-12-12T18:00:00Z";
    private static final String OAK = "You get some oak logs.";
    private static final String WILLOW = "You get some willow logs.";
    private static final String PUBLIC = "rc-public.json";
    private static final String BROAD = "rc-reference.json";
    private static final String REPLACEMENT = "rc-replacement-response.json";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void forestryExamplePreservesTypesAndReportsAWindow() throws Exception
    {
        try (Replay replay = new Replay(folder.newFolder().toPath(), false, fixture(PUBLIC)))
        {
            replay.chat("GAMEMESSAGE", "<col=aa2200>You  get some oak logs.</col>");
            replay.chat("SPAM", bark(42));
            replay.chat("SPAM", bark(7));
            replay.chat("PUBLICCHAT", OAK);
            replay.chat("GAMEMESSAGE", WILLOW);
            replay.drain();

            List<JsonObject> observations = replay.messages("observation");
            assertEquals(3, observations.size());
            assertEquals(json("{\"oak-message\":{\"source\":{\"message_type\":\"GAMEMESSAGE\"}}}"),
                observations.get(0).getAsJsonObject("outputs"));
            assertEquals(json("{\"bark-award\":{\"bark\":{\"quantity\":42},\"source\":{\"message_type\":\"SPAM\"}}}"),
                observations.get(1).getAsJsonObject("outputs"));
            assertTrue(replay.messages("aggregate_summary").isEmpty());

            replay.clock.seconds = 60;
            replay.session.pump();
            replay.drain();
            JsonObject sum = replay.summary("bark-per-minute");
            assertEquals("2026-12-12T18:01:00Z", sum.get("createdAt").getAsString());
            assertEquals(START, sum.get("windowStart").getAsString());
            assertEquals("2026-12-12T18:01:00Z", sum.get("windowEnd").getAsString());
            assertEquals("forestry-1", sum.get("configNonce").getAsString());
            assertEquals("game_message", sum.get("eventType").getAsString());
            assertEquals("sum", sum.get("callback").getAsString());
            assertTrue(sum.getAsJsonPrimitive("value").isNumber());
            assertEquals(49, sum.get("value").getAsInt());
            assertEquals(1, replay.summary("oak-per-minute").get("value").getAsInt());
        }
    }

    @Test
    public void documentedRejectionsUseTheConfigValidator() throws IOException
    {
        JsonObject reference = json(fixture(BROAD));
        JsonObject hit = rule(reference, "local-hit");
        JsonObject where = hit.getAsJsonArray("where").get(0).getAsJsonObject();
        where.addProperty("op", "matches");
        where.addProperty("value", "[0-9]+");
        assertRejected(reference, true);
        where.addProperty("op", "gte");
        where.addProperty("value", "7");
        assertRejected(reference, true);
        where.addProperty("value", 0);

        JsonObject groundLoot = rule(reference, "ground-loot");
        groundLoot.remove("output");
        groundLoot.add("callback", json("{\"type\":\"Distinct\",\"windowSeconds\":60,\"field\":\"items\"}"));
        assertRejected(reference, true);

        JsonObject forestry = json(fixture(PUBLIC));
        JsonObject callback = rule(forestry, "oak-message").getAsJsonObject("callback");
        JsonObject source = callback.getAsJsonObject("template").getAsJsonObject("source").getAsJsonObject("message_type");
        source.addProperty("$field", "text");
        assertRejected(forestry, false);
        source.addProperty("$field", "message_type");
        callback.addProperty("url", "https://event.example/elsewhere");
        assertRejected(forestry, false);

        JsonObject replacement = json(fixture(REPLACEMENT)).getAsJsonObject("replacementConfig");
        rule(replacement, "willow-message").add("callback", json("{\"type\":\"Count\",\"windowSeconds\":60}"));
        assertRejected(replacement, true);
    }

    @Test
    public void documentedReplacementSwitchesTheRuleAndAddsThenRemovesTheScreenshot() throws Exception
    {
        JsonObject response = json(fixture(REPLACEMENT));
        try (Replay replay = new Replay(folder.newFolder().toPath(), true, fixture(BROAD)))
        {
            replay.chat("GAMEMESSAGE", WILLOW);
            replay.drain();
            assertEquals(1, replay.messages("observation").size());
            assertEquals(0, replay.screenshots());

            replay.session.setScreenshotChatVisibility(ScreenshotChatVisibility.HIDE_ALL);
            replay.respondWith(response);
            replay.chat("GAMEMESSAGE", OAK);
            replay.drain();
            JsonObject receipt = replay.messages("config_receipt").get(0);
            assertEquals("active", receipt.get("outcome").getAsString());
            assertEquals("rc-reference-2", receipt.get("candidateConfigNonce").getAsString());
            assertEquals("rc-reference-2", receipt.get("activeConfigNonce").getAsString());

            replay.chat("GAMEMESSAGE", OAK);
            replay.chat("SPAM", WILLOW);
            replay.drain();
            List<JsonObject> observations = replay.messages("observation");
            assertEquals(3, observations.size());
            assertEquals(json("{\"willow-message\":{\"source\":{\"type\":\"SPAM\"}}}"), observations.get(2).get("outputs"));
            assertEquals("rc-reference-2", replay.posts.get(replay.posts.size() - 1).envelope.get("configNonce").getAsString());
            assertEquals(1, replay.screenshots());
            assertEquals(List.of(ScreenshotChatVisibility.HIDE_ALL), replay.screenshotModes);
            assertEquals(1, replay.messages("config_receipt").size());

            JsonObject withoutScreenshot = response.deepCopy();
            JsonObject config = withoutScreenshot.getAsJsonObject("replacementConfig");
            config.addProperty("configNonce", "rc-reference-3");
            config.getAsJsonArray("rules").get(0).getAsJsonObject().remove("evidence");
            replay.respondWith(withoutScreenshot);
            replay.chat("SPAM", WILLOW);
            replay.drain();
            assertEquals(2, replay.screenshots());
            replay.chat("SPAM", WILLOW);
            replay.drain();
            assertEquals(5, replay.messages("observation").size());
            assertEquals(2, replay.screenshots());
        }
    }

    @Test
    public void comparesRepresentativeAndBroadRecorderFeeds() throws Exception
    {
        try (Replay forestry = new Replay(folder.newFolder().toPath(), false, fixture(PUBLIC));
            Replay broad = new Replay(folder.newFolder().toPath(), true, fixture(BROAD)))
        {
            for (int round = 1; round <= 25; round++)
            {
                forestry.clock.seconds = broad.clock.seconds = round;
                replayRound(forestry, round);
                replayRound(broad, round);
            }
            forestry.drain();
            broad.drain();
            forestry.clock.seconds = broad.clock.seconds = 60;
            forestry.session.pump();
            broad.session.pump();
            forestry.drain();
            broad.drain();

            assertEquals(50, forestry.messages("observation").size());
            assertEquals(180, broad.messages("observation").size());
            assertEquals(70, broad.messages("gap_report").get(0).get("observationsDropped").getAsInt());
            assertEquals(0, forestry.screenshots());
            assertEquals(2, broad.screenshots());
            assertEquals(34, broad.messages("gap_report").get(0).get("attachmentsOmitted").getAsInt());
            assertEquals(25, broad.summary("max-local-hit").get("value").getAsInt());
            assertEquals(25, broad.summary("regions-per-minute").getAsJsonArray("value").size());
            assertEquals(2, forestry.messages("aggregate_summary").size());
            assertEquals(3, broad.messages("aggregate_summary").size());

            JsonObject firstHit = broad.messages("observation").stream()
                .filter(message -> message.get("eventType").getAsString().equals("npc_hit")).findFirst().orElseThrow();
            assertEquals(json("{\"npc\":{\"id\":2793,\"index\":12,\"view\":0},"
                + "\"hit\":{\"amount\":7,\"mine\":true,\"type\":1},\"world\":301,\"tick\":15}"),
                firstHit.getAsJsonObject("outputs").getAsJsonObject("local-hit"));
            forestry.printMeasurement("forestry");
            broad.printMeasurement("broad");
        }
    }

    private static void replayRound(Replay replay, int round) throws IOException
    {
        replay.chat("GAMEMESSAGE", OAK);
        replay.chat("SPAM", bark(round == 1 ? 42 : 7));
        JsonObject loot = json("{\"npc_id\":2793,\"items\":[{\"itemId\":1740,\"quantity\":1}]}");
        replay.observe(ObservationType.NPC_GROUND_LOOT, loot);
        replay.observe(ObservationType.SERVER_NPC_LOOT, loot);
        JsonObject npc = json("{\"npc_id\":2793,\"npc_index\":12,\"world_view_id\":0,\"world\":301,\"tick\":" + (14 + round) + "}");
        JsonObject hit = npc.deepCopy();
        hit.addProperty("amount", round == 1 ? 7 : round);
        hit.addProperty("hitsplat_type", 1);
        hit.addProperty("is_mine", true);
        replay.observe(ObservationType.NPC_HIT, hit);
        replay.observe(ObservationType.ACTOR_DEATH, npc);
        replay.observe(ObservationType.SKILL_XP, json("{\"skill\":\"WOODCUTTING\",\"xp_before\":0,\"xp_after\":38,\"xp_delta\":38}"));
        replay.observe(ObservationType.REGION_TRANSITION,
            json("{\"from_region_id\":12849,\"instanced\":false,\"to_region_id\":" + (12849 + round) + "}"));
        replay.observe(ObservationType.EQUIPMENT_CHANGED, json("{\"item_id\":1351,\"count_before\":0,\"count_after\":1,\"delta\":1}"));
        replay.observe(ObservationType.INVENTORY_CHANGED, json("{\"item_id\":1521,\"count_before\":0,\"count_after\":1,\"delta\":1}"));
    }

    private static void assertRejected(JsonObject config, boolean expanded)
    {
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(config.toString()),
            expanded ? FixtureEndpoint::parse : Wire::endpoint, expanded));
    }

    private static JsonObject rule(JsonObject config, String id)
    {
        return StreamSupport.stream(config.getAsJsonArray("rules").spliterator(), false)
            .map(value -> value.getAsJsonObject()).filter(rule -> rule.get("id").getAsString().equals(id))
            .findFirst().orElseThrow();
    }

    private static String fixture(String name) throws IOException
    {
        return Files.readString(Path.of("fixtures", name));
    }

    private static JsonObject json(String source) throws IOException
    {
        return Wire.object(Wire.bytes(source));
    }

    private static String bark(int quantity)
    {
        return "You've been awarded " + quantity + " Anima-infused bark.";
    }

    private static void await(BooleanSupplier predicate) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!predicate.getAsBoolean() && System.nanoTime() < deadline)
        {
            Thread.sleep(10);
        }
        assertTrue("Timed out waiting for fixture", predicate.getAsBoolean());
    }

    private static final class Replay implements AutoCloseable
    {
        private final ReplayClock clock = new ReplayClock();
        private final List<Post> posts = new CopyOnWriteArrayList<>();
        private final List<ScreenshotChatVisibility> screenshotModes = new ArrayList<>();
        private final RecordingReceiver recorder;
        private final OkHttpClient http;
        private final StreamSession session;
        private final byte[] png;

        Replay(Path directory, boolean expanded, String config) throws Exception
        {
            png = RuneLiteScreenshot.encode(new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB), null);
            recorder = new RecordingReceiver(directory.resolve("recorded"), posts::add, ignored -> {});
            recorder.config = config;
            http = StreamSession.httpClient(new OkHttpClient.Builder()).addInterceptor(recorder).build();
            session = new StreamSession(new LocalState(directory), http, clock, clock::nanoseconds,
                expanded ? FixtureEndpoint::parse : Wire::endpoint, expanded);
            session.start();
            session.setAccount(ACCOUNT, "Fixture player");
            session.setEventUrl(expanded ? "http://127.0.0.1:8765/config" : "https://event.example/config");
            await(() -> session.view().active != null);
            StreamSession.View view = session.view();
            Map<String, Boolean> permissions = view.offered.categories.stream()
                .collect(Collectors.toMap(category -> category, category -> true));
            session.approve(view, clock.instant().plus(Duration.ofDays(1)), permissions);
            assertNotNull(session.view().approval);
        }

        private void respondWith(JsonObject response)
        {
            recorder.responseBody = body -> body.substring(0, body.length() - 1) + "," + response.toString().substring(1);
        }

        private StreamSession.ScreenshotSource source()
        {
            return (visibility, allowed, complete) -> {
                assertTrue(allowed.getAsBoolean());
                screenshotModes.add(visibility);
                complete.accept(png);
            };
        }

        private void chat(String type, String message)
        {
            session.observe(ACCOUNT, type, message, source());
        }

        private void observe(ObservationType type, JsonObject fields)
        {
            session.observe(ACCOUNT, type, fields, source(), Replay::container);
        }

        private static JsonObject container(EvidenceAction action)
        {
            JsonObject snapshot = new JsonObject();
            snapshot.addProperty("kind", action.key);
            snapshot.addProperty("status", "available");
            JsonObject stack = ObservationType.stack(action == EvidenceAction.EQUIPMENT ? 1351 : 1521, 1);
            stack.addProperty("slot", action == EvidenceAction.EQUIPMENT ? 3 : 0);
            JsonArray items = new JsonArray();
            items.add(stack);
            snapshot.add("items", items);
            return snapshot;
        }

        private void drain() throws InterruptedException
        {
            await(() -> http.dispatcher().runningCallsCount() == 0);
            for (int attempt = 0; attempt < 10 && session.view().queueDepth != 0; attempt++)
            {
                clock.seconds += 6;
                session.pump();
                await(() -> http.dispatcher().runningCallsCount() == 0);
            }
            assertEquals("Expected the receiver to acknowledge its queue", 0, session.view().queueDepth);
        }

        private List<JsonObject> messages(String kind)
        {
            return posts.stream().flatMap(post -> StreamSupport.stream(post.envelope.getAsJsonArray("messages").spliterator(), false))
                .map(value -> value.getAsJsonObject()).filter(message -> message.get("kind").getAsString().equals(kind))
                .collect(Collectors.toList());
        }

        private JsonObject summary(String ruleId)
        {
            return messages("aggregate_summary").stream().filter(message -> message.get("ruleId").getAsString().equals(ruleId))
                .findFirst().orElseThrow();
        }

        private int screenshots()
        {
            return posts.stream().mapToInt(post -> post.screenshots.size()).sum();
        }

        private void printMeasurement(String name)
        {
            StreamSession.View view = session.view();
            assertEquals(view.submissionAttempts, posts.size());
            assertFalse(posts.isEmpty());
            System.out.printf("RC feed %s observations=%d requests=%d screenshots=%d bodyBytes=%d%n", name,
                messages("observation").size(), posts.size(), screenshots(), view.submittedBytes);
        }

        @Override
        public void close()
        {
            session.suspend();
            http.dispatcher().executorService().shutdownNow();
        }
    }

    private static final class ReplayClock extends Clock
    {
        private static final Instant EPOCH = Instant.parse(START);
        private volatile long seconds;

        long nanoseconds()
        {
            return TimeUnit.SECONDS.toNanos(seconds);
        }

        @Override
        public ZoneId getZone()
        {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone)
        {
            return zone.equals(ZoneOffset.UTC) ? this : Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant()
        {
            return EPOCH.plusSeconds(seconds);
        }
    }
}
