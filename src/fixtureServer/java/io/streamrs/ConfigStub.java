package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import javax.net.ssl.SSLContext;

public final class ConfigStub implements AutoCloseable, LoopbackServer.Handler
{
    private static final int DEFAULT_PORT = 8765;
    private static final String UPLOAD_PATH = "/recorded-submissions";
    private static final String LIVE_PATH = "/live";
    private final Path config;
    private final Path responseFile;
    private final SubmissionRecorder recorder;
    private final LoopbackServer server;
    private final String scheme;
    // Each open WebSocket with the config nonce it last reported, and the offer already made to it.
    private final Map<LoopbackServer.Connection, String> sockets = new ConcurrentHashMap<>();
    private final Map<LoopbackServer.Connection, String> offers = new ConcurrentHashMap<>();
    private final ScheduledExecutorService watcher = Executors.newSingleThreadScheduledExecutor(task ->
    {
        Thread thread = new Thread(task, "streamrs-fixture-offers");
        thread.setDaemon(true);
        return thread;
    });
    private final JsonObject counts = new JsonObject();
    private final JsonArray records = new JsonArray();
    private final List<Double> latencies = new ArrayList<>();
    private final long started = System.nanoTime();
    private long commitNanos;
    private volatile long downUntil = System.nanoTime();
    private volatile boolean quiet;
    private Predicate<JsonObject> drop;
    private Duration outage;

    public static void main(String[] args) throws IOException
    {
        List<String> values = new ArrayList<>(Arrays.asList(args));
        boolean drop = values.remove("--drop");
        if (values.size() < 1 || values.size() > 3)
        {
            throw new IllegalArgumentException("Usage: ConfigStub <config file> [port] [response file] [--drop]");
        }
        Path file = Path.of(values.get(0)).toAbsolutePath().normalize();
        int port = values.size() >= 2 ? Integer.parseInt(values.get(1)) : DEFAULT_PORT;
        Path screenshots = Path.of("build", "recorded-submissions", "screenshots").toAbsolutePath().normalize();
        ConfigStub stub = new ConfigStub(file, port, screenshots, values.size() == 3 ? Path.of(values.get(2)) : null);
        if (drop)
        {
            stub.dropOnce(message -> true, Duration.ZERO);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(stub::close, "streamrs-config-shutdown"));
        System.out.println("StreamRS config server at " + stub.url() + " serving " + file);
        System.out.println("StreamRS receiving uploads at " + stub.url().resolve(UPLOAD_PATH)
            + " and " + stub.url().resolve(LIVE_PATH));
        System.out.println("StreamRS fixture screenshot directory " + screenshots);
    }

    ConfigStub(Path config, int port, Path screenshots) throws IOException
    {
        this(config, port, screenshots, null);
    }

    ConfigStub(Path config, int port, Path screenshots, Path response) throws IOException
    {
        this(config, port, screenshots, response, null);
    }

    ConfigStub(Path config, int port, Path screenshots, Path response, SSLContext tls) throws IOException
    {
        this.config = config;
        this.responseFile = response;
        this.recorder = new SubmissionRecorder(screenshots);
        this.scheme = tls == null ? "http" : "https";
        this.server = new LoopbackServer(port, tls, SubmissionRecorder.MAX_BODY_BYTES, this);
        watcher.scheduleWithFixedDelay(this::offerToSockets, 250, 250, TimeUnit.MILLISECONDS);
    }

    URI url()
    {
        return URI.create(scheme + "://127.0.0.1:" + server.port() + "/config");
    }

    // Commits the next matching observation, withholds its acknowledgment and disconnects every client.
    synchronized void dropOnce(Predicate<JsonObject> observation, Duration outage)
    {
        this.drop = observation;
        this.outage = outage;
    }

    // For load runs: print nothing per message and push no config changes.
    void quiet()
    {
        quiet = true;
    }

    @Override
    public LoopbackServer.Response request(LoopbackServer.Request request) throws IOException
    {
        boolean upload = request.path.equals(UPLOAD_PATH) || request.path.equals(LIVE_PATH);
        if (!upload && !List.of("/config", "/stats", "/records").contains(request.path))
        {
            return new LoopbackServer.Response(404);
        }
        String method = upload ? "POST" : "GET";
        if (!request.method.equals(method))
        {
            return new LoopbackServer.Response(405, "Allow: " + method + "\r\n", new byte[0]);
        }
        if (upload)
        {
            return post(request);
        }
        if (request.path.equals("/config"))
        {
            count("gets", 1);
            return Files.isRegularFile(config) ? LoopbackServer.Response.json(readConfig())
                : new LoopbackServer.Response(404);
        }
        return LoopbackServer.Response.json(
            (request.path.equals("/stats") ? stats().toString() : records()).getBytes(StandardCharsets.UTF_8));
    }

