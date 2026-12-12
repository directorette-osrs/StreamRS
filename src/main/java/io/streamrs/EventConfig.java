package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.streamrs.ObservationType.EvidenceAction;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

final class EventConfig
{
    static final int MAX_CONFIG_BYTES = 64 * 1024;
    private static final Set<String> MESSAGE_TYPES = Set.of("GAMEMESSAGE", "SPAM");
    private static final Set<String> ITEMS = Set.of("oak", "willow", "teak", "maple", "mahogany",
        "yew", "magic", "arctic pine", "redwood", "juniper", "achey", "hollow");
    private static final Pattern ELIGIBLE_TEXT = Pattern.compile(
        "You get (?:some|an) (?:(?:oak|willow|teak|maple|mahogany|yew|magic|arctic pine|redwood|juniper|achey|hollow) )?logs?\\."
        + "|You've been awarded [0-9]{1,7} Anima-infused bark\\.");
    private static final Pattern MARKUP = Pattern.compile("</?(?:col|shad|u|str|trans)(?:=[0-9a-fA-F]+)?>|<img=[0-9]+>");
    private static final java.util.regex.Pattern WHITESPACE =
        java.util.regex.Pattern.compile("[\\p{javaWhitespace}\\p{Zs}]+");

    final String eventId;
    final String nonce;
    final URI uploadUrl;
    final String fingerprint;
    final Set<String> categories;
    final Set<String> containerEvidence;
    private final Map<ObservationType, List<Rule>> rules;

    private EventConfig(JsonObject source, String eventId, String nonce, URI uploadUrl, Set<String> categories,
        Map<ObservationType, List<Rule>> rules)
    {
        this.fingerprint = Wire.digest(Wire.bytes(Wire.canonical(source).toString()));
        this.eventId = eventId;
        this.nonce = nonce;
        this.uploadUrl = uploadUrl;
        this.categories = java.util.Collections.unmodifiableSet(new LinkedHashSet<>(categories));
        this.rules = Map.copyOf(rules);
        Set<String> containers = new LinkedHashSet<>();
        rules.values().forEach(list -> list.forEach(rule -> rule.actions.stream().filter(EvidenceAction::isContainer)
            .forEach(action -> containers.add(action.category))));
        this.containerEvidence = Set.copyOf(containers);
    }

    static EventConfig parse(byte[] bytes) throws IOException
    {
        return parse(bytes, Wire::endpoint, false);
    }

    static EventConfig parse(byte[] bytes, Function<String, URI> endpoint, boolean expandedCatalog) throws IOException
    {
        Wire.require(bytes.length <= MAX_CONFIG_BYTES, "Config exceeds 64 KiB");
        JsonObject root = Wire.object(bytes);
        Wire.keys(root, Set.of("schemaVersion", "catalogVersion", "eventId", "configNonce", "uploadUrl",
            "offeredCategories", "rules"), Set.of());
        Wire.integer(root.get("schemaVersion"), 1, 1);
        Wire.integer(root.get("catalogVersion"), 1, 1);
        String eventId = Wire.token(root.get("eventId"));
        String nonce = Wire.token(root.get("configNonce"));
        URI uploadUrl = endpoint.apply(Wire.string(root.get("uploadUrl"), 2048));
        boolean fixtureScreenshots = expandedCatalog
            && ("127.0.0.1".equals(uploadUrl.getHost()) || "[::1]".equals(uploadUrl.getHost()));
        Set<String> supportedCategories = ObservationType.categories(expandedCatalog);
        Set<String> categories = new LinkedHashSet<>();
        for (JsonElement entry : Wire.array(root.get("offeredCategories"), 1, supportedCategories.size()))
        {
            String category = Wire.field(entry);
            Wire.require(supportedCategories.contains(category) && categories.add(category),
                "Unsupported or repeated sharing category");
            Wire.require(fixtureScreenshots || !category.equals(ObservationType.SCREENSHOTS),
                "Screenshots require the loopback development receiver");
        }

        Map<ObservationType, List<Rule>> rules = new EnumMap<>(ObservationType.class);
        Map<ObservationType, JsonObject> maximumOutputs = new EnumMap<>(ObservationType.class);
        Set<String> ruleIds = new LinkedHashSet<>();
        for (JsonElement element : Wire.array(root.get("rules"), 0, 16))
        {
            JsonObject object = Wire.object(element);
            ObservationType type = ObservationType.lookup(Wire.field(object.get("event")), expandedCatalog);
            Wire.require(categories.contains(type.category), "Rule category must be offered");
            Rule rule = compile(type, object, categories, fixtureScreenshots);
            Wire.require(ruleIds.add(rule.id), "Duplicate rule ID");
            JsonObject maximumProjection = rule.project(type.maxFields);
            Wire.require(Wire.bytes(maximumProjection.toString()).length <= 2048, "Rule output exceeds 2 KiB");
            maximumOutputs.computeIfAbsent(type, key -> new JsonObject()).add(rule.id, maximumProjection);
            rules.computeIfAbsent(type, key -> new ArrayList<>()).add(rule);
        }
        maximumOutputs.values().forEach(output -> Wire.require(Wire.bytes(output.toString()).length <= 8192,
            "Combined outputs exceed 8 KiB"));
        rules.replaceAll((type, list) -> List.copyOf(list));
        return new EventConfig(root, eventId, nonce, uploadUrl, categories, rules);
    }

