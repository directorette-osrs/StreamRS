package io.streamrs;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import okhttp3.OkHttpClient;
import okhttp3.Request;

import static org.junit.Assert.*;

public final class LiveCheck
{
    private static String url;
    private static final OkHttpClient HTTP = StreamSession.httpClient(new OkHttpClient.Builder()).build();
    private static final String WILLOW = "You get some willow logs.";
    private static final Map<String, Boolean> ALLOW = Map.of("game_messages", true);

    public static void main(String[] args) throws Exception
    {
        try
        {
            run(false, false);
            run(true, false);
            if (args.length == 0)
            {
                run(false, true);
                run(true, true);
            }
        }
        finally
        {
            HTTP.dispatcher().executorService().shutdown();
            HTTP.connectionPool().evictAll();
        }
    }

    private static String get(String path) throws IOException
    {
        try (var response = HTTP.newCall(new Request.Builder().url(url + path).build()).execute())
        {
            assertEquals(200, response.code());
            return response.body().string();
        }
    }

    private static void run(boolean http, boolean load) throws Exception
    {
        Path dir = Files.createTempDirectory(Path.of("build"), "load-");
        Path config = Files.copy(Path.of("fixtures/live.json"), dir.resolve("live.json"));
        List<String> command = new ArrayList<>(List.of("py", "-3", "tools/live.py", config.toString(),
            "--tls", "--ready", dir.resolve("ready").toString(), "--db", dir.resolve("records.db").toString()));
        if (load)
        {
            // Keep aggregate window boundaries out of the timed comparison.
            JsonObject timed = Wire.object(Files.readAllBytes(config));
            timed.getAsJsonArray("rules").remove(1);
            Files.writeString(config, timed.toString());
            command.addAll(List.of("--load", "--drop", "--outage", "6"));
        }
        else if (!http)
        {
            command.addAll(List.of("--drop", "--outage", "2"));
        }
        if (http)
        {
            command.add("--http");
        }
        Process server = new ProcessBuilder(command).inheritIO().start();
        List<StreamSession> clients = new ArrayList<>();
        try
        {
            await(() -> {
                assertTrue(server.isAlive());
                return Files.exists(dir.resolve("ready"));
            }, clients);
            url = "https://127.0.0.1:" + Files.readString(dir.resolve("ready"));
            if (!load)
            {
                exercise(http, clients, dir, config);
                return;
            }
            for (long id = 1; id <= 149; id++)
            {
                StreamSession client = new StreamSession(new LocalState(dir.resolve("player" + id)), HTTP,
                    Clock.systemUTC(), System::nanoTime);
                clients.add(client);
                client.start();
                client.setAccount(id, "Player");
                client.setEventUrl(url + "/config");
            }
            await(() -> clients.stream().allMatch(c -> c.view().active != null), clients);
            for (StreamSession c : clients)
            {
                c.approve(c.view(), Instant.now().plusSeconds(300), ALLOW);
            }
            if (!http)
            {
                await(() -> clients.stream().allMatch(c -> c.view().connection.endsWith("connected")), clients);
            }
            long start = System.nanoTime();
            // Dispatch the due batch before generating the next observation. Otherwise
            // sampling just before a pump can merge two five-second rounds into one.
            var feeder = Executors.newScheduledThreadPool(16);
            try
            {
                for (int i = 0; i < clients.size(); i++)
                {
                    long player = i + 1;
                    StreamSession client = clients.get(i);
                    feeder.scheduleWithFixedDelay(() -> {
                        client.pump();
                        if (client.view().admitted < 8)
                        {
                            client.observe(player, "SPAM", WILLOW);
                        }
                    }, 0, 5, TimeUnit.SECONDS);
                }
                for (int round = 1; round <= 8; round++)
                {
                    int target = round;
                    await(() -> clients.stream().allMatch(c -> c.view().admitted >= target), clients);
                }
            }
            finally
            {
                feeder.shutdown();
            }
            await(() -> clients.stream().allMatch(c -> c.view().queueDepth == 0), clients);
            String stats = get("/stats");
            System.out.println((http ? "HTTPS " : "WSS ") + stats + " duration=" + (System.nanoTime() - start) / 1e9
                + " drops=" + clients.stream().mapToLong(c -> c.view().dropped).sum());
            JsonObject counts = Wire.object(Wire.bytes(stats));
            assertEquals(149 * 8, counts.get("observation").getAsInt());
            assertEquals(149, counts.get("permission_snapshot").getAsInt());
            assertTrue(counts.get("duplicates").getAsInt() > 0);
        }
        finally
        {
            clients.forEach(StreamSession::suspend);
            server.descendants().forEach(ProcessHandle::destroy);
            server.destroy();
            server.waitFor();
        }
    }

