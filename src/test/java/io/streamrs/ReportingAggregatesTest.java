package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.streamrs.RecordingReceiver.Post;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import okhttp3.OkHttpClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class ReportingAggregatesTest
{
    private static final String CONFIG = "http://127.0.0.1:8765/config";
    private static final String UPLOAD = "http://127.0.0.1:8765/recorded-submissions";
    private static final long FIRST = 42L;
    private static final long SECOND = 84L;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final TestClock clock = new TestClock();
    private final BlockingQueue<Post> posts = new LinkedBlockingQueue<>();
    private Path state;
    private RecordingReceiver recorder;
    private OkHttpClient http;
    private StreamSession session;

    @Before
    public void start() throws Exception
    {
        state = folder.newFolder().toPath();
        recorder = new RecordingReceiver(state.resolve("screenshots"), posts::add, ignored -> {});
        http = StreamSession.httpClient(new OkHttpClient.Builder()).addInterceptor(recorder).build();
        open(FIRST);
    }

    @After
    public void stop()
    {
        session.suspend();
        http.dispatcher().executorService().shutdownNow();
    }

    @Test
    public void countsAggregatesAboveAdmissionAndEmitsOnlyCompletedWindows() throws Exception
    {
        load("initial", true, rule("count", "Count", null), rule("sum", "Sum", "xp_delta"),
            rule("max", "Max", "xp_delta"), rule("distinct", "Distinct", "xp_delta"));
        xp(FIRST, "WOODCUTTING", 1000);
        approve(600);
        drain();
        for (int index = 0; index < 180; index++)
        {
            session.observe(FIRST, "GAMEMESSAGE", "You get some oak logs.");
        }
        for (int index = 0; index < 205; index++)
        {
            xp(FIRST, "WOODCUTTING", index % 70 + 1);
        }
        xp(FIRST, "WOODCUTTING", null);
        xp(FIRST, "FISHING", 1000);
        drain();
        assertEquals(180, messages("observation").size());
        assertEquals(180, session.view().admitted);
        assertEquals(0, session.view().dropped);
        assertTrue(messages("aggregate_summary").isEmpty());

        clock.setSeconds(60);
        xp(FIRST, "WOODCUTTING", 200);
        xp(FIRST, "WOODCUTTING", 200);
        drain();
        Map<String, JsonObject> first = window("1970-01-01T00:00:00Z", "1970-01-01T00:01:00Z");
        assertEquals(4, first.size());
        assertEquals(206, first.get("count").get("value").getAsInt());
        assertEquals(7115, first.get("sum").get("value").getAsInt());
        assertEquals(70, first.get("max").get("value").getAsInt());
        JsonObject distinct = first.get("distinct");
        assertTrue(distinct.get("truncated").getAsBoolean());
        assertEquals(64, distinct.getAsJsonArray("value").size());
        for (int index = 0; index < 64; index++)
        {
            assertEquals(index + 1, distinct.getAsJsonArray("value").get(index).getAsInt());
        }
        for (JsonObject summary : first.values())
        {
            assertEquals("initial", summary.get("configNonce").getAsString());
            assertEquals("skill_xp", summary.get("eventType").getAsString());
            assertEquals("1970-01-01T00:01:00Z", summary.get("createdAt").getAsString());
            assertFalse(summary.has("evidence"));
        }

        clock.setSeconds(120);
        drain();
        Map<String, JsonObject> second = window("1970-01-01T00:01:00Z", "1970-01-01T00:02:00Z");
        assertEquals(4, second.size());
        assertEquals(2, second.get("count").get("value").getAsInt());
        assertEquals(400, second.get("sum").get("value").getAsInt());
        assertEquals(200, second.get("max").get("value").getAsInt());
        assertFalse(second.get("distinct").get("truncated").getAsBoolean());
        JsonArray expected = new JsonArray();
        expected.add(200);
        assertEquals(expected, second.get("distinct").getAsJsonArray("value"));
        assertEquals(180, messages("observation").size());
    }

    @Test
    public void replacementFinishesEndedWindowsAndDiscardsOpenWindows() throws Exception
    {
        String sum = rule("stats", "Sum", "xp_delta");
        load("first", false, sum);
        approve(600);
        drain();
        xp(FIRST, "WOODCUTTING", 101);
        clock.setSeconds(60);
        load("replacement", false, sum);
        drain();
        assertSingleWindow(101, "first", "1970-01-01T00:00:00Z", "1970-01-01T00:01:00Z");
        xp(FIRST, "WOODCUTTING", 1000);
        load("third", false, sum);
        xp(FIRST, "WOODCUTTING", 102);
        clock.setSeconds(120);
        drain();
        assertSingleWindow(102, "third", "1970-01-01T00:01:00Z", "1970-01-01T00:02:00Z");
    }

    @Test
    public void accountSwitchAndCategoryBlockDiscardAffectedOpenWindows() throws Exception
    {
        load("isolate", false, rule("stats", "Sum", "xp_delta"));
        approve(600);
        drain();
        xp(FIRST, "WOODCUTTING", 101);
        session.setAccount(SECOND, "Second player");
        approve(600);
        xp(SECOND, "WOODCUTTING", 102);
        session.setAccount(FIRST, "First player");
        xp(FIRST, "WOODCUTTING", 103);
        clock.setSeconds(60);
        drain();
        assertSingleWindow(103, "isolate", "1970-01-01T00:00:00Z", "1970-01-01T00:01:00Z");

        session.setAccount(SECOND, "Second player");
        drain();
        assertEquals(1, messages("aggregate_summary").size());
        xp(SECOND, "WOODCUTTING", 104);
        session.setPermission(session.view(), "xp", false);
        xp(SECOND, "WOODCUTTING", 1000);
        session.setPermission(session.view(), "xp", true);
        xp(SECOND, "WOODCUTTING", 105);
        clock.setSeconds(120);
        drain();
        assertSingleWindow(105, "isolate", "1970-01-01T00:01:00Z", "1970-01-01T00:02:00Z");
        assertTrue(messages("observation").isEmpty());
    }

    @Test
    public void restartReplaysTheSameSummaryOnlyForItsOriginAccount() throws Exception
    {
        load("retry", false, rule("stats", "Sum", "xp_delta"));
        approve(600);
        drain();
        posts.clear();

        Post original = sendAndLoseSummary();
        xp(FIRST, "WOODCUTTING", 1000);
        session.suspend();
        open(SECOND);
        approve(600);
        drain();
        assertTrue(messages("aggregate_summary").isEmpty());
        posts.clear();

        session.setAccount(FIRST, "First player");
        Post replay = takeAfterPump();
        assertEquals(original.digest, replay.digest);
        assertEquals(original.envelope, replay.envelope);
        JsonArray receipts = replay.acknowledgment.getAsJsonArray("receipts");
        receipts.forEach(receipt -> assertEquals("duplicate", receipt.getAsJsonObject().get("result").getAsString()));
        assertEquals(68, replay.envelope.getAsJsonArray("messages").get(0).getAsJsonObject().get("value").getAsInt());
        clock.setSeconds(120);
        drain();
        assertTrue(messages("aggregate_summary").isEmpty());
    }

    @Test
    public void categoryBlockPurgesAnUnacknowledgedSummaryAcrossRestart() throws Exception
    {
        load("block", false, rule("stats", "Count", null));
        approve(600);
        drain();
        posts.clear();

        sendAndLoseSummary();
        session.setPermission(session.view(), "xp", false);
        session.suspend();
        open(FIRST);
        assertFalse(session.view().approval.allows("xp"));
        session.setPermission(session.view(), "xp", true);
        drain();
        assertTrue(messages("aggregate_summary").isEmpty());
        assertEquals(2, messages("permission_change").size());
    }

    @Test
    public void expiryPurgesAClosedUnsentSummary() throws Exception
    {
        load("expiry", false, rule("stats", "Count", null));
        approve(65);
        drain();
        xp(FIRST, "WOODCUTTING", 68);
        clock.setSeconds(60);
        session.pump();
        assertTrue(session.view().queueDepth > 0);
        clock.setSeconds(65);
        session.pump();
        assertNull(session.view().approval);
        approve(600);
        drain();
        assertTrue(messages("aggregate_summary").isEmpty());
    }

    @Test
    public void renewalAfterExpiryDiscardsAnOpenWindowBeforeTheNextPump() throws Exception
    {
        load("renew", false, rule("stats", "Sum", "xp_delta"));
        approve(30);
        drain();
        xp(FIRST, "WOODCUTTING", 1000);
        clock.setSeconds(30);
        approve(600);
        xp(FIRST, "WOODCUTTING", 106);
        clock.setSeconds(60);
        drain();
        assertSingleWindow(106, "renew", "1970-01-01T00:00:00Z", "1970-01-01T00:01:00Z");
    }

    private void open(long account) throws Exception
    {
        session = new StreamSession(new LocalState(state), http, clock, clock.nanoseconds::get, FixtureEndpoint::parse, true);
        session.start();
        session.setAccount(account, "Player " + account);
    }

    private void load(String nonce, boolean withWebhook, String... rules) throws Exception
    {
        String webhook = "{\"id\":\"logs\",\"event\":\"game_message\",\"where\":[{\"field\":\"text\",\"op\":\"eq\","
            + "\"value\":\"You get some oak logs.\"}],\"output\":[]}";
        String categories = withWebhook ? "\"xp\",\"game_messages\"" : "\"xp\"";
        recorder.config = "{\"schemaVersion\":1,\"catalogVersion\":1,\"eventId\":\"demo\",\"uploadUrl\":\"" + UPLOAD
            + "\",\"configNonce\":\"" + nonce + "\",\"offeredCategories\":[" + categories + "],\"rules\":["
            + String.join(",", rules) + (withWebhook ? "," + webhook : "") + "]}";
        if (session.view().configUrl.isEmpty())
        {
            session.setEventUrl(CONFIG);
        }
        else
        {
            session.refresh();
        }
        await(() -> session.view().active != null && session.view().active.nonce.equals(nonce));
    }

    private static String rule(String id, String callback, String field)
    {
        return "{\"id\":\"" + id + "\",\"event\":\"skill_xp\",\"where\":[{\"field\":\"skill\",\"op\":\"eq\","
            + "\"value\":\"WOODCUTTING\"}],\"callback\":{\"type\":\"" + callback + "\",\"windowSeconds\":60"
            + (field == null ? "" : ",\"field\":\"" + field + "\"") + "}}";
    }

    private void approve(long expiresAtSecond)
    {
        StreamSession.View view = session.view();
        Map<String, Boolean> permissions = view.offered.categories.stream().collect(Collectors.toMap(c -> c, c -> true));
        session.approve(view, Instant.ofEpochSecond(expiresAtSecond), permissions);
        assertNotNull(session.view().approval);
    }

    private void xp(long account, String skill, Integer delta)
    {
        JsonObject fields = new JsonObject();
        fields.addProperty("skill", skill);
        if (delta != null)
        {
            fields.addProperty("xp_delta", delta);
        }
        session.observe(account, ObservationType.SKILL_XP, fields);
    }

    private Post sendAndLoseSummary() throws Exception
    {
        xp(FIRST, "WOODCUTTING", 68);
        clock.setSeconds(60);
        session.pump();
        clock.advanceSeconds(6);
        recorder.loseNextAcknowledgment = true;
        Post original = takeAfterPump();
        assertEquals("aggregate_summary", original.envelope.getAsJsonArray("messages").get(0).getAsJsonObject()
            .get("kind").getAsString());
        return original;
    }

    private Post takeAfterPump() throws InterruptedException
    {
        session.pump();
        Post post = posts.poll(3, TimeUnit.SECONDS);
        assertNotNull("Expected a summary submission", post);
        await(() -> http.dispatcher().runningCallsCount() == 0);
        return post;
    }

    private void drain() throws InterruptedException
    {
        session.pump();
        clock.advanceSeconds(6);
        await(() ->
        {
            StreamSession.View view = session.view();
            if (http.dispatcher().runningCallsCount() == 0 && view.queueDepth > 0 && view.oldestSeconds < 5)
            {
                clock.advanceSeconds(6);
            }
            session.pump();
            return session.view().queueDepth == 0 && http.dispatcher().runningCallsCount() == 0;
        });
    }

    private List<JsonObject> messages(String kind)
    {
        return posts.stream().map(p -> p.envelope.getAsJsonArray("messages")).flatMap(array -> {
            List<JsonObject> messages = new java.util.ArrayList<>();
            for (JsonElement item : array)
            {
                JsonObject message = item.getAsJsonObject();
                if (kind.equals(message.get("kind").getAsString()))
                {
                    messages.add(message);
                }
            }
            return messages.stream();
        }).collect(Collectors.toList());
    }

    private Map<String, JsonObject> window(String start, String end)
    {
        return messages("aggregate_summary").stream().filter(message -> start.equals(message.get("windowStart").getAsString())
            && end.equals(message.get("windowEnd").getAsString()))
            .collect(Collectors.toMap(message -> message.get("ruleId").getAsString(), message -> message));
    }

    private void assertSingleWindow(int value, String nonce, String start, String end)
    {
        Map<String, JsonObject> summaries = window(start, end);
        assertEquals(1, summaries.size());
        JsonObject summary = summaries.get("stats");
        assertEquals(value, summary.get("value").getAsInt());
        assertEquals(nonce, summary.get("configNonce").getAsString());
    }

    private static void await(BooleanSupplier complete) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!complete.getAsBoolean() && System.nanoTime() - deadline < 0)
        {
            Thread.sleep(10);
        }
        assertTrue("Timed out waiting for delivery", complete.getAsBoolean());
    }

    private static final class TestClock extends Clock
    {
        private final AtomicLong nanoseconds = new AtomicLong();

        private void setSeconds(long seconds)
        {
            nanoseconds.set(TimeUnit.SECONDS.toNanos(seconds));
        }

        private void advanceSeconds(long seconds)
        {
            nanoseconds.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
        }

        @Override
        public Instant instant()
        {
            return Instant.EPOCH.plusNanos(nanoseconds.get());
        }

        @Override
        public ZoneId getZone()
        {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone)
        {
            return Clock.fixed(instant(), zone);
        }
    }
}