    private static Rule compile(ObservationType type, JsonObject object, Set<String> categories, boolean fixtureEvidence)
    {
        Wire.keys(object, Set.of("id", "event", "where", "output"), Set.of("evidence"));
        String id = Wire.token(object.get("id"));
        Set<EvidenceAction> actions = EnumSet.noneOf(EvidenceAction.class);
        if (object.has("evidence"))
        {
            for (JsonElement value : Wire.array(object.get("evidence"), 0, EvidenceAction.values().length))
            {
                EvidenceAction action = EvidenceAction.lookup(Wire.field(value));
                Wire.require(fixtureEvidence && categories.contains(action.category) && actions.add(action),
                    "Unsupported or repeated evidence action");
            }
            Wire.require(!actions.contains(EvidenceAction.WATERMARK) || actions.contains(EvidenceAction.SCREENSHOT),
                "Watermark requires a screenshot on the same rule");
        }
        List<Condition> conditions = new ArrayList<>();
        Set<String> captured = new java.util.HashSet<>();
        boolean positiveTextMatch = false;
        boolean npcSelected = false;
        boolean localHit = false;
        boolean positiveAmount = false;
        boolean itemSelected = false;
        boolean previouslyAbsent = false;
        boolean nowPresent = false;
        for (JsonElement value : Wire.array(object.get("where"), 1, 8))
        {
            JsonObject clause = Wire.object(value);
            Wire.keys(clause, Set.of("field", "op", "value"), Set.of("captures"));
            String field = Wire.field(clause.get("field"));
            String op = Wire.string(clause.get("op"), 8);
            JsonPrimitive fieldType = type.filterField(field).getAsJsonPrimitive();
            if (op.equals("matches"))
            {
                String target = Wire.string(clause.get("value"), 256);
                Wire.require(type == ObservationType.GAME_MESSAGE && field.equals("text") && !target.isEmpty(),
                    "Regex requires a supported text field and a pattern");
                Pattern pattern;
                try
                {
                    pattern = Pattern.compile(target);
                    Wire.require(pattern.programSize() <= 4096, "Pattern is too complex");
                }
                catch (PatternSyntaxException e)
                {
                    throw new IllegalArgumentException("Invalid supported regex");
                }
                Map<String, Integer> captures = compileCaptures(clause, captured, pattern.groupCount());
                conditions.add(fields -> regexMatch(pattern.matcher(fields.get("text").getAsString()), captures, fields));
            }
            else
            {
                Wire.require(!clause.has("captures"), "Captures require a regex");
                JsonPrimitive target = comparisonTarget(field, fieldType, clause.get("value"));
                conditions.add(comparison(field, op, target));
                npcSelected |= field.equals("npc_id") && op.equals("eq") && target.getAsInt() > 0;
                itemSelected |= field.equals("item_id") && op.equals("eq") && target.getAsInt() > 0;
                localHit |= field.equals("is_mine") && op.equals("eq") && target.getAsBoolean();
                positiveAmount |= field.equals("amount") && impliesPositive(op, target.getAsInt());
                previouslyAbsent |= field.equals("count_before") && op.equals("eq") && target.getAsInt() == 0;
                nowPresent |= field.equals("count_after") && impliesPositive(op, target.getAsInt());
            }
            positiveTextMatch |= field.equals("text") && !op.equals("ne");
        }
        Wire.require(type != ObservationType.GAME_MESSAGE || positiveTextMatch,
            "Each game-message rule needs a positive text filter");
        for (EvidenceAction action : actions)
        {
            Wire.require(type.allows(action, npcSelected, localHit && positiveAmount, itemSelected,
                previouslyAbsent && nowPresent), "Evidence is unavailable for this event or predicate");
        }

        List<Projection> projections = new ArrayList<>();
        for (JsonElement value : Wire.array(object.get("output"), 0, 16))
        {
            JsonObject mapping = Wire.object(value);
            Wire.keys(mapping, Set.of("field", "path"), Set.of());
            String field = Wire.field(mapping.get("field"));
            Wire.require(type.maxFields.has(field) && (type != ObservationType.GAME_MESSAGE
                || field.equals("message_type") || captured.contains(field)), "Unsupported output field");
            List<String> path = new ArrayList<>();
            for (JsonElement key : Wire.array(mapping.get("path"), 1, 4))
            {
                path.add(Wire.field(key));
            }
            for (Projection existing : projections)
            {
                int length = Math.min(path.size(), existing.path.size());
                Wire.require(!path.subList(0, length).equals(existing.path.subList(0, length)), "Conflicting output paths");
            }
            projections.add(new Projection(field, List.copyOf(path)));
        }
        return new Rule(id, conditions, projections, actions);
    }