    private static void exercise(boolean http, List<StreamSession> clients, Path dir, Path config) throws Exception
    {
        AtomicLong seconds = new AtomicLong();
        Clock clock = new Clock()
        {
            public Instant instant() { return Instant.ofEpochSecond(1800000000 + seconds.get()); }
            public ZoneId getZone() { return ZoneId.of("UTC"); }
            public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
        };
        Path state = dir.resolve("state");
        StreamSession first = new StreamSession(new LocalState(state), HTTP, clock, () -> seconds.get() * 1000000000L);
        clients.add(first);
        first.start();
        first.setAccount(1L, "One");
        first.setEventUrl(url + "/config");
        await(() -> first.view().active != null, clients);
        first.approve(first.view(), clock.instant().plusSeconds(600), ALLOW);
        first.observe(1L, "SPAM", WILLOW);
        seconds.set(61);
        first.pump();
        seconds.addAndGet(6);
        if (!http)
        {
            await(() -> first.view().retryMillis > 0, clients);
            assertTrue(first.view().retryMillis <= 1250);
            first.suspend();
            clients.clear();
        }
        StreamSession c = http ? first : new StreamSession(new LocalState(state), HTTP, clock,
            () -> seconds.get() * 1000000000L);
        if (!http)
        {
            clients.add(c);
            c.start();
            c.setAccount(2L, "Two");
            c.pump();
            assertNull(c.view().approval);
            assertEquals(0, c.view().queueDepth);
            assertEquals(0, c.view().submissionAttempts);
            c.setAccount(1L, "One");
            assertTrue(c.view().queueDepth > 0);
            await(() -> c.view().retryMillis > 0, clients);
            Thread.sleep(2100);
            seconds.addAndGet(3);
        }
        await(() -> c.view().queueDepth == 0, clients);
        c.setPermission(c.view(), "game_messages", false);
        c.setPermission(c.view(), "game_messages", true);
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        JsonObject stats = Wire.object(Wire.bytes(get("/stats")));
        assertEquals(1, stats.get("observation").getAsInt());
        assertEquals(1, stats.get("aggregate_summary").getAsInt());
        assertEquals(2, stats.get("permission_change").getAsInt());
        String records = get("/records");
        assertTrue(records.contains("\"value\": 1"));
        assertTrue(records.indexOf("\"allowed\": false") < records.indexOf("\"allowed\": true"));
        if (http)
        {
            return;
        }
        assertTrue(stats.get("duplicates").getAsInt() > 0);
        String oak = Files.readString(config).replace("willow", "oak");
        Files.writeString(config, oak.replace("oak-1", "bad").replace("game_messages", "unknown"));
        await(() -> c.view().configFailures == 1, clients);
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        assertTrue(get("/records").contains("invalid_config"));
        assertEquals("willow-1", c.view().active.nonce);
        Files.writeString(config, oak);
        await(() -> c.view().active.nonce.equals("oak-1"), clients);
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        assertTrue(get("/records").contains("\"outcome\": \"active\""));
        c.observe(1L, "SPAM", WILLOW);
        assertEquals(0, c.view().queueDepth);
        c.observe(1L, "SPAM", "You get some oak logs.");
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        assertTrue(get("/records").contains("\"matchedConfigNonce\": \"oak-1\""));
        Files.writeString(config, oak.replace("oak-1", "extra").replace("[\"game_messages\"]", "[\"game_messages\",\"xp\"]"));
        await(() -> c.view().pending, clients);
        assertEquals("oak-1", c.view().active.nonce);
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        assertTrue(get("/records").contains("pending_approval"));
        c.approve(c.view(), clock.instant().plusSeconds(60), Map.of("game_messages", true, "xp", false));
        assertEquals("extra", c.view().active.nonce);
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        Files.writeString(config, oak.replace("oak-1", "move").replace("ws://", "http://")
            .replace("\"schemaVersion\": 2", "\"schemaVersion\": 1"));
        await(() -> c.view().pending, clients);
        assertEquals("wss", c.view().active.uploadUrl.getScheme());
        assertEquals("https", c.view().offered.uploadUrl.getScheme());
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        assertTrue(get("/records").contains("receiver_change"));
        c.stopSharing(c.view());
        assertTrue(c.view().connection.endsWith("offline"));
    }

    private static void await(BooleanSupplier ready, List<StreamSession> clients) throws Exception
    {
        long limit = System.nanoTime() + 30_000_000_000L;
        while (!ready.getAsBoolean())
        {
            if (System.nanoTime() > limit)
            {
                fail(clients.isEmpty() ? "Receiver startup" : clients.get(0).view().status + clients.get(0).view().connection);
            }
            clients.forEach(StreamSession::pump);
            Thread.sleep(50);
        }
    }
}
