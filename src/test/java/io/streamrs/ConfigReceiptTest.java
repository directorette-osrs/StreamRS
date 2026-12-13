package io.streamrs;

import com.google.gson.JsonObject;
import io.streamrs.RecordingReceiver.Post;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import okhttp3.OkHttpClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class ConfigReceiptTest
{
    private static final String CONFIG = "https://127.0.0.1:8765/config";
    private static final String UPLOAD = "https://127.0.0.1:8765/ingest";
    private static final String OTHER_UPLOAD = "https://other.example/ingest";
    private static final Instant NOW = Instant.parse("2026-12-12T20:00:00Z");

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final AtomicLong elapsed = new AtomicLong();
    private final BlockingQueue<Post> posts = new LinkedBlockingQueue<>();
    private Path directory;
    private RecordingReceiver receiver;
    private OkHttpClient http;
    private StreamSession session;

    @Before
    public void open() throws IOException, InterruptedException
    {
        directory = folder.newFolder().toPath();
        receiver = new RecordingReceiver(directory.resolve("screenshots"), posts::add, ignored -> {});
        receiver.config = config("one", UPLOAD, false);
        http = StreamSession.httpClient(new OkHttpClient.Builder()).addInterceptor(receiver).build();
        start(42L);
        session.setEventUrl(CONFIG);
        await(() -> session.view().active != null);
    }

    @After
    public void close()
    {
        session.suspend();
        http.dispatcher().executorService().shutdownNow();
    }

    @Test
    public void reportsActivationRejectionPendingAndLocalApprovalWithoutGameplay() throws Exception
    {
        respondWith(config("two", UPLOAD, false));
        approve(true);
        assertEquals("permission_snapshot", takeNext().envelope.getAsJsonArray("messages")
            .get(0).getAsJsonObject().get("kind").getAsString());
        assertReceipt(takeNext(), "two", "two", "active", null);
        assertQuiet();

        // A repeated key invalidates the candidate while preserving its unambiguous nonce and the POST acknowledgment.
        respondWith("{\"schemaVersion\":1,\"schemaVersion\":1,\"configNonce\":\"broken\"}");
        heartbeat();
        assertReceipt(takeNext(), "broken", "two", "rejected", "invalid_config");
        assertQuiet();

        respondWith(config("two", UPLOAD, true));
        heartbeat();
        assertReceipt(takeNext(), "two", "two", "rejected", "nonce_conflict");
        assertQuiet();

        respondWith("{\"configNonce\":\"ambiguous-one\",\"configNonce\":\"ambiguous-two\"}");
        heartbeat();
        assertReceipt(takeNext(), null, "two", "rejected", "invalid_config");
        assertQuiet();

        respondWith(config("three", UPLOAD, true));
        heartbeat();
        assertReceipt(takeNext(), "three", "two", "pending_approval", "sharing_scope");
        assertTrue(session.view().pending);
        assertQuiet();

        approve(false);
        assertReceipt(takeNext(), "three", "three", "active", null);
        assertFalse(session.view().pending);
        assertQuiet();
    }

    @Test
    public void replaysSameReceiptAfterRestartAndStopsAnEchoFromRecreatingIt() throws Exception
    {
        String replacement = config("two", UPLOAD, false);
        respondWith(replacement);
        approve(true);
        takeNext();

        receiver.loseNextAcknowledgment = true;
        Post first = takeNext();
        assertReceipt(first, "two", "two", "active", null);
        receiver.config = replacement;
        session.suspend();
        start(99L);
        await(() -> http.dispatcher().runningCallsCount() == 0);
        assertQuiet();

        session.setAccount(42L, "Player");
        Post replay = takeNext();
        assertEquals(first.digest, replay.digest);
        assertEquals(first.envelope, replay.envelope);
        assertEquals("duplicate", replay.acknowledgment.getAsJsonArray("receipts").get(0).getAsJsonObject()
            .get("result").getAsString());
        assertQuiet();
    }

    @Test
    public void persistsAnActivationEvenWhenEveryOriginalMessageRequestsRetry() throws Exception
    {
        String replacement = config("two", UPLOAD, false);
        receiver.responseBody = body -> withReplacement(body.replace("\"accepted\"", "\"retry\""), replacement);
        approve(true);
        takeNext();

        LocalState saved = new LocalState(directory);
        assertEquals("two", EventConfig.parse(saved.cachedConfig()).nonce);
        assertEquals(1, saved.queues().size());
        JsonObject partition = Wire.object(Base64.getDecoder().decode(saved.queues().values().iterator().next()));
        assertEquals(2, partition.getAsJsonArray("records").size());
        assertEquals("config_receipt", partition.getAsJsonArray("records").get(1).getAsJsonObject()
            .getAsJsonObject("message").get("kind").getAsString());

        receiver.responseBody = body -> body;
        assertReceipt(takeNext(), "two", "two", "active", null);
    }

    @Test
    public void reportsPendingToTheOldReceiverAndActivatesOnlyAtTheNewApprovedReceiver() throws Exception
    {
        respondWith(config("moved", OTHER_UPLOAD, false));
        approve(true);
        assertEquals(UPLOAD, takeNext().url);
        Post pending = takeNext();
        assertEquals(UPLOAD, pending.url);
        assertReceipt(pending, "moved", "one", "pending_approval", "receiver_change");
        assertQuiet();

        approve(true);
        Post activated = takeNext();
        assertEquals(OTHER_UPLOAD, activated.url);
        assertReceipt(activated, "moved", "moved", "active", null);
        assertQuiet();
    }

    @Test
    public void anotherAccountsApprovalDoesNotReuseTheOriginalResponseContext() throws Exception
    {
        String replacement = config("expanded", UPLOAD, true);
        respondWith(replacement);
        approve(true);
        takeNext();
        assertReceipt(takeNext(), "expanded", "one", "pending_approval", "sharing_scope");

        receiver.responseBody = body -> body;
        session.setAccount(99L, "Another player");
        approve(true);
        Post approval = takeNext();
        assertEquals(1, approval.envelope.getAsJsonArray("messages").size());
        assertEquals("permission_snapshot", approval.envelope.getAsJsonArray("messages").get(0).getAsJsonObject()
            .get("kind").getAsString());
        assertEquals("expanded", session.view().active.nonce);
        assertQuiet();
    }

    private static String config(String nonce, String upload, boolean addCombat)
    {
        return "{\"schemaVersion\":1,\"catalogVersion\":1,\"eventId\":\"event\","
            + "\"configNonce\":\"" + nonce + "\",\"uploadUrl\":\"" + upload + "\","
            + "\"offeredCategories\":[\"game_messages\"" + (addCombat ? ",\"combat\"" : "") + "],\"rules\":[]}";
    }

    private void start(long account) throws IOException
    {
        session = new StreamSession(new LocalState(directory), http, Clock.fixed(NOW, ZoneOffset.UTC), elapsed::get,
            Wire::endpoint, true);
        session.start();
        session.setAccount(account, "Player");
    }

    private void approve(boolean allowed)
    {
        StreamSession.View view = session.view();
        session.approve(view, NOW.plus(1, ChronoUnit.DAYS),
            view.offered.categories.stream().collect(Collectors.toMap(category -> category, category -> allowed)));
    }

    private void respondWith(String replacement)
    {
        receiver.responseBody = body -> withReplacement(body, replacement);
    }

    private static String withReplacement(String body, String replacement)
    {
        return body.substring(0, body.length() - 1) + ",\"replacementConfig\":" + replacement + "}";
    }

    private void heartbeat() throws Exception
    {
        elapsed.addAndGet(TimeUnit.SECONDS.toNanos(61));
        session.pump();
        assertEquals("heartbeat", takeNext().envelope.getAsJsonArray("messages").get(0).getAsJsonObject()
            .get("kind").getAsString());
    }

    private Post takeNext() throws InterruptedException
    {
        elapsed.addAndGet(TimeUnit.SECONDS.toNanos(6));
        session.pump();
        Post post = posts.poll(3, TimeUnit.SECONDS);
        assertNotNull("Expected a queued submission", post);
        await(() -> http.dispatcher().runningCallsCount() == 0);
        return post;
    }

    private void assertQuiet() throws InterruptedException
    {
        elapsed.addAndGet(TimeUnit.SECONDS.toNanos(6));
        session.pump();
        assertNull(posts.poll(200, TimeUnit.MILLISECONDS));
    }

    private static void assertReceipt(Post post, String candidate, String current, String outcome, String reason)
    {
        List<JsonObject> receipts = StreamSupport.stream(post.envelope.getAsJsonArray("messages").spliterator(), false)
            .map(value -> value.getAsJsonObject())
            .filter(message -> "config_receipt".equals(message.get("kind").getAsString())).collect(Collectors.toList());
        assertEquals(1, receipts.size());
        JsonObject receipt = receipts.get(0);
        assertEquals(current, receipt.get("activeConfigNonce").getAsString());
        assertEquals(outcome, receipt.get("outcome").getAsString());
        if (candidate == null)
        {
            assertFalse(receipt.has("candidateConfigNonce"));
        }
        else
        {
            assertEquals(candidate, receipt.get("candidateConfigNonce").getAsString());
        }
        if (reason == null)
        {
            assertFalse(receipt.has("reason"));
        }
        else
        {
            assertEquals(reason, receipt.get("reason").getAsString());
        }
        assertTrue(receipt.get("createdAt").getAsString().endsWith("Z"));
    }

    private static void await(BooleanSupplier complete) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!complete.getAsBoolean() && System.nanoTime() < deadline)
        {
            Thread.sleep(10);
        }
        assertTrue(complete.getAsBoolean());
    }
}
