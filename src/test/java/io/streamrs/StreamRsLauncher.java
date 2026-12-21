package io.streamrs;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.runelite.client.RuneLite;
import net.runelite.client.externalplugins.ExternalPluginManager;
import okhttp3.OkHttpClient;

public final class StreamRsLauncher
{
    private StreamRsLauncher()
    {
    }

    public static void main(String[] args) throws Exception
    {
        String fixture = System.getProperty("streamrs.fixture.configUrl");
        if (fixture != null && !java.util.Arrays.asList(args).contains("--help"))
        {
            URI configUrl = FixtureEndpoint.parse(fixture);
            Wire.require("http".equals(configUrl.getScheme()), "The config fixture requires a loopback HTTP URL");
            installFixture(configUrl);
        }
        ExternalPluginManager.loadBuiltin(StreamRsPlugin.class);
        RuneLite.main(args);
    }

    private static void installFixture(URI configUrl) throws Exception
    {
        String savedDirectory = System.getProperty("streamrs.fixture.state");
        Path directory = savedDirectory == null ? Files.createTempDirectory("streamrs-fixture-") : Path.of(savedDirectory);
        LocalState state = new LocalState(directory);
        if (!configUrl.toString().equals(state.eventUrl()))
        {
            state.setEventUrl(configUrl.toString());
        }
        StreamSession session = StreamSession.scheduled(state,
            StreamSession.httpClient(new OkHttpClient.Builder()).build(), FixtureEndpoint::parse,
            message -> System.out.println("StreamRS " + message));
        ScheduledExecutorService approver = Executors.newSingleThreadScheduledExecutor(task ->
        {
            Thread thread = new Thread(task, "streamrs-fixture-approval");
            thread.setDaemon(true);
            return thread;
        });
        approver.scheduleWithFixedDelay(
            () -> FixtureApproval.apply(session, state, configUrl, Instant.now()), 0, 200, TimeUnit.MILLISECONDS);
        StreamRsPlugin.sessions = http -> session;
        System.out.println("StreamRS using the fixture server at " + configUrl);
        System.out.println("StreamRS enable the plugin and sign into OSRS. Review sharing to authorize new evidence.");
    }
}