    private LoopbackServer.Response post(LoopbackServer.Request request)
    {
        count("posts", 1);
        if (down())
        {
            return new LoopbackServer.Response(503);
        }
        try
        {
            byte[] reply = deliver(request.headers.get("content-type"), request.body, false);
            return reply == null ? null : LoopbackServer.Response.json(reply);
        }
        catch (IllegalArgumentException | CharacterCodingException error)
        {
            return new LoopbackServer.Response(400);
        }
        catch (IOException error)
        {
            System.err.println("StreamRS could not save screenshot evidence: " + error.getMessage());
            return new LoopbackServer.Response(500);
        }
    }

    @Override
    public int upgrade(LoopbackServer.Request request)
    {
        count("upgrades_requested", 1);
        if (!request.path.equals(LIVE_PATH))
        {
            return 404;
        }
        if (down())
        {
            return 503;
        }
        count("upgrades", 1);
        return 101;
    }

    @Override
    public byte[] message(LoopbackServer.Connection socket, byte[] text) throws IOException
    {
        sockets.putIfAbsent(socket, "");
        count("messages", 1);
        if (down())
        {
            return null;
        }
        try
        {
            var nonce = new JsonParser().parse(new String(text, StandardCharsets.UTF_8)).getAsJsonObject().get("configNonce");
            sockets.put(socket, nonce == null ? "" : nonce.getAsString());
            return deliver("application/json", text, true);
        }
        catch (IllegalArgumentException | IllegalStateException | JsonParseException error)
        {
            System.err.println("StreamRS fixture closed a WebSocket after an invalid submission: " + error.getMessage());
            return null;
        }
    }

    @Override
    public void closed(LoopbackServer.Connection socket)
    {
        sockets.remove(socket);
        offers.remove(socket);
    }

    // Returns the acknowledgment, or null to drop the connection without one.
    private synchronized byte[] deliver(String contentType, byte[] body, boolean live) throws IOException
    {
        long start = System.nanoTime();
        SubmissionRecorder.Submission submission = recorder.record(contentType, body);
        commitNanos += System.nanoTime() - start;
        boolean dropNow = tally(submission);
        if (!quiet)
        {
            System.out.println((live ? "StreamRS WS 127.0.0.1" + LIVE_PATH : "POST 127.0.0.1" + UPLOAD_PATH)
                + " " + submission.wire);
            submission.screenshotFiles.values().forEach(path -> System.out.println("StreamRS saved screenshot " + path));
            submission.completedTiles.forEach(tile -> System.out.println("Player completed " + tile));
        }
        if (dropNow)
        {
            drop = null;
            downUntil = System.nanoTime() + outage.toNanos();
            sockets.keySet().forEach(LoopbackServer.Connection::close);
            return null;
        }
        try
        {
            if (responseFile == null)
            {
                // Sockets get changed configs as separate offers instead.
                if (!live)
                {
                    offerInResponse(submission);
                }
            }
            else if (Files.isRegularFile(responseFile))
            {
                var options = new JsonParser().parse(Files.readString(responseFile)).getAsJsonObject();
                if (options.has("loseAcknowledgment") && options.get("loseAcknowledgment").getAsBoolean())
                {
                    System.out.println("StreamRS fixture withheld the acknowledgment for " + submission.envelope.get("submissionId"));
                    return null;
                }
                for (String key : List.of("replacementConfig", "status"))
                {
                    if (options.has(key))
                    {
                        submission.acknowledgment.add(key, options.get(key));
                    }
                }
            }
        }
        catch (IOException | JsonParseException | IllegalStateException | ClassCastException e)
        {
            System.err.println("StreamRS could not read the fixture config or response options. Acknowledging without changes.");
        }
        return submission.acknowledgment.toString().getBytes(StandardCharsets.UTF_8);
    }