    private static boolean impliesPositive(String op, int value)
    {
        return op.equals("gt") && value >= 0 || (op.equals("gte") || op.equals("eq")) && value > 0;
    }

    private static JsonPrimitive comparisonTarget(String field, JsonPrimitive fieldType, JsonElement value)
    {
        if (fieldType.isNumber())
        {
            return new JsonPrimitive(Wire.integer(value, Integer.MIN_VALUE, Integer.MAX_VALUE));
        }
        if (fieldType.isBoolean())
        {
            Wire.require(value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean(), "Expected boolean");
            return value.getAsJsonPrimitive();
        }
        String target = Wire.string(value, 256);
        Wire.require(!field.equals("message_type") || MESSAGE_TYPES.contains(target), "Unsupported message type");
        return new JsonPrimitive(target);
    }

    private static Condition comparison(String field, String operation, JsonPrimitive target)
    {
        switch (operation)
        {
            case "eq": return fields -> target.equals(fields.get(field));
            case "ne": return fields -> fields.has(field) && !target.equals(fields.get(field));
            default:
                Wire.require(target.isNumber(), "Ordered comparisons require an integer field");
                int number = target.getAsInt();
                java.util.function.IntPredicate test;
                switch (operation)
                {
                    case "lt": test = actual -> actual < number; break;
                    case "lte": test = actual -> actual <= number; break;
                    case "gt": test = actual -> actual > number; break;
                    case "gte": test = actual -> actual >= number; break;
                    default: throw new IllegalArgumentException("Unsupported comparison");
                }
                return fields -> fields.has(field) && test.test(fields.get(field).getAsInt());
        }
    }

    private static Map<String, Integer> compileCaptures(JsonObject clause, Set<String> captured, int groups)
    {
        Map<String, Integer> captures = new LinkedHashMap<>();
        if (!clause.has("captures"))
        {
            return captures;
        }
        JsonObject values = Wire.object(clause.get("captures"));
        Wire.require(values.size() >= 1 && values.size() <= 4, "Unsupported capture count");
        for (var entry : values.entrySet())
        {
            String field = entry.getKey();
            Wire.require(Set.of("quantity", "item_kind").contains(field) && captured.add(field), "Unsupported or repeated capture");
            captures.put(field, Wire.integer(entry.getValue(), 1, Math.min(groups, 16)));
        }
        return captures;
    }

