package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import io.streamrs.DeliveryProtocol.Record;
import io.streamrs.RecordingReceiver.Post;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.zip.CRC32;
import okhttp3.OkHttpClient;
import okio.Buffer;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class DeliveryLimitsTest
{
    private static final String CONFIG = "http://127.0.0.1:8765/config";
    private static final String UPLOAD = "http://127.0.0.1:8765/recorded-submissions";
    private static final long ACCOUNT = 42L;
    private static final int HOURLY_BYTES = 16 * 1024 * 1024;
    // Retry backoff starts at one second with up to 249 ms of random jitter.
    private static final long FIRST_BACKOFF_MILLIS = 1_250;

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final TestClock time = new TestClock();
    private final BlockingQueue<Post> posts = new LinkedBlockingQueue<>();
    private final BlockingQueue<Long> sizes = new LinkedBlockingQueue<>();
    private Path stateDirectory;
    private RecordingReceiver receiver;
    private OkHttpClient http;
    private StreamSession session;
    private long sentBytes;

    @Before
    public void open() throws IOException
    {
        stateDirectory = folder.newFolder().toPath();
        receiver = new RecordingReceiver(stateDirectory.resolve("screenshots"), posts::add, ignored -> {});
        http = StreamSession.httpClient(new OkHttpClient.Builder()).addInterceptor(chain ->
        {
            if (chain.request().method().equals("POST"))
            {
                Buffer serialized = new Buffer();
                chain.request().body().writeTo(serialized);
                sizes.add(serialized.size());
            }
            return chain.proceed(chain.request());
        }).addInterceptor(receiver).build();
        openSession();
    }

    @After
    public void close()
    {
        session.suspend();
        http.dispatcher().executorService().shutdownNow();
    }

    @Test
    public void sixtyFirstAttemptWaitsForARollingMinuteAcrossRetryAndConfigChange() throws Exception
    {
        loadConfig("first", false);
        approve();
        seedBacklog();
        long start = time.nanos;

        receiver.loseNextAcknowledgment = true;
        Post lost = send();
        assertEquals(64, lost.envelope.getAsJsonArray("messages").size());
        time.advanceMillis(FIRST_BACKOFF_MILLIS);
        assertEquals(lost.digest, send().digest);
        // Drain the first 14 full batches without moving the clock. Slowly acknowledge the rest of the
        // pre-aged queue so each retry has remaining records and each response resets backoff.
        for (int batch = 1; batch < 14; batch++)
        {
            assertEquals(64, send().envelope.getAsJsonArray("messages").size());
        }
        receiver.responseBody = body -> acknowledgeOnlyFirst(body, null);
        for (int attempts = 15; attempts < 60; attempts++)
        {
            if (attempts == 59)
            {
                receiver.responseBody = body -> acknowledgeOnlyFirst(body, config("replacement", false));
            }
            send();
            time.advanceMillis(FIRST_BACKOFF_MILLIS);
        }
        assertTrue(time.nanos < start + TimeUnit.MINUTES.toNanos(1));
        assertEquals("replacement", session.view().active.nonce);
        assertBlocked(60);

        time.nanos = start + TimeUnit.MINUTES.toNanos(1) - 1;
        assertBlocked(60);
        time.nanos++;
        assertEquals("replacement", send().envelope.get("configNonce").getAsString());
        assertEquals(61, session.view().submissionAttempts);
    }

    @Test
    public void actualMultipartBytesIncludingRetryConsumeTheRollingHourAcrossAConfigChange() throws Exception
    {
        loadConfig("first", true);
        approve();
        time.advanceSeconds(6);
        send();
        long permissionBytes = sentBytes;
        byte[] frame = paddedPng(4 * 1024 * 1024 - 16 * 1024);

        capture(frame);
        time.advanceSeconds(6);
        long firstImageAt = time.nanos;
        receiver.loseNextAcknowledgment = true;
        Post lost = send();
        long firstImageBytes = sentBytes - permissionBytes;
        assertTrue(firstImageBytes > frame.length);
        assertEquals(1, lost.screenshots.size());
        time.advanceMillis(FIRST_BACKOFF_MILLIS);
        assertEquals(lost.digest, send().digest);
        assertEquals(permissionBytes + 2 * firstImageBytes, sentBytes);

        for (int seconds : List.of(75, 140))
        {
            time.setSeconds(seconds);
            capture(frame);
            time.advanceSeconds(6);
            assertEquals(1, send().screenshots.size());
        }
        assertTrue(sentBytes < HOURLY_BYTES);
        assertTrue(sentBytes + frame.length > HOURLY_BYTES);
        time.setSeconds(205);
        capture(frame);
        time.advanceSeconds(6);
        assertBlocked(5);

        loadConfig("replacement", true);
        time.nanos = firstImageAt + TimeUnit.HOURS.toNanos(1) - 1;
        assertBlocked(5);
        time.nanos++;
        Post deferred = send();
        assertEquals("replacement", deferred.envelope.get("configNonce").getAsString());
        assertEquals(1, deferred.screenshots.size());
        assertEquals(6, session.view().submissionAttempts);
        assertTrue(sentBytes > HOURLY_BYTES);
        assertTrue(sentBytes - permissionBytes - firstImageBytes <= HOURLY_BYTES);
    }

    @Test
    public void retryAfterZeroRequiresANewBudgetedPost() throws Exception
    {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        byte[] configuration = Wire.bytes(config("retry", false).replace(UPLOAD, origin + "/upload"));
        BlockingQueue<byte[]> requests = new LinkedBlockingQueue<>();
        server.createContext("/config", exchange ->
        {
            try
            {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, configuration.length);
                exchange.getResponseBody().write(configuration);
            }
            finally
            {
                exchange.close();
            }
        });
        server.createContext("/upload", exchange ->
        {
            try
            {
                requests.add(exchange.getRequestBody().readAllBytes());
                exchange.getResponseHeaders().set("Retry-After", "0");
                exchange.sendResponseHeaders(503, -1);
            }
            finally
            {
                exchange.close();
            }
        });
        server.start();
        try
        {
            session.suspend();
            http.dispatcher().executorService().shutdownNow();
            http = StreamSession.httpClient(new OkHttpClient.Builder()).build();
            openSession();
            session.setEventUrl(origin + "/config");
            await(() -> session.view().active != null);
            approve();
            time.advanceSeconds(6);
            session.pump();
            byte[] first = requests.poll(5, TimeUnit.SECONDS);
            assertNotNull(first);
            await(() -> http.dispatcher().runningCallsCount() == 0);
            assertEquals(1, session.view().submissionAttempts);
            assertEquals(first.length, session.view().submittedBytes);
            assertNull("A transport-level retry would bypass the shared uploader", requests.poll());

            time.advanceMillis(FIRST_BACKOFF_MILLIS);
            session.pump();
            byte[] retry = requests.poll(5, TimeUnit.SECONDS);
            assertArrayEquals(first, retry);
            await(() -> http.dispatcher().runningCallsCount() == 0);
            assertEquals(2, session.view().submissionAttempts);
            assertEquals(2L * first.length, session.view().submittedBytes);
            assertNull(requests.poll());
        }
        finally
        {
            server.stop(0);
        }
    }

    private void openSession() throws IOException
    {
        session = new StreamSession(new LocalState(stateDirectory), http, time, () -> time.nanos,
            FixtureEndpoint::parse, true);
        session.start();
        session.setAccount(ACCOUNT, "Player");
    }

    private void loadConfig(String nonce, boolean screenshots) throws InterruptedException
    {
        receiver.config = config(nonce, screenshots);
        if (session.view().configUrl.isEmpty())
        {
            session.setEventUrl(CONFIG);
        }
        else
        {
            session.refresh();
        }
        await(() -> session.view().active != null && nonce.equals(session.view().active.nonce));
        await(() -> http.dispatcher().runningCallsCount() == 0);
    }

    private static String config(String nonce, boolean screenshots)
    {
        String category = screenshots ? "screenshots" : "xp";
        String evidence = screenshots ? ",\"evidence\":[\"screenshot\"]" : "";
        return "{\"schemaVersion\":1,\"catalogVersion\":1,\"eventId\":\"event\",\"configNonce\":\"" + nonce
            + "\",\"uploadUrl\":\"" + UPLOAD + "\",\"offeredCategories\":[\"game_messages\",\"" + category + "\"],"
            + "\"rules\":[{\"id\":\"oak\",\"event\":\"game_message\",\"where\":[{\"field\":\"text\",\"op\":\"eq\","
            + "\"value\":\"You get some oak logs.\"}],\"output\":[]" + evidence + "}]}";
    }

    private void approve()
    {
        StreamSession.View view = session.view();
        Map<String, Boolean> categories = view.offered.categories.stream().collect(Collectors.toMap(c -> c, c -> true));
        session.approve(view, time.instant().plusSeconds(TimeUnit.DAYS.toSeconds(1)), categories);
        assertNotNull(session.view().approval);
    }

    private void seedBacklog() throws Exception
    {
        String key = LocalState.binding(ACCOUNT, FixtureEndpoint.parse(CONFIG), session.view().active);
        // Fill ordinary capacity at the allowed event rate, while uploads are unavailable.
        for (int index = 0; index < 895; index++)
        {
            time.setSeconds(30 + index / 180 * 60);
            session.observe(ACCOUNT, "SPAM", "You get some oak logs.");
        }
        time.setSeconds(300);
        session.suspend();
        LocalState state = new LocalState(stateDirectory);
        LocalState.Approval prior = state.approval(key);
        JsonObject queue = Wire.object(Base64.getDecoder().decode(state.queues().get(key)));
        JsonArray records = queue.getAsJsonArray("records");
        assertEquals(896, records.size());
        DeliveryJournal journal = new DeliveryJournal(stateDirectory);
        // Seed the reserved notices together rather than rewriting the growing journal 128 times.
        for (int index = 1; index <= 128; index++)
        {
            JsonObject permission = Wire.message("permission_change", time.instant());
            permission.addProperty("permissionSeq", prior.sequence + index);
            permission.addProperty("category", "xp");
            permission.addProperty("allowed", index % 2 == 0);
            records.add(journal.encode(new Record(permission, 0), Set.of()));
        }
        LocalState.Approval updated = new LocalState.Approval(prior.participant, prior.expires, prior.permissions,
            prior.sequence + 128, prior.selection, prior.containerScope);
        queue.addProperty("permissionSeq", Long.toString(updated.sequence));
        String snapshot = Base64.getEncoder().encodeToString(Wire.bytes(queue.toString()));
        state.commitDelivery(Map.of(key, snapshot), key, updated, false, null);
        time.setSeconds(360);
        openSession();
        assertEquals(1024, session.view().queueDepth);
        await(() -> http.dispatcher().runningCallsCount() == 0);
    }

    private Post send() throws InterruptedException
    {
        session.pump();
        Post post = posts.poll(5, TimeUnit.SECONDS);
        assertNotNull("Expected a submission from the shared uploader", post);
        await(() -> http.dispatcher().runningCallsCount() == 0);
        Long size = sizes.poll();
        assertNotNull(size);
        sentBytes += size;
        assertEquals(sentBytes, session.view().submittedBytes);
        return post;
    }

    private void assertBlocked(long attempts)
    {
        assertTrue(session.view().queueDepth > 0);
        session.pump();
        assertEquals(attempts, session.view().submissionAttempts);
        assertEquals(sentBytes, session.view().submittedBytes);
        assertNull(sizes.poll());
        assertNull(posts.poll());
    }

    private void capture(byte[] frame)
    {
        session.observe(ACCOUNT, "SPAM", "You get some oak logs.", (visibility, allowed, complete) ->
        {
            assertTrue(allowed.getAsBoolean());
            complete.accept(frame);
        });
    }

    private static String acknowledgeOnlyFirst(String body, String replacement)
    {
        try
        {
            JsonObject response = Wire.object(Wire.bytes(body));
            JsonArray receipts = response.getAsJsonArray("receipts");
            for (int index = 1; index < receipts.size(); index++)
            {
                receipts.get(index).getAsJsonObject().addProperty("result", "retry");
            }
            if (replacement != null)
            {
                response.add("replacementConfig", Wire.object(Wire.bytes(replacement)));
            }
            return response.toString();
        }
        catch (IOException e)
        {
            throw new AssertionError(e);
        }
    }

    private static byte[] paddedPng(int bytes)
    {
        // A 1-by-1 PNG with a deterministic ancillary text chunk keeps encoding costs independent of body size.
        byte[] png = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNgYGAAAAAEAAH2FzhVAAAAAElFTkSuQmCC");
        byte[] type = "tEXt".getBytes(StandardCharsets.US_ASCII);
        byte[] keyword = "Comment\0".getBytes(StandardCharsets.US_ASCII);
        byte[] text = new byte[bytes - png.length - 12];
        Arrays.fill(text, (byte) 'x');
        System.arraycopy(keyword, 0, text, 0, keyword.length);
        CRC32 crc = new CRC32();
        crc.update(type);
        crc.update(text);
        int iend = png.length - 12;
        return ByteBuffer.allocate(bytes).put(png, 0, iend).putInt(text.length).put(type).put(text)
            .putInt((int) crc.getValue()).put(png, iend, 12).array();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() - deadline < 0)
        {
            Thread.sleep(5);
        }
        assertTrue("Timed out waiting for the fixture", condition.getAsBoolean());
    }

    private static final class TestClock extends Clock
    {
        private static final Instant START = Instant.parse("2026-12-12T20:00:00Z");
        private volatile long nanos;

        private void setSeconds(long seconds)
        {
            nanos = TimeUnit.SECONDS.toNanos(seconds);
        }

        private void advanceSeconds(long seconds)
        {
            nanos += TimeUnit.SECONDS.toNanos(seconds);
        }

        private void advanceMillis(long millis)
        {
            nanos += TimeUnit.MILLISECONDS.toNanos(millis);
        }

        @Override
        public Instant instant()
        {
            return START.plusNanos(nanos);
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
