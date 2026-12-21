package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.streamrs.ObservationType.EvidenceAction;
import io.streamrs.RecordingReceiver.Post;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import okhttp3.OkHttpClient;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * Pins every byte the session sends and persists for three scripted runs. A refactor must leave the files under
 * src/test/resources/golden unchanged. After an intended change, regenerate with
 * {@code .\tools\dev.ps1 test -PupdateGolden} and review the diff.
 *
 * Random UUIDs are numbered in order of appearance, so reuse and identity still have to match.
 */
public class GoldenSessionTest
{
    private static final String CONFIG = "http://127.0.0.1:8765/config";
    private static final Pattern UUIDS =
        Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final byte[] PNG = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final StringBuilder transcript = new StringBuilder();
    private final AtomicLong nanos = new AtomicLong();
    private final BlockingQueue<Post> posts = new LinkedBlockingQueue<>();
    private final Clock clock = new Clock()
    {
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
            return Instant.EPOCH.plusNanos(nanos.get());
        }
    };
    private Path directory;
    private RecordingReceiver receiver;
    private OkHttpClient http;
    private StreamSession session;

    @Test
    public void smokeFixtureOverHttp() throws Exception
    {
        String config = fixture("smoke.json");
        open(config);
        load("alpha-smoke-1");
        approve();
        step("approve", 6);

        message("GAMEMESSAGE", "You get some oak logs.");
        message("SPAM", "You've been awarded 42 Anima-infused bark.");
        observe(ObservationType.INVENTORY_CHANGED, "item_id=1521 count_before=0 count_after=1 delta=1");
        observe(ObservationType.EQUIPMENT_CHANGED, "item_id=1351 count_before=0 count_after=1 delta=1");
        observe(ObservationType.SKILL_XP, "skill=WOODCUTTING xp_before=1000 xp_after=1037 xp_delta=37");
        observe(ObservationType.REGION_TRANSITION, "from_region_id=12594 to_region_id=12850 instanced=false");
        observe(ObservationType.ACTOR_DEATH, "npc_id=655 npc_index=2 world=301 tick=20");
        observe(ObservationType.NPC_HIT, "npc_id=655 npc_index=2 world=301 tick=20 hitsplat_type=1 amount=4 is_mine=true");
        loot(ObservationType.NPC_GROUND_LOOT, "npc_id", "656", 995, 7);
        loot(ObservationType.SERVER_NPC_LOOT, "npc_id", "655", 526, 1);
        step("observations", 6);

        step("heartbeat", 61);

        receiver.responseBody = replacement(config.replace("alpha-smoke-1", "alpha-smoke-2"));
        message("GAMEMESSAGE", "You get some yew logs.");
        step("response offering a replacement config", 6);
        receiver.responseBody = body -> body;
        step("config receipt", 6);

        session.setPermission(session.view(), "loot", false);
        step("loot blocked", 6);

        receiver.loseNextAcknowledgment = true;
        message("GAMEMESSAGE", "You get some oak logs.");
        step("dropped acknowledgment", 6);
        state("after dropped acknowledgment");
        restart();
        step("replay after restart", 6);
        finish("smoke-http", "");
    }

    @Test
    public void releaseCandidateEvidenceOverHttp() throws Exception
    {
        open(fixture("rc-reference.json"));
        load("rc-reference-1");
        approve();
        step("approve", 6);

        message("GAMEMESSAGE", "You get some oak logs.");
        message("SPAM", "You've been awarded 5 Anima-infused bark.");
        observe(ObservationType.NPC_HIT, "npc_id=2793 npc_index=2 world=301 tick=20 hitsplat_type=1 amount=8 is_mine=true");
        observe(ObservationType.ACTOR_DEATH, "npc_id=2793 npc_index=2 world=301 tick=21");
        step("hit and death evidence", 6);
        observe(ObservationType.EQUIPMENT_CHANGED, "item_id=1351 count_before=0 count_after=1 delta=1");
        observe(ObservationType.SKILL_XP, "skill=WOODCUTTING xp_before=1000 xp_after=1037 xp_delta=37");
        observe(ObservationType.REGION_TRANSITION, "from_region_id=12594 to_region_id=12850 instanced=false");
        loot(ObservationType.NPC_GROUND_LOOT, "npc_id", "2793", 1739, 1);
        loot(ObservationType.SERVER_NPC_LOOT, "npc_id", "2793", 526, 1);
        step("equipment and loot", 6);
        step("aggregate summaries and heartbeat", 61);

        receiver.loseNextAcknowledgment = true;
        observe(ObservationType.INVENTORY_CHANGED, "item_id=1521 count_before=0 count_after=1 delta=1");
        step("dropped acknowledgment with a screenshot", 6);
        state("after dropped acknowledgment");
        restart();
        step("replay after restart", 6);
        finish("rc-reference-http", "");
    }

    @Test
    public void liveDeliveryOverWebSocket() throws Exception
    {
        Socket socket = new Socket();
        try (LoopbackServer server = new LoopbackServer(0, null, 4 * 1024 * 1024, socket))
        {
            String upload = "ws://127.0.0.1:" + server.port() + "/live";
            String config = liveConfig(upload, "live-1");
            open(config);
            load("live-1");
            approve();
            connect();
            exchange(socket, "approve");

            message("SPAM", "You get some willow logs.");
            loot(ObservationType.ACTIVITY_LOOT, "source", "barrows", 4708, 1);
            observe(ObservationType.VARBIT_CHANGED, "varbit_id=4104 value=1");
            observe(ObservationType.VARPLAYER_CHANGED, "varplayer_id=173 value=1");
            observe(ObservationType.NPC_HIT,
                "npc_id=2793 npc_index=2 world=301 tick=20 hitsplat_type=1 amount=8 is_mine=true");
            exchange(socket, "observations with container evidence");

            nanos.addAndGet(Duration.ofSeconds(61).toNanos());
            exchange(socket, "aggregate summary");

            socket.connection.send(Wire.bytes("{\"schemaVersion\":1,\"baseConfigNonce\":\"live-1\",\"replacementConfig\":"
                + liveConfig(upload, "live-2") + "}"));
            await(() -> session.view().active.nonce.equals("live-2"));
            exchange(socket, "config receipt for a pushed replacement");

            socket.drop.set(true);
            message("SPAM", "You get some willow logs.");
            nanos.addAndGet(Duration.ofSeconds(6).toNanos());
            await(() -> session.view().retryMillis > 0);
            flush(socket, "dropped acknowledgment");
            state("after dropped acknowledgment");
            restart();
            connect();
            exchange(socket, "replay after restart");

            String binding = LocalState.binding(42L, CONFIG, "live", upload, 2);
            finish("live-websocket", binding);
        }
    }

    private void open(String config) throws IOException
    {
        directory = folder.newFolder().toPath();
        receiver = new RecordingReceiver(directory.resolve("recorded-screenshots"), posts::add, ignored -> {});
        receiver.config = config;
        http = new OkHttpClient.Builder().addInterceptor(chain ->
        {
            line(chain.request().method() + " " + chain.request().url()
                + " Accept=" + chain.request().header("Accept"));
            return receiver.intercept(chain);
        }).build();
        newSession();
    }

    // The one place that knows how the development launcher builds a session.
    private void newSession() throws IOException
    {
        session = build();
        begin();
    }

    private StreamSession build() throws IOException
    {
        return new StreamSession(new LocalState(directory), http, clock, nanos::get, FixtureEndpoint::parse);
    }

    private void begin()
    {
        session.start();
        session.setAccount(42L, "Golden player");
    }

    private void load(String nonce) throws Exception
    {
        session.setEventUrl(CONFIG);
        await(() -> session.view().active != null && session.view().active.nonce.equals(nonce));
    }

    private void approve()
    {
        StreamSession.View view = session.view();
        Map<String, Boolean> permissions = new LinkedHashMap<>();
        view.offered.categories.forEach(category -> permissions.put(category, true));
        session.approve(view, clock.instant().plus(Duration.ofDays(7)), permissions);
        assertNotNull(session.view().approval);
    }

    private void restart() throws Exception
    {
        session.suspend();
        line("--- restart");
        int mark = transcript.length();
        session = build();
        // The saved config must replay before the refetched one applies, which needs the session's monitor.
        synchronized (session)
        {
            begin();
            while (transcript.indexOf("GET ", mark) < 0)
            {
                Thread.sleep(1);
            }
            session.pump();
        }
        await(() -> session.view().active != null && http.dispatcher().runningCallsCount() == 0);
    }

    private void message(String type, String text)
    {
        session.observe(42L, type, text);
    }

    private void observe(ObservationType type, String values)
    {
        JsonObject fields = new JsonObject();
        for (String entry : values.split(" "))
        {
            String[] pair = entry.split("=");
            if (pair[1].matches("-?[0-9]+"))
            {
                fields.addProperty(pair[0], Integer.parseInt(pair[1]));
            }
            else if (pair[1].equals("true") || pair[1].equals("false"))
            {
                fields.addProperty(pair[0], Boolean.parseBoolean(pair[1]));
            }
            else
            {
                fields.addProperty(pair[0], pair[1]);
            }
        }
        send(type, fields);
    }

    private void loot(ObservationType type, String key, String value, int item, int quantity)
    {
        JsonObject fields = new JsonObject();
        if (key.equals("npc_id"))
        {
            fields.addProperty(key, Integer.parseInt(value));
        }
        else
        {
            fields.addProperty(key, value);
        }
        JsonArray items = new JsonArray();
        items.add(ObservationType.stack(item, quantity));
        fields.add("items", items);
        send(type, fields);
    }

    private void send(ObservationType type, JsonObject fields)
    {
        Function<EvidenceAction, JsonObject> containers = action ->
        {
            JsonObject stack = ObservationType.stack(action == EvidenceAction.EQUIPMENT ? 1351 : 1521, 1);
            stack.addProperty("slot", 3);
            JsonArray items = new JsonArray();
            items.add(stack);
            JsonObject snapshot = new JsonObject();
            snapshot.addProperty("kind", action.key);
            snapshot.addProperty("status", "available");
            snapshot.add("items", items);
            return snapshot;
        };
        session.observe(42L, type, fields, (visibility, allowed, complete) ->
        {
            line("screenshot requested, chat=" + visibility + " allowed=" + allowed.getAsBoolean());
            complete.accept(PNG);
        }, containers);
    }

    // Advances the clock, pumps once and records whatever was posted.
    private void step(String name, int seconds) throws Exception
    {
        line("--- " + name);
        nanos.addAndGet(Duration.ofSeconds(seconds).toNanos());
        session.pump();
        await(() -> http.dispatcher().runningCallsCount() == 0);
        for (Post post = posts.poll(); post != null; post = posts.poll())
        {
            line(post.method + " body " + post.wire);
            post.screenshots.forEach((id, png) -> line("part " + id + " " + png.length + " bytes " + Wire.digest(png)));
        }
    }

    private void connect() throws Exception
    {
        await(() -> session.view().connection.endsWith("connected"));
    }

    // Lets everything queued reach the socket and be acknowledged.
    private void exchange(Socket socket, String name) throws Exception
    {
        nanos.addAndGet(Duration.ofSeconds(6).toNanos());
        await(() -> session.view().queueDepth == 0);
        flush(socket, name);
    }

    private void flush(Socket socket, String name)
    {
        line("--- " + name);
        for (String body = socket.bodies.poll(); body != null; body = socket.bodies.poll())
        {
            line("WS body " + body);
        }
    }

    private void await(BooleanSupplier ready) throws InterruptedException
    {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (true)
        {
            // Checking and pumping together stops a socket that just opened from sending before the test sees it.
            synchronized (session)
            {
                if (ready.getAsBoolean())
                {
                    return;
                }
                assertTrue("Timed out: " + session.view().status + session.view().connection, System.nanoTime() < deadline);
                session.pump();
            }
            Thread.sleep(10);
        }
    }

    // Everything StreamRS keeps on disk, with the encoded values opened up.
    private void state(String name) throws IOException
    {
        line("=== state " + name);
        Properties saved = new Properties();
        try (var input = Files.newInputStream(directory.resolve("streamrs-consent.properties")))
        {
            saved.load(input);
        }
        for (String key : new TreeMap<>(saved).keySet().stream().map(Object::toString).collect(Collectors.toList()))
        {
            String value = saved.getProperty(key);
            if (key.equals("config"))
            {
                value = new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
            }
            else if (key.startsWith("queue."))
            {
                value = queue(Wire.object(Base64.getDecoder().decode(value)));
            }
            else if (key.startsWith("approval."))
            {
                value = sortContainers(value);
            }
            line(key + " = " + value);
        }
        try (var files = Files.list(directory.resolve("streamrs-delivery")))
        {
            List<Path> entries = files.filter(path -> !path.getFileName().toString().equals("writer.lock"))
                .sorted(Comparator.comparingInt(path ->
                    transcript.indexOf(path.getFileName().toString().replace(".png", ""))))
                .collect(Collectors.toList());
            for (Path path : entries)
            {
                line("file " + path.getFileName() + " " + Wire.digest(Files.readAllBytes(path)));
            }
        }
    }

    // The last field lists container evidence from an unordered set, so its order differs between JVMs.
    private static String sortContainers(String approval)
    {
        int last = approval.lastIndexOf(' ') + 1;
        return approval.substring(0, last)
            + java.util.Arrays.stream(approval.substring(last).split(",")).sorted().collect(Collectors.joining(","));
    }

    // Record checksums cover random IDs, so check each one here and replace it with the verdict.
    private static String queue(JsonObject partition)
    {
        for (JsonElement element : partition.getAsJsonArray("records"))
        {
            JsonObject entry = element.getAsJsonObject();
            String digest = entry.remove("digest").getAsString();
            entry.addProperty("digest",
                digest.equals(Wire.digest(Wire.bytes(entry.toString()))) ? "<valid>" : "<invalid>");
        }
        return partition.toString();
    }

    private void line(String text)
    {
        synchronized (transcript)
        {
            transcript.append(text).append('\n');
        }
    }

    private void finish(String name, String binding) throws IOException
    {
        state("final");
        session.suspend();
        http.dispatcher().executorService().shutdownNow();

        String text = transcript.toString().replace("\"pluginVersion\":\"" + pluginVersion() + "\"",
            "\"pluginVersion\":\"<version>\"");
        if (!binding.isEmpty())
        {
            // The WebSocket server takes any free port, which also changes the delivery binding.
            text = text.replace(binding, "<binding>").replaceAll("ws://127\\.0\\.0\\.1:[0-9]+", "ws://127.0.0.1:<port>");
        }
        Map<String, String> ids = new LinkedHashMap<>();
        text = UUIDS.matcher(text).replaceAll(match ->
            ids.computeIfAbsent(match.group(), ignored -> "<uuid-" + (ids.size() + 1) + ">"));

        Path golden = Path.of("src", "test", "resources", "golden", name + ".txt");
        if (Boolean.getBoolean("streamrs.golden.update"))
        {
            Files.createDirectories(golden.getParent());
            Files.writeString(golden, text);
        }
        // Kept for diffing when the comparison fails.
        Path actual = Path.of("build", "golden-actual", name + ".txt");
        Files.createDirectories(actual.getParent());
        Files.writeString(actual, text);
        assertEquals(Files.readString(golden).replace("\r\n", "\n"), text);
    }

    private static String pluginVersion() throws IOException
    {
        Properties release = new Properties();
        try (var input = GoldenSessionTest.class.getResourceAsStream("/io/streamrs/release.properties"))
        {
            release.load(input);
        }
        return release.getProperty("version");
    }

    private static String fixture(String name) throws IOException
    {
        return Files.readString(Path.of("fixtures", name));
    }

    private static java.util.function.UnaryOperator<String> replacement(String config)
    {
        return body -> body.substring(0, body.length() - 1) + ",\"replacementConfig\":" + config + "}";
    }

    private static String liveConfig(String upload, String nonce)
    {
        return ("{'schemaVersion':2,'catalogVersion':2,'eventId':'live','configNonce':'" + nonce + "',"
            + "'uploadUrl':'" + upload + "',"
            + "'offeredCategories':['game_messages','activity_loot','varbits','varplayers','combat','equipment'],"
            + "'rules':["
            + "{'id':'willow','event':'game_message','where':[{'field':'text','op':'eq','value':'You get some willow logs.'}],"
            + "'output':[{'field':'message_type','path':['type']}]},"
            + "{'id':'willow-count','event':'game_message','where':[{'field':'text','op':'eq','value':'You get some willow logs.'}],"
            + "'callback':{'type':'Count','windowSeconds':60}},"
            + "{'id':'chest','event':'activity_loot','where':[{'field':'source','op':'eq','value':'barrows'}],"
            + "'output':[{'field':'source','path':['source']},{'field':'items','path':['items']}]},"
            + "{'id':'varbit','event':'varbit_changed','where':[{'field':'varbit_id','op':'eq','value':4104}],"
            + "'output':[{'field':'value','path':['value']}]},"
            + "{'id':'varp','event':'varplayer_changed','where':[{'field':'varplayer_id','op':'eq','value':173}],"
            + "'output':[{'field':'value','path':['value']}]},"
            + "{'id':'geared-hit','event':'npc_hit','where':[{'field':'npc_id','op':'eq','value':2793},"
            + "{'field':'is_mine','op':'eq','value':true},{'field':'amount','op':'gt','value':0}],"
            + "'output':[],'evidence':['equipment']}]}").replace('\'', '"');
    }

    // Records each submission and acknowledges it, unless told to drop one.
    private static final class Socket implements LoopbackServer.Handler
    {
        private final SubmissionRecorder recorder = new SubmissionRecorder(Path.of("build", "golden-screenshots"));
        private final BlockingQueue<String> bodies = new LinkedBlockingQueue<>();
        private final AtomicBoolean drop = new AtomicBoolean();
        private volatile LoopbackServer.Connection connection;

        @Override
        public LoopbackServer.Response request(LoopbackServer.Request request)
        {
            return null;
        }

        @Override
        public int upgrade(LoopbackServer.Request request)
        {
            return 101;
        }

        @Override
        public byte[] message(LoopbackServer.Connection source, byte[] text) throws IOException
        {
            connection = source;
            bodies.add(new String(text, StandardCharsets.UTF_8));
            byte[] reply = Wire.bytes(recorder.record("application/json", text).acknowledgment.toString());
            return drop.getAndSet(false) ? null : reply;
        }

        @Override
        public void closed(LoopbackServer.Connection source)
        {
        }
    }
}
