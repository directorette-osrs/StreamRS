package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import io.streamrs.RecordingReceiver.Post;
import io.streamrs.StreamRsConfig.ScreenshotChatVisibility;
import java.awt.image.BufferedImage;
import java.net.InetSocketAddress;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class RcWebhookTest
{
    private static final String CONFIG = "http://127.0.0.1:8765/config";
    private static final String UPLOAD = "http://127.0.0.1:8765/recorded-submissions";
    private static final String OAK = "You get some oak logs.";
    private static final String BARK = "You've been awarded 42 Anima-infused bark.";
    private static final String OAK_FILTER = "{\"field\":\"text\",\"op\":\"ieq\",\"value\":\"YOU GET SOME OAK LOGS.\"}";
    private static final String BARK_FILTER = "{\"field\":\"text\",\"op\":\"matches\",\"value\":"
        + "\"You've been awarded ([0-9]+) Anima-infused bark[.]\",\"captures\":{\"quantity\":1}}";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void nestedWebhookUsesApprovedDestinationDuringResponseSwaps() throws Exception
    {
        JsonObject initial = config("bark", BARK_FILTER, "{\"awarded\":{\"quantity\":{\"$field\":\"quantity\"}}}");
        JsonObject oak = config("oak", OAK_FILTER, "{\"chat\":{\"type\":{\"$field\":\"message_type\"}}}");
        JsonObject screenshot = oak.deepCopy();
        screenshot.addProperty("configNonce", "oak-with-image");
        JsonArray evidence = new JsonArray();
        evidence.add("screenshot");
        rule(screenshot).add("evidence", evidence);
        JsonObject noScreenshot = screenshot.deepCopy();
        noScreenshot.addProperty("configNonce", "oak-without-image");
        rule(noScreenshot).remove("evidence");
        JsonObject alternateUrl = noScreenshot.deepCopy();
        alternateUrl.addProperty("configNonce", "different-callback");
        rule(alternateUrl).getAsJsonObject("callback").addProperty("url", UPLOAD + "?other=1");

        Path directory = folder.newFolder().toPath();
        BlockingQueue<Post> posts = new LinkedBlockingQueue<>();
        RecordingReceiver recorder = new RecordingReceiver(directory.resolve("images"), posts::add, text -> {});
        recorder.config = initial.toString();
        OkHttpClient http = StreamSession.httpClient(new OkHttpClient.Builder()).addInterceptor(recorder).build();
        TestClock time = new TestClock();
        StreamSession session = new StreamSession(new LocalState(directory), http, time, time.nanoseconds::get,
            FixtureEndpoint::parse, true);
        try
        {
            session.start();
            session.setAccount(42L, "player");
            session.setEventUrl(CONFIG);
            await(() -> session.view().offered != null);
            AtomicInteger frameRequests = new AtomicInteger();
            byte[] png = RuneLiteScreenshot.encode(new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB));
            StreamSession.ScreenshotSource frame = (mode, allowed, done) ->
            {
                assertEquals(ScreenshotChatVisibility.HIDE_ALL, mode);
                assertTrue(allowed.getAsBoolean());
                frameRequests.incrementAndGet();
                done.accept(png);
            };
            session.setScreenshotChatVisibility(ScreenshotChatVisibility.HIDE_ALL);
            session.observe(42L, "SPAM", BARK, frame);
            flush(session, time);
            assertTrue(posts.isEmpty());
            session.approve(session.view(), time.instant().plusSeconds(3600), Map.of("game_messages", true, "screenshots", true));
            flush(session, time);
            assertEquals(List.of(), observations(take(posts, http)));

            replyWith(recorder, oak);
            session.observe(42L, "SPAM", BARK, frame);
            flush(session, time);
            Post bark = take(posts, http);
            assertEquals(UPLOAD, bark.url);
            assertEquals("bark", bark.envelope.get("configNonce").getAsString());
            assertEquals(Wire.object(Wire.bytes("{\"awarded\":{\"quantity\":42}}")), output(bark));
            assertTrue(bark.screenshots.isEmpty());
            assertEquals(0, frameRequests.get());
            assertEquals("oak", session.view().active.nonce);

            replyWith(recorder, screenshot);
            session.observe(42L, "SPAM", BARK, frame);
            session.observe(42L, "GAMEMESSAGE", OAK, frame);
            flush(session, time);
            Post beforeImage = take(posts, http);
            assertEquals("oak", beforeImage.envelope.get("configNonce").getAsString());
            assertEquals(Wire.object(Wire.bytes("{\"chat\":{\"type\":\"GAMEMESSAGE\"}}")), output(beforeImage));
            assertTrue(beforeImage.screenshots.isEmpty());
            assertEquals(0, frameRequests.get());
            assertEquals("oak-with-image", session.view().active.nonce);

            replyWith(recorder, noScreenshot);
            session.observe(42L, "GAMEMESSAGE", OAK, frame);
            flush(session, time);
            Post image = take(posts, http);
            assertEquals("oak-with-image", image.envelope.get("configNonce").getAsString());
            assertEquals(output(beforeImage), output(image));
            assertEquals(1, image.screenshots.size());
            assertEquals(1, frameRequests.get());
            assertEquals("oak-without-image", session.view().active.nonce);

            replyWith(recorder, alternateUrl);
            session.observe(42L, "GAMEMESSAGE", OAK, frame);
            flush(session, time);
            Post withoutImage = take(posts, http);
            assertEquals("oak-without-image", withoutImage.envelope.get("configNonce").getAsString());
            assertEquals(output(image), output(withoutImage));
            assertTrue(withoutImage.screenshots.isEmpty());
            assertEquals(1, frameRequests.get());
            assertEquals("oak-without-image", session.view().active.nonce);
            assertFalse(session.view().pending);
            assertEquals(UPLOAD, withoutImage.url);
            for (Post post : posts)
            {
                assertEquals(UPLOAD, post.url);
            }
        }
        finally
        {
            session.suspend();
            http.dispatcher().executorService().shutdownNow();
        }
    }

    @Test
    public void approvedWebhookDoesNotSendItsBodyToARedirect() throws Exception
    {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        String upload = base + "/upload";
        byte[] config = Wire.bytes(config("no-redirect", OAK_FILTER, "{}").toString().replace(UPLOAD, upload));
        BlockingQueue<JsonObject> approved = new LinkedBlockingQueue<>();
        AtomicInteger redirected = new AtomicInteger();
        server.createContext("/config", request ->
        {
            try
            {
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(200, config.length);
                request.getResponseBody().write(config);
            }
            finally
            {
                request.close();
            }
        });
        server.createContext("/upload", request ->
        {
            try
            {
                approved.add(Wire.object(request.getRequestBody().readAllBytes()));
                request.getResponseHeaders().set("Location", base + "/unapproved");
                request.sendResponseHeaders(307, -1);
            }
            finally
            {
                request.close();
            }
        });
        server.createContext("/unapproved", request ->
        {
            try
            {
                redirected.incrementAndGet();
                request.sendResponseHeaders(204, -1);
            }
            finally
            {
                request.close();
            }
        });

        OkHttpClient http = StreamSession.httpClient(new OkHttpClient.Builder()).build();
        TestClock time = new TestClock();
        StreamSession session = new StreamSession(new LocalState(folder.newFolder().toPath()), http, time,
            time.nanoseconds::get, FixtureEndpoint::parse, true);
        server.start();
        try
        {
            session.start();
            session.setAccount(42L, "player");
            session.setEventUrl(base + "/config");
            await(() -> session.view().offered != null);
            session.approve(session.view(), time.instant().plusSeconds(3600), Map.of("game_messages", true, "screenshots", false));
            session.observe(42L, "SPAM", OAK);
            flush(session, time);
            JsonObject submitted = approved.poll(2, TimeUnit.SECONDS);
            assertNotNull(submitted);
            assertTrue(submitted.getAsJsonArray("messages").toString().contains("\"kind\":\"observation\""));
            await(() -> http.dispatcher().runningCallsCount() == 0);
            assertEquals(0, redirected.get());
            assertTrue(session.view().status.contains("Receiver refused"));
        }
        finally
        {
            session.suspend();
            server.stop(0);
            http.connectionPool().evictAll();
            http.dispatcher().executorService().shutdownNow();
        }
    }

    @Test
    public void validatorRejectsIneligibleCallbackShapes() throws Exception
    {
        JsonObject config = config("examples", OAK_FILTER, "{\"valid\":{\"$field\":\"message_type\"}}");
        parse(config);
        JsonObject callback = rule(config).getAsJsonObject("callback");
        callback.add("template", Wire.object(Wire.bytes("{\"bad\":{\"$field\":\"text\"}}")));
        assertThrows(IllegalArgumentException.class, () -> parse(config));
        callback.add("template", Wire.object(Wire.bytes("{\"a\":{\"b\":{\"c\":{\"d\":{\"e\":{\"$field\":\"message_type\"}}}}}}")));
        assertThrows(IllegalArgumentException.class, () -> parse(config));
        JsonObject largeTemplate = new JsonObject();
        for (int index = 0; index < 17; index++)
        {
            largeTemplate.add("field_" + index, Wire.object(Wire.bytes("{\"$field\":\"message_type\"}")));
        }
        callback.add("template", largeTemplate);
        assertThrows(IllegalArgumentException.class, () -> parse(config));
        callback.add("template", new JsonObject());
        parse(config);
        callback.addProperty("url", UPLOAD.replace(":8765", ":8766"));
        assertThrows(IllegalArgumentException.class, () -> parse(config));

        rule(config).add("callback", Wire.object(Wire.bytes("{\"type\":\"Sum\",\"windowSeconds\":60,\"field\":\"message_type\"}")));
        assertThrows(IllegalArgumentException.class, () -> parse(config));
        rule(config).add("callback", Wire.object(Wire.bytes("{\"type\":\"Count\",\"windowSeconds\":59}")));
        assertThrows(IllegalArgumentException.class, () -> parse(config));
    }

    private static void parse(JsonObject config) throws Exception
    {
        EventConfig.parse(Wire.bytes(config.toString()), FixtureEndpoint::parse, true);
    }

    private static JsonObject config(String nonce, String filter, String template) throws Exception
    {
        return Wire.object(Wire.bytes("{\"schemaVersion\":1,\"catalogVersion\":1,\"eventId\":\"rc-test\","
            + "\"configNonce\":\"" + nonce + "\",\"uploadUrl\":\"" + UPLOAD + "\",\"offeredCategories\":[\"game_messages\",\"screenshots\"],"
            + "\"rules\":[{\"id\":\"report\",\"event\":\"game_message\",\"where\":[" + filter + "],\"callback\":{"
            + "\"type\":\"Webhook\",\"url\":\"" + UPLOAD + "\",\"template\":" + template + "}}]}"));
    }

    private static JsonObject rule(JsonObject config)
    {
        return config.getAsJsonArray("rules").get(0).getAsJsonObject();
    }

    private static void replyWith(RecordingReceiver recorder, JsonObject replacement)
    {
        recorder.responseBody = body ->
        {
            JsonObject response = new JsonParser().parse(body).getAsJsonObject();
            response.add("replacementConfig", replacement);
            return response.toString();
        };
    }

    private static void flush(StreamSession session, TestClock time)
    {
        time.nanoseconds.addAndGet(TimeUnit.SECONDS.toNanos(6));
        session.pump();
    }

    private static Post take(BlockingQueue<Post> posts, OkHttpClient http) throws InterruptedException
    {
        Post post = posts.poll(2, TimeUnit.SECONDS);
        assertNotNull(post);
        await(() -> http.dispatcher().runningCallsCount() == 0);
        assertNull(posts.poll());
        return post;
    }

    private static void await(BooleanSupplier ready) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline)
        {
            Thread.sleep(10);
        }
        assertTrue(ready.getAsBoolean());
    }

    private static List<JsonObject> observations(Post post)
    {
        return StreamSupport.stream(post.envelope.getAsJsonArray("messages").spliterator(), false)
            .map(JsonElement::getAsJsonObject).filter(message -> "observation".equals(message.get("kind").getAsString()))
            .collect(Collectors.toList());
    }

    private static JsonObject output(Post post)
    {
        List<JsonObject> observations = observations(post);
        assertEquals(1, observations.size());
        return observations.get(0).getAsJsonObject("outputs").getAsJsonObject("report");
    }

    private static final class TestClock extends Clock
    {
        private final AtomicLong nanoseconds = new AtomicLong();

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

        @Override
        public Instant instant()
        {
            return Instant.EPOCH.plusNanos(nanoseconds.get());
        }
    }
}
