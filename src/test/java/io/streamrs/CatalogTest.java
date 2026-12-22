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
    public void unboundCapturesAreRejected() throws Exception
    {
        String fixture = Files.readString(Path.of("fixtures", "fishing-loot.json"))
            .replace("http://127.0.0.1:8765", "https://event.example");
        JsonObject root = Wire.object(Wire.bytes(fixture));
        JsonObject rule = root.getAsJsonArray("rules").get(1).getAsJsonObject();
        JsonObject pattern = rule.getAsJsonArray("where").get(1).getAsJsonObject();
        pattern.remove("captures");
        rule.add("output", new JsonArray());
        assertThrows(IllegalArgumentException.class, () -> EventConfig.parse(Wire.bytes(root.toString())));
    }

    @Test
    public void listFilterAppliesToEveryIdFieldAndIsAnded() throws Exception
    {
        for (ObservationType type : ObservationType.values())
        {
            for (String field : new String[]{"npc_id", "varbit_id", "varplayer_id", "from_region_id", "to_region_id",
                "item_id"})
            {
                if (!type.maxFields.has(field))
                {
                    continue;
                }
                JsonObject hit = Wire.object(Wire.bytes("{\"" + field + "\":7}"));
                JsonObject miss = Wire.object(Wire.bytes("{\"" + field + "\":9}"));
                EventConfig config = listConfig(type, "{\"field\":\"" + field + "\",\"op\":\"in\",\"value\":[5,7]}");
                assertEquals(type.key + field, 1, config.evaluate(type, hit).outputs.size());
                assertEquals(type.key + field, 0, config.evaluate(type, miss).outputs.size());
                assertEquals(type.key + field, 0, config.evaluate(type, Wire.object(Wire.bytes("{}"))).outputs.size());
            }
        }
        // The list is ANDed with other filters.
        EventConfig anded = listConfig(ObservationType.NPC_HIT, "{\"field\":\"npc_id\",\"op\":\"in\",\"value\":[5,7]},"
            + "{\"field\":\"amount\",\"op\":\"gt\",\"value\":3}");
        assertEquals(0, anded.evaluate(ObservationType.NPC_HIT, Wire.object(Wire.bytes("{\"npc_id\":7,\"amount\":1}"))).outputs.size());
        assertEquals(1, anded.evaluate(ObservationType.NPC_HIT, Wire.object(Wire.bytes("{\"npc_id\":7,\"amount\":4}"))).outputs.size());
        for (String invalid : new String[]{"[]", "[0]", "[\"7\"]", "7", "[" + "1,".repeat(64) + "1]"})
        {
            assertThrows(IllegalArgumentException.class,
                () -> listConfig(ObservationType.NPC_HIT, "{\"field\":\"npc_id\",\"op\":\"in\",\"value\":" + invalid + "}"));
        }
        for (String other : new String[]{"amount", "is_mine", "tick"})
        {
            assertThrows(IllegalArgumentException.class,
                () -> listConfig(ObservationType.NPC_HIT, "{\"field\":\"" + other + "\",\"op\":\"in\",\"value\":[1]}"));
        }
    }

    @Test
    public void listFilterOnLootMatchesOneStack() throws Exception
    {
        String jars = "{\"field\":\"item_id\",\"op\":\"in\",\"value\":[12007,12885]},"
            + "{\"field\":\"quantity\",\"op\":\"gte\",\"value\":2}";
        for (ObservationType type : new ObservationType[]{ObservationType.NPC_GROUND_LOOT,
            ObservationType.SERVER_NPC_LOOT, ObservationType.ACTIVITY_LOOT})
        {
            EventConfig config = listConfig(type, jars);
            assertEquals(1, config.evaluate(type, loot(12885, 2)).outputs.size());
            assertEquals(0, config.evaluate(type, loot(12885, 1)).outputs.size());
            assertEquals(0, config.evaluate(type, loot(995, 5)).outputs.size());
            // Item and quantity filters match different stacks, so the rule misses.
            assertEquals(0, config.evaluate(type, loot(12885, 1, 995, 5)).outputs.size());
            assertEquals(1, config.evaluate(type, loot(995, 5, 12007, 3)).outputs.size());
        }
        assertThrows(IllegalArgumentException.class, () -> listConfig(ObservationType.NPC_GROUND_LOOT,
            "{\"field\":\"quantity\",\"op\":\"in\",\"value\":[1]}"));
    }

    private static JsonObject loot(int... idsAndQuantities) throws Exception
    {
        JsonArray items = new JsonArray();
        for (int i = 0; i < idsAndQuantities.length; i += 2)
        {
            items.add(ObservationType.stack(idsAndQuantities[i], idsAndQuantities[i + 1]));
        }
        JsonObject fields = new JsonObject();
        fields.add("items", items);
        return fields;
    }

    private static EventConfig listConfig(ObservationType type, String where) throws Exception
    {
        return EventConfig.parse(Wire.bytes("{\"schemaVersion\":1,\"catalogVersion\":2,\"eventId\":\"test\","
            + "\"configNonce\":\"n\",\"uploadUrl\":\"https://event.example/upload\",\"offeredCategories\":[\""
            + type.category + "\"],\"rules\":[{\"id\":\"r\",\"event\":\"" + type.key + "\",\"where\":[" + where
            + "],\"output\":[]}]}"));
    }
}
