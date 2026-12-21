package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

import static org.junit.Assert.*;

public class CatalogTest
{
    @Test
    public void publishedOperatorsAndProjectionsCompileOverHttps() throws Exception
    {
        JsonObject catalog = Wire.object(Files.readAllBytes(Path.of("design", "catalog-v2.json")));
        JsonObject events = catalog.getAsJsonObject("events");
        assertEquals(ObservationType.values().length, events.size());
        for (ObservationType type : ObservationType.values())
        {
            JsonObject event = events.getAsJsonObject(type.key);
            assertEquals(type.category, event.get("category").getAsString());
            Set<String> outputs = new HashSet<>(event.getAsJsonObject("fields").keySet());
            if (event.has("filterOnly"))
            {
                event.getAsJsonArray("filterOnly").forEach(field -> outputs.remove(field.getAsString()));
            }
            assertEquals(type.maxFields.keySet(), outputs);
            for (var entry : event.getAsJsonObject("fields").entrySet())
            {
                String field = entry.getKey();
                String kind = entry.getValue().getAsString();
                JsonArray operators = catalog.getAsJsonObject("operators").getAsJsonArray(kind);
                for (JsonElement op : operators)
                {
                    String value = kind.equals("boolean") ? "true" : kind.equals("integer") ? "1" : "\"SPAM\"";
                    String prerequisite = type == ObservationType.GAME_MESSAGE
                        ? "{\"field\":\"text\",\"op\":\"matches\",\"value\":\"(1)(oak)\","
                            + "\"captures\":{\"quantity\":1,\"item_kind\":2}},"
                        : "";
                    String rule = "{\"id\":\"check\",\"event\":\"" + type.key + "\",\"where\":[" + prerequisite
                        + "{\"field\":\"" + field + "\",\"op\":" + op + ",\"value\":" + value + "}],\"output\":[";
                    for (String output : outputs)
                    {
                        String config = "{\"schemaVersion\":1,\"catalogVersion\":2,\"eventId\":\"test\","
                            + "\"configNonce\":\"n\",\"uploadUrl\":\"https://event.example/upload\","
                            + "\"offeredCategories\":[\"" + type.category + "\"],\"rules\":[" + rule
                            + "{\"field\":\"" + output + "\",\"path\":[\"value\"]}]}]}";
                        assertTrue(EventConfig.parse(Wire.bytes(config)).requests(type));
                    }
                }
            }
        }
    }

    @Test
    public void activityAllowlistRequiresCatalogTwoAndPositiveIntegerIds() throws Exception
    {
        String fixture = Files.readString(Path.of("fixtures", "barrows.json"))
            .replace("http://127.0.0.1:8765", "https://event.example");
        assertTrue(EventConfig.parse(Wire.bytes(fixture)).requests(ObservationType.ACTIVITY_LOOT));
        for (String invalid : new String[]{"[]", "[0]", "[-1]", "[\"4708\"]", "4708", "[" + "1,".repeat(64) + "1]"})
        {
            String rule = fixture.replace("[4708, 4710, 4712, 4714]", invalid);
            assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(rule)));
        }
        String legacy = fixture.replace("\"catalogVersion\": 2", "\"catalogVersion\": 1");
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(legacy)));
    }

    @Test
    public void remoteEvidenceAndUnboundCapturesAreRejected() throws Exception
    {
        String fixture = Files.readString(Path.of("fixtures", "fishing-loot.json"))
            .replace("http://127.0.0.1:8765", "https://event.example");
        JsonObject root = Wire.object(Wire.bytes(fixture));
        JsonObject rule = root.getAsJsonArray("rules").get(1).getAsJsonObject();
        JsonObject pattern = rule.getAsJsonArray("where").get(1).getAsJsonObject();
        pattern.remove("captures");
        rule.add("output", new JsonArray());
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(root.toString())));
        JsonObject plan = Wire.object(Wire.bytes(fixture));
        plan.getAsJsonArray("offeredCategories").add("screenshots");
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(plan.toString())));
    }
}
