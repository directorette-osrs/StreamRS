package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.Test;

import static org.junit.Assert.*;

public class RuleLimitsTest
{
    private static final List<ObservationType> NPC_EVENTS = List.of(ObservationType.NPC_HIT,
        ObservationType.ACTOR_DEATH, ObservationType.NPC_GROUND_LOOT, ObservationType.SERVER_NPC_LOOT);

    @Test
    public void limitsTotalAcrossEventTypesAndEvaluatesOnlyMatchingType() throws Exception
    {
        JsonArray rules = new JsonArray();
        for (int i = 0; i < 16; i++)
        {
            for (ObservationType type : NPC_EVENTS)
            {
                rules.add(rule(type, i, "npc_id", "\"output\":[]"));
            }
        }
        EventConfig config = parse(rules);
        JsonObject fields = Wire.object(Wire.bytes("{\"npc_id\":1}"));
        for (ObservationType type : NPC_EVENTS)
        {
            JsonObject outputs = config.evaluate(type, fields).outputs;
            assertEquals(16, outputs.size());
            for (int i = 0; i < 16; i++)
            {
                assertTrue(outputs.has(type.key + i));
            }
        }

        rules.add(rule(ObservationType.SKILL_XP, 0, "xp_delta", "\"output\":[]"));
        assertThrows(IllegalArgumentException.class, () -> parse(rules));
        rules.remove(0);
        assertTrue(parse(rules).requests(ObservationType.SKILL_XP));
    }

    @Test
    public void webhooksAndAggregatesShareOneEventLimit() throws Exception
    {
        JsonArray rules = new JsonArray();
        for (int i = 0; i < 16; i++)
        {
            rules.add(rule(ObservationType.NPC_HIT, i, "npc_id", "\"output\":[]"));
        }
        rules.add(rule(ObservationType.NPC_HIT, 16, "npc_id", "\"callback\":{\"type\":\"Count\",\"windowSeconds\":60}"));
        assertThrows(IllegalArgumentException.class, () -> parse(rules));
        rules.remove(0);
        EventConfig.Match match = parse(rules).evaluate(ObservationType.NPC_HIT, Wire.object(Wire.bytes("{\"npc_id\":1}")));
        assertEquals(15, match.outputs.size());
        assertEquals(1, match.aggregates.size());
    }

    @Test
    public void acceptsOutputsLargerThanFormerByteLimits() throws Exception
    {
        JsonArray projections = new JsonArray();
        for (int i = 0; i < 16; i++)
        {
            JsonObject projection = new JsonObject();
            projection.addProperty("field", "npc_id");
            JsonArray path = new JsonArray();
            path.add(String.format("field%027d", i));
            path.add("section1234567890123456789012345");
            path.add("section1234567890123456789012346");
            path.add("section1234567890123456789012347");
            projection.add("path", path);
            projections.add(projection);
        }
        JsonArray rules = new JsonArray();
        for (int i = 0; i < 16; i++)
        {
            rules.add(rule(ObservationType.NPC_HIT, i, "npc_id", "\"output\":" + projections));
        }

        JsonObject outputs = parse(rules).evaluate(ObservationType.NPC_HIT,
            Wire.object(Wire.bytes("{\"npc_id\":1}"))).outputs;
        assertTrue(Wire.bytes(outputs.getAsJsonObject("npc_hit0").toString()).length > 2048);
        assertTrue(Wire.bytes(outputs.toString()).length > 8192);
    }

    @Test
    public void distinctWindowsStayBoundedAtFullRuleCapacity() throws Exception
    {
        JsonArray rules = new JsonArray();
        for (ObservationType type : NPC_EVENTS)
        {
            for (int i = 0; i < 16; i++)
            {
                rules.add(rule(type, i, "npc_id",
                    "\"callback\":{\"type\":\"Distinct\",\"windowSeconds\":60,\"field\":\"npc_id\"}"));
            }
        }
        EventConfig config = parse(rules);
        ReportingAggregates aggregates = new ReportingAggregates();
        for (int id = 1; id <= 65; id++)
        {
            JsonObject fields = new JsonObject();
            fields.addProperty("npc_id", id);
            for (ObservationType type : NPC_EVENTS)
            {
                aggregates.add(type, config.evaluate(type, fields).aggregates, Instant.EPOCH);
            }
        }
        LocalState.Approval approval = new LocalState.Approval(UUID.randomUUID(), Instant.EPOCH.plusSeconds(600),
            Map.of("combat", true, "loot", true), 1, UUID.randomUUID());
        List<JsonObject> summaries = new ArrayList<>();
        aggregates.finish(Instant.EPOCH.plusSeconds(60), config.nonce, approval, summaries::add);
        assertEquals(64, summaries.size());
        for (JsonObject summary : summaries)
        {
            assertEquals(64, summary.getAsJsonArray("value").size());
            assertTrue(summary.get("truncated").getAsBoolean());
        }
    }

    private static JsonObject rule(ObservationType type, int index, String field, String report) throws IOException
    {
        return Wire.object(Wire.bytes("{\"id\":\"" + type.key + index + "\",\"event\":\"" + type.key
            + "\",\"where\":[{\"field\":\"" + field + "\",\"op\":\"gt\",\"value\":0}]," + report + "}"));
    }

    private static EventConfig parse(JsonArray rules) throws IOException
    {
        return EventConfig.parse(Wire.bytes("{\"schemaVersion\":1,\"catalogVersion\":2,\"eventId\":\"limits\","
            + "\"configNonce\":\"n\",\"uploadUrl\":\"https://event.example/upload\","
            + "\"offeredCategories\":[\"combat\",\"loot\",\"xp\"],\"rules\":" + rules + "}"));
    }
}
