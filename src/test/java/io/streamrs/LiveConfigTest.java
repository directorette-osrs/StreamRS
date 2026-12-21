package io.streamrs;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

import static org.junit.Assert.*;

public class LiveConfigTest
{
    @Test
    public void transportIsVersionedAndSeparateFromConfigFetch() throws Exception
    {
        String local = Files.readString(Path.of("fixtures/live.json"));
        String production = local.replace("ws://127.0.0.1:8765/live", "wss://Example.org:443/live?team=1");
        assertEquals("wss://example.org/live?team=1", EventConfig.parse(Wire.bytes(production)).uploadUrl.toString());
        assertThrows(IllegalArgumentException.class, () -> Wire.endpoint("wss://example.org/config"));
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(local)));
        assertThrows(IllegalArgumentException.class, () ->
            EventConfig.parse(Wire.bytes(production.replace("\"schemaVersion\": 2", "\"schemaVersion\": 1"))));
        for (String target : new String[]{"https://example.org/", "ws://example.org/", "wss://user@example.org/",
            "wss://example.org/#secret", "wss://example.org/a/../b"})
        {
            assertThrows(IllegalArgumentException.class, () ->
                EventConfig.parse(Wire.bytes(production.replace("wss://Example.org:443/live?team=1", target))));
        }
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(
            Wire.bytes(local.replace("[\"game_messages\"]", "[\"game_messages\",\"screenshots\"]")), FixtureEndpoint::parse, true));
    }
}
