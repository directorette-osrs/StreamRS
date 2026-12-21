package io.streamrs;

import com.google.gson.JsonObject;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import okhttp3.OkHttpClient;
import okhttp3.Request;

import static org.junit.Assert.*;

public final class LiveCheck
{
    private static final char[] PASSWORD = "changeit".toCharArray();
    private static OkHttpClient HTTP;
    private static SSLContext tls;
    private static final String WILLOW = "You get some willow logs.";
    private static final Map<String, Boolean> ALLOW = Map.of("game_messages", true);

    public static void main(String[] args) throws Exception
    {
        // Must precede the first client, which reads the default trust store once.
        tls = trustLoopbackCertificate(Path.of("build", "live-tls.p12"));
        HTTP = StreamSession.httpClient(new OkHttpClient.Builder()).build();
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

    // One throwaway certificate serves the receiver and is the only one this JVM trusts.
    private static SSLContext trustLoopbackCertificate(Path store) throws Exception
    {
        Files.createDirectories(store.getParent());
        Files.deleteIfExists(store);
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process process = new ProcessBuilder(keytool, "-genkeypair", "-alias", "fixture", "-keyalg", "RSA",
            "-keysize", "2048", "-validity", "2", "-dname", "CN=localhost", "-ext", "SAN=IP:127.0.0.1",
            "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", new String(PASSWORD))
            .inheritIO().start();
        assertEquals("keytool failed", 0, process.waitFor());
        System.setProperty("javax.net.ssl.trustStore", store.toAbsolutePath().toString());
        System.setProperty("javax.net.ssl.trustStorePassword", new String(PASSWORD));
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(store))
        {
            keys.load(input, PASSWORD);
        }
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, PASSWORD);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(factory.getKeyManagers(), null, null);
        return context;
    }

    private static void run(boolean http, boolean load) throws Exception
    {
        Path dir = Files.createTempDirectory(Path.of("build"), "load-");
        Path config = dir.resolve("live.json");
        List<StreamSession> clients = new ArrayList<>();
        try (ConfigStub server = new ConfigStub(config, 0, dir.resolve("screenshots"), null, tls))
        {
            String url = server.url().toString();
            String upload = (http ? "https://" : "wss://") + server.url().getAuthority() + "/live";
            String text = Files.readString(Path.of("fixtures/live.json")).replace("ws://127.0.0.1:8765/live", upload);
            Files.writeString(config, http ? text.replace("\"schemaVersion\": 2", "\"schemaVersion\": 1") : text);
            if (load)
            {
                // Keep aggregate window boundaries out of the timed comparison.
                JsonObject timed = Wire.object(Files.readAllBytes(config));
                timed.getAsJsonArray("rules").remove(1);
                Files.writeString(config, timed.toString());
                server.quiet();
                server.dropOnce(message -> message.get("sequence").getAsInt() == 3, Duration.ofSeconds(6));
            }
            else if (!http)
            {
                server.dropOnce(message -> true, Duration.ofSeconds(2));
            }
            if (!load)
            {
                exercise(http, clients, dir, config, server);
                return;
            }
            for (long id = 1; id <= 149; id++)
            {
                StreamSession client = new StreamSession(new LocalState(dir.resolve("player" + id)), HTTP,
                    Clock.systemUTC(), System::nanoTime);
                clients.add(client);
                client.start();
                client.setAccount(id, "Player");
                client.setEventUrl(url);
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
            JsonObject stats = server.stats();
            System.out.println((http ? "HTTPS " : "WSS ") + stats + " duration=" + (System.nanoTime() - start) / 1e9
                + " drops=" + clients.stream().mapToLong(c -> c.view().dropped).sum());
            assertEquals(149 * 8, stats.get("observation").getAsInt());
            assertEquals(149, stats.get("permission_snapshot").getAsInt());
            assertTrue(stats.get("duplicates").getAsInt() > 0);
        }
        finally
        {
            clients.forEach(StreamSession::suspend);
        }
    }

    private static void exercise(boolean http, List<StreamSession> clients, Path dir, Path config,
        ConfigStub server) throws Exception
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
        first.setEventUrl(server.url().toString());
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
        JsonObject stats = server.stats();
        assertEquals(1, stats.get("observation").getAsInt());
        assertEquals(1, stats.get("aggregate_summary").getAsInt());
        assertEquals(2, stats.get("permission_change").getAsInt());
        String records = server.records();
        assertTrue(records.contains("\"value\":1"));
        assertTrue(records.indexOf("\"allowed\":false") < records.indexOf("\"allowed\":true"));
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
        assertTrue(server.records().contains("invalid_config"));
        assertEquals("willow-1", c.view().active.nonce);
        Files.writeString(config, oak);
        await(() -> c.view().active.nonce.equals("oak-1"), clients);
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        assertTrue(server.records().contains("\"outcome\":\"active\""));
        c.observe(1L, "SPAM", WILLOW);
        assertEquals(0, c.view().queueDepth);
        c.observe(1L, "SPAM", "You get some oak logs.");
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        assertTrue(server.records().contains("\"matchedConfigNonce\":\"oak-1\""));
        Files.writeString(config, oak.replace("oak-1", "extra").replace("[\"game_messages\"]", "[\"game_messages\",\"xp\"]"));
        await(() -> c.view().pending, clients);
        assertEquals("oak-1", c.view().active.nonce);
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        assertTrue(server.records().contains("pending_approval"));
        c.approve(c.view(), clock.instant().plusSeconds(60), Map.of("game_messages", true, "xp", false));
        assertEquals("extra", c.view().active.nonce);
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        Files.writeString(config, oak.replace("oak-1", "move").replace("wss://", "https://")
            .replace("\"schemaVersion\": 2", "\"schemaVersion\": 1"));
        await(() -> c.view().pending, clients);
        assertEquals("wss", c.view().active.uploadUrl.getScheme());
        assertEquals("https", c.view().offered.uploadUrl.getScheme());
        seconds.addAndGet(6);
        await(() -> c.view().queueDepth == 0, clients);
        assertTrue(server.records().contains("receiver_change"));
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