    private static boolean regexMatch(Matcher matcher, Map<String, Integer> captures, JsonObject fields)
    {
        if (!matcher.matches())
        {
            return false;
        }
        for (var capture : captures.entrySet())
        {
            String value = matcher.group(capture.getValue());
            if (value == null)
            {
                return false;
            }
            if (capture.getKey().equals("quantity"))
            {
                if (!value.matches("[1-9][0-9]{0,6}") || Integer.parseInt(value) > 1_000_000)
                {
                    return false;
                }
                fields.addProperty(capture.getKey(), Integer.parseInt(value));
            }
            else if (ITEMS.contains(value))
            {
                fields.addProperty(capture.getKey(), value);
            }
            else
            {
                return false;
            }
        }
        return true;
    }

    static JsonObject gameMessage(String type, String message)
    {
        if (type == null || !MESSAGE_TYPES.contains(type) || message == null || message.length() > 2048
            || Wire.bytes(message).length > 2048)
        {
            return null;
        }
        String text = WHITESPACE.matcher(MARKUP.matcher(message).replaceAll("")).replaceAll(" ").trim();
        if (Wire.bytes(text).length > 512 || !ELIGIBLE_TEXT.matches(text))
        {
            return null;
        }
        JsonObject fields = new JsonObject();
        fields.addProperty("message_type", type);
        fields.addProperty("text", text);
        return fields;
    }

    Match evaluate(ObservationType type, JsonObject fields)
    {
        JsonObject outputs = new JsonObject();
        Set<EvidenceAction> actions = EnumSet.noneOf(EvidenceAction.class);
        for (Rule rule : rules.getOrDefault(type, List.of()))
        {
            JsonObject ruleFields = type == ObservationType.GAME_MESSAGE ? fields.deepCopy() : fields;
            if (rule.conditions.stream().allMatch(condition -> condition.test(ruleFields)))
            {
                outputs.add(rule.id, rule.project(ruleFields));
                actions.addAll(rule.actions);
            }
        }
        return new Match(outputs, actions);
    }

    boolean requests(ObservationType event)
    {
        return rules.containsKey(event);
    }

    boolean requestsCategory(String category)
    {
        return rules.keySet().stream().anyMatch(type -> type.category.equals(category))
            || rules.values().stream().flatMap(List::stream).flatMap(rule -> rule.actions.stream())
                .anyMatch(action -> action.category.equals(category));
    }

    static final class Match
    {
        final JsonObject outputs;
        final Set<EvidenceAction> actions;

        private Match(JsonObject outputs, Set<EvidenceAction> actions)
        {
            this.outputs = outputs;
            this.actions = actions;
        }
    }

    private interface Condition
    {
        boolean test(JsonObject fields);
    }

    private static final class Projection
    {
        private final String field;
        private final List<String> path;

        private Projection(String field, List<String> path)
        {
            this.field = field;
            this.path = path;
        }
    }

    private static final class Rule
    {
        private final String id;
        private final List<Condition> conditions;
        private final List<Projection> projections;
        private final Set<EvidenceAction> actions;

        private Rule(String id, List<Condition> conditions, List<Projection> projections, Set<EvidenceAction> actions)
        {
            this.id = id;
            this.conditions = List.copyOf(conditions);
            this.projections = List.copyOf(projections);
            this.actions = Set.copyOf(actions);
        }

        private JsonObject project(JsonObject fields)
        {
            JsonObject output = new JsonObject();
            for (Projection projection : projections)
            {
                if (!fields.has(projection.field))
                {
                    continue;
                }
                JsonObject parent = output;
                for (String segment : projection.path.subList(0, projection.path.size() - 1))
                {
                    if (!parent.has(segment))
                    {
                        parent.add(segment, new JsonObject());
                    }
                    parent = parent.getAsJsonObject(segment);
                }
                parent.add(projection.path.get(projection.path.size() - 1), fields.get(projection.field));
            }
            return output;
        }
    }
}
