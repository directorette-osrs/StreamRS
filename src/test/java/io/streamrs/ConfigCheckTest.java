package io.streamrs;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ConfigCheckTest
{
    private static final Path ASSETS = Path.of("skills", "config-creator", "assets");

    @Test
    public void workedExampleMatchesAndRejectsNearMisses() throws IOException
    {
        EventConfig config = EventConfig.parse(Files.readAllBytes(ASSETS.resolve("example.json")));
        JsonObject suite = Wire.object(Files.readAllBytes(ASSETS.resolve("cases.json")));
        assertEquals(8, ConfigCheck.replay(config, suite));
    }

    @Test
    public void missingOutputsAndUnexpectedAggregateContributionsFail() throws IOException
    {
        EventConfig config = EventConfig.parse(Files.readAllBytes(ASSETS.resolve("example.json")));
        JsonObject suite = Wire.object(Files.readAllBytes(ASSETS.resolve("cases.json")));
        JsonObject first = suite.getAsJsonArray("cases").get(0).getAsJsonObject();
        JsonObject outputs = first.getAsJsonObject("outputs");
        first.add("outputs", new JsonObject());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ConfigCheck.replay(config, suite))
            .getMessage().contains("Case 1: Unexpected outputs"));
        first.add("outputs", outputs);
        JsonObject xp = suite.getAsJsonArray("cases").get(2).getAsJsonObject();
        xp.remove("contributions");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ConfigCheck.replay(config, suite))
            .getMessage().contains("Case 3: Unexpected contributions"));
    }

    @Test
    public void malformedSamplesCannotPassAsMisses() throws IOException
    {
        EventConfig config = EventConfig.parse(Files.readAllBytes(ASSETS.resolve("example.json")));
        JsonObject suite = Wire.object(Files.readAllBytes(ASSETS.resolve("cases.json")));
        JsonObject miss = suite.getAsJsonArray("cases").get(3).getAsJsonObject();
        miss.getAsJsonObject("fields").remove("skill");
        assertThrows(IllegalArgumentException.class, () -> ConfigCheck.replay(config, suite));
    }

    @Test
    public void loopbackIsOptInAndCanMatchBothImmediateAndCount() throws IOException
    {
        String fixture = "fixtures/live.json";
        assertThrows(IllegalArgumentException.class,
            () -> ConfigCheck.main(new String[]{"production", fixture}));
        ConfigCheck.main(new String[]{"loopback", fixture});
        EventConfig config = EventConfig.parse(Files.readAllBytes(Path.of(fixture)), FixtureEndpoint::parse, true);
        String sample = "{\"cases\":[{\"event\":\"game_message\","
            + "\"fields\":{\"message_type\":\"SPAM\",\"text\":\"You get some willow logs.\"},"
            + "\"outputs\":{\"willow\":{\"type\":\"SPAM\"}},"
            + "\"contributions\":{\"willow-count\":{\"callback\":\"count\",\"windowSeconds\":60}}}]}";
        assertEquals(1, ConfigCheck.replay(config, Wire.object(Wire.bytes(sample))));
    }
}