    // Records newly credited messages for /stats and /records. Returns whether to drop this submission's reply.
    private boolean tally(SubmissionRecorder.Submission submission)
    {
        JsonArray messages = submission.envelope.getAsJsonArray("messages");
        JsonArray receipts = submission.acknowledgment.getAsJsonArray("receipts");
        boolean added = false;
        boolean matched = false;
        for (int i = 0; i < messages.size(); i++)
        {
            JsonObject message = messages.get(i).getAsJsonObject();
            String kind = message.get("kind").getAsString();
            boolean observation = kind.equals("observation");
            matched |= observation && drop != null && drop.test(message);
            String result = receipts.get(i).getAsJsonObject().get("result").getAsString();
            if (result.equals("duplicate"))
            {
                count("duplicates", 1);
            }
            if (!result.equals("accepted"))
            {
                continue;
            }
            added = true;
            records.add(message);
            count(kind, 1);
            if (observation)
            {
                Instant created = Instant.parse(message.get("createdAt").getAsString());
                latencies.add(Duration.between(created, Instant.now()).toMillis() / 1000.0);
            }
        }
        if (added)
        {
            count("write_transactions", 1);
        }
        return matched;
    }

    private boolean down()
    {
        return System.nanoTime() - downUntil < 0;
    }

    private synchronized void count(String name, int amount)
    {
        counts.addProperty(name, (counts.has(name) ? counts.get(name).getAsInt() : 0) + amount);
    }

    synchronized JsonObject stats()
    {
        JsonObject stats = counts.deepCopy();
        List<Double> ordered = new ArrayList<>(latencies);
        Collections.sort(ordered);
        stats.addProperty("open", sockets.size());
        stats.addProperty("writes", records.size());
        stats.addProperty("uptime", (System.nanoTime() - started) / 1e9);
        stats.addProperty("commit_seconds", commitNanos / 1e9);
        stats.addProperty("p50", ordered.isEmpty() ? 0 : ordered.get(ordered.size() / 2));
        stats.addProperty("p95", ordered.isEmpty() ? 0 : ordered.get((int) (ordered.size() * .95)));
        stats.addProperty("maximum", ordered.isEmpty() ? 0 : ordered.get(ordered.size() - 1));
        return stats;
    }

    synchronized String records()
    {
        return records.toString();
    }

    // Strips the byte order mark that Windows PowerShell adds when it writes UTF-8.
    private byte[] readConfig() throws IOException
    {
        byte[] bytes = Files.readAllBytes(config);
        boolean mark = bytes.length >= 3 && bytes[0] == (byte) 0xef && bytes[1] == (byte) 0xbb && bytes[2] == (byte) 0xbf;
        return mark ? Arrays.copyOfRange(bytes, 3, bytes.length) : bytes;
    }

    // Returns the selected config, or null when there is none to offer.
    private JsonObject candidate() throws IOException
    {
        if (!Files.isRegularFile(config))
        {
            return null;
        }
        byte[] bytes = readConfig();
        if (bytes.length > 65536)
        {
            System.err.println("StreamRS fixture config exceeds 64 KiB. Not offering it.");
            return null;
        }
        return new JsonParser().parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString())
            .getAsJsonObject();
    }

    private void offerInResponse(SubmissionRecorder.Submission submission) throws IOException
    {
        JsonObject candidate = candidate();
        var nonce = candidate == null ? null : candidate.get("configNonce");
        if (nonce != null && nonce.isJsonPrimitive() && nonce.getAsJsonPrimitive().isString()
            && !nonce.equals(submission.envelope.get("configNonce")))
        {
            submission.acknowledgment.add("replacementConfig", candidate);
            System.out.println("StreamRS offering replacementConfig " + nonce + " in POST response.");
        }
    }

    private void offerToSockets()
    {
        if (quiet || responseFile != null || sockets.isEmpty())
        {
            return;
        }
        try
        {
            JsonObject candidate = candidate();
            if (candidate == null || !candidate.has("configNonce"))
            {
                return;
            }
            String next = candidate.get("configNonce").getAsString();
            sockets.forEach((socket, base) ->
            {
                if (base.isEmpty() || base.equals(next) || (base + " " + next).equals(offers.put(socket, base + " " + next)))
                {
                    return;
                }
                JsonObject offer = new JsonObject();
                offer.addProperty("schemaVersion", 1);
                offer.addProperty("baseConfigNonce", base);
                offer.add("replacementConfig", candidate);
                try
                {
                    socket.send(offer.toString().getBytes(StandardCharsets.UTF_8));
                }
                catch (IOException disconnected)
                {
                    offers.remove(socket);
                }
            });
        }
        catch (IOException | JsonParseException | IllegalStateException | ClassCastException
            | UnsupportedOperationException partlyWritten)
        {
            // The file is being replaced. Try again on the next pass.
        }
    }

    @Override
    public void close()
    {
        watcher.shutdownNow();
        server.close();
    }
}
