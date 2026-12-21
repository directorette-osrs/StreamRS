package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/** Offline entry point for config authors. Never opens a connection or loads the client. */
public final class ConfigCheck
{
    private ConfigCheck()
    {
    }

    public static void main(String[] args) throws IOException
    {
        Path path = Path.of(args[1]);
        Wire.require(Files.size(path) <= EventConfig.MAX_CONFIG_BYTES, "Config exceeds 64 KiB");
        byte[] bytes = Files.readAllBytes(path);
        EventConfig config;
        if (args[0].equals("loopback"))
        {
            config = EventConfig.parse(bytes, FixtureEndpoint::parse, true);
            Wire.require(Wire.isLoopback(config.uploadUrl), "Loopback checks require a loopback destination");
        }
        else
        {
            config = EventConfig.parse(bytes);
        }
        System.out.printf("StreamRS config compiled (%s, catalog %d, %d bytes)%n",
            args[0], config.catalogVersion, bytes.length);
        if (args.length == 3)
        {
            int passed = replay(config, Wire.object(Files.readAllBytes(Path.of(args[2]))));
            System.out.println("StreamRS cases passed: " + passed);
        }
    }

    static int replay(EventConfig config, JsonObject suite)
    {
        Wire.keys(suite, Set.of("cases"), Set.of());
        JsonArray cases = Wire.array(suite.get("cases"), 1, Integer.MAX_VALUE);
        for (int i = 0; i < cases.size(); i++)
        {
            try
            {
                JsonObject sample = Wire.object(cases.get(i));
                Wire.keys(sample, Set.of("event", "fields", "outputs"), Set.of("contributions"));
                ObservationType type = ObservationType.lookup(Wire.field(sample.get("event")), true);
                JsonObject fields = sampleFields(type, Wire.object(sample.get("fields")));
                EventConfig.Match match = config.evaluate(type, fields);
                check("outputs", Wire.object(sample.get("outputs")), match.outputs);
                JsonObject contributions = new JsonObject();
                for (EventConfig.AggregateContribution part : match.aggregates)
                {
                    JsonObject entry = new JsonObject();
                    entry.addProperty("callback", part.kind.name().toLowerCase(Locale.ROOT));
                    entry.addProperty("windowSeconds", part.windowSeconds);
                    if (part.value != null)
                    {
                        entry.add("value", part.value);
                    }
                    contributions.add(part.ruleId, entry);
                }
                check("contributions", sample.has("contributions")
                    ? Wire.object(sample.get("contributions")) : new JsonObject(), contributions);
            }
            catch (IllegalArgumentException e)
            {
                throw new IllegalArgumentException("Case " + (i + 1) + ": " + e.getMessage(), e);
            }
        }
        return cases.size();
    }

    private static void check(String key, JsonObject expected, JsonObject actual)
    {
        Wire.require(expected.equals(actual), "Unexpected " + key + " (actual " + actual + ")");
    }

    // Require adapter-shaped inputs. Missing mandatory fields could otherwise make negative cases pass.
    private static JsonObject sampleFields(ObservationType type, JsonObject fields)
    {
        if (type == ObservationType.GAME_MESSAGE)
        {
            Wire.keys(fields, Set.of("message_type", "text"), Set.of());
            JsonObject message = EventConfig.gameMessage(Wire.string(fields.get("message_type"), 32),
                Wire.string(fields.get("text"), 2048));
            Wire.require(message != null, "Invalid game message sample");
            return message;
        }
        for (String field : type.maxFields.keySet())
        {
            Wire.require(fields.has(field) || field.equals("world_view_id"), "Missing sample field " + field);
        }
        for (var entry : fields.entrySet())
        {
            JsonElement example = type.maxFields.get(entry.getKey());
            Wire.require(example != null, "Unknown sample field");
            JsonElement value = entry.getValue();
            if (example.isJsonArray())
            {
                for (JsonElement item : Wire.array(value, 1, ObservationType.MAX_LOOT_STACKS))
                {
                    JsonObject stack = Wire.object(item);
                    Wire.keys(stack, Set.of("itemId", "quantity"), Set.of());
                    Wire.integer(stack.get("itemId"), 1, Integer.MAX_VALUE);
                    Wire.integer(stack.get("quantity"), 1, Integer.MAX_VALUE);
                }
            }
            else if (example.getAsJsonPrimitive().isBoolean())
            {
                Wire.require(value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean(), "Expected boolean");
            }
            else if (example.getAsJsonPrimitive().isNumber())
            {
                Wire.integer(value, Integer.MIN_VALUE, Integer.MAX_VALUE);
            }
            else
            {
                Wire.string(value, 256);
            }
        }
        return fields;
    }
}
