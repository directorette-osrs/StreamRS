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
    private static final int MAX_RULES = 64;
    private static final int MAX_RULES_PER_EVENT = 16;
    private static final Set<String> LIST_FIELDS = Set.of("item_id", "npc_id", "varbit_id", "varplayer_id",
        "from_region_id", "to_region_id");
    private static final int MAX_PROJECTIONS = 16;
    private static final int MAX_PATH_SEGMENTS = 4;
    private static final Set<String> MESSAGE_TYPES = Set.of("GAMEMESSAGE", "SPAM");
    private static final Set<String> ITEMS = Set.of("oak", "willow", "teak", "maple", "mahogany",
        "yew", "magic", "arctic pine", "redwood", "juniper", "achey", "hollow");
    private static final Pattern ELIGIBLE_TEXT = Pattern.compile(
        "You get (?:some|an) (?:(?:oak|willow|teak|maple|mahogany|yew|magic|arctic pine|redwood|juniper|achey|hollow) )?logs?\\."
        + "|You've been awarded [0-9]{1,7} Anima-infused bark\\.");
    private static final Pattern MARKUP = Pattern.compile("</?(?:col|shad|u|str|trans)(?:=[0-9a-fA-F]+)?>|<img=[0-9]+>");
    private static final java.util.regex.Pattern WHITESPACE =
        java.util.regex.Pattern.compile("[\\p{javaWhitespace}\\p{Zs}]+");

    final int catalogVersion;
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
        this.catalogVersion = source.get("catalogVersion").getAsInt();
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

    static boolean isSocket(URI uri)
    {
        return Set.of("ws", "wss").contains(uri.getScheme());
    }

    static URI receiver(String text, Function<String, URI> endpoint)
    {
        // Apply the same URL normalization and scheme policy as the corresponding HTTP handshake.
        if (text.startsWith("wss://") || text.startsWith("ws://"))
        {
            URI handshake = endpoint.apply("http" + text.substring(2));
            return URI.create("ws" + handshake.toASCIIString().substring(4));
        }
        return endpoint.apply(text);
    }

    static EventConfig parse(byte[] bytes) throws IOException
    {
        return parse(bytes, Wire::endpoint);
    }

    static EventConfig parse(byte[] bytes, Function<String, URI> endpoint) throws IOException
    {
        Wire.require(bytes.length <= MAX_CONFIG_BYTES, "Config exceeds 64 KiB");
        JsonObject root = Wire.object(bytes);
        Wire.keys(root, Set.of("schemaVersion", "catalogVersion", "eventId", "configNonce", "uploadUrl",
            "offeredCategories", "rules"), Set.of());
        boolean live = Wire.integer(root.get("schemaVersion"), 1, 2) == 2;
        boolean extended = Wire.integer(root.get("catalogVersion"), 1, 2) == 2;
        String eventId = Wire.token(root.get("eventId"));
        String nonce = Wire.token(root.get("configNonce"));
        URI uploadUrl = receiver(Wire.string(root.get("uploadUrl"), 2048), endpoint);
        Wire.require(live == isSocket(uploadUrl), "Use schema 2 for WebSocket delivery and schema 1 for HTTP");
        Set<String> supportedCategories = ObservationType.categories();
        if (!extended)
        {
            supportedCategories.remove(ObservationType.ACTIVITY_LOOT.category);
            supportedCategories.remove(ObservationType.VARBIT_CHANGED.category);
            supportedCategories.remove(ObservationType.VARPLAYER_CHANGED.category);
        }
        // Screenshots are multipart attachments, which WebSocket delivery does not carry.
        if (live)
        {
            supportedCategories.remove(ObservationType.SCREENSHOTS);
        }
        Set<String> categories = new LinkedHashSet<>();
        for (JsonElement entry : Wire.array(root.get("offeredCategories"), 1, supportedCategories.size()))
        {
            String category = Wire.field(entry);
            Wire.require(supportedCategories.contains(category) && categories.add(category),
                "Unsupported or repeated sharing category");
        }

        Map<ObservationType, List<Rule>> rules = new EnumMap<>(ObservationType.class);
        Set<String> ruleIds = new LinkedHashSet<>();
        for (JsonElement element : Wire.array(root.get("rules"), 0, MAX_RULES))
        {
            JsonObject object = Wire.object(element);
            ObservationType type = ObservationType.lookup(Wire.field(object.get("event")));
            Wire.require(categories.contains(type.category), "Rule category must be offered");
            List<Rule> eventRules = rules.computeIfAbsent(type, key -> new ArrayList<>());
            Wire.require(eventRules.size() < MAX_RULES_PER_EVENT, "Too many rules for " + type.key);
            Rule rule = compile(type, object, categories, extended, uploadUrl, endpoint);
            Wire.require(ruleIds.add(rule.id), "Duplicate rule ID");
            eventRules.add(rule);
        }
        rules.replaceAll((type, list) -> List.copyOf(list));
        return new EventConfig(root, eventId, nonce, uploadUrl, categories, rules);
    }

    private static Rule compile(ObservationType type, JsonObject object, Set<String> categories,
        boolean extended, URI uploadUrl, Function<String, URI> endpoint)
    {
        Wire.keys(object, Set.of("id", "event", "where"), Set.of("output", "callback", "evidence"));
        Wire.require(object.has("output") != object.has("callback"), "Choose output or one reporting callback");
        String id = Wire.token(object.get("id"));
        Set<EvidenceAction> actions = EnumSet.noneOf(EvidenceAction.class);
        if (object.has("evidence"))
        {
            for (JsonElement value : Wire.array(object.get("evidence"), 0, EvidenceAction.values().length))
            {
                EvidenceAction action = EvidenceAction.lookup(Wire.field(value));
                Wire.require(categories.contains(action.category) && actions.add(action),
                    "Unsupported or repeated evidence action");
            }
            Wire.require(!actions.contains(EvidenceAction.WATERMARK) || actions.contains(EvidenceAction.SCREENSHOT),
                "Watermark requires a screenshot on the same rule");
        }
        List<Condition> conditions = new ArrayList<>();
        Set<String> captured = new java.util.HashSet<>();
        List<Condition> stackConditions = new ArrayList<>();
        List<Condition> captureConditions = new ArrayList<>();
        Set<String> requiredCaptures = new LinkedHashSet<>();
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
            if (extended && type.maxFields.has("items") && (field.equals("item_id") || field.equals("quantity")))
            {
                Wire.require(!clause.has("captures"), "Captures require a regex");
                if (op.equals("in"))
                {
                    Wire.require(field.equals("item_id"), "Unsupported filter field");
                    Set<Integer> ids = idList(clause.get("value"));
                    stackConditions.add(stack -> ids.contains(stack.get("itemId").getAsInt()));
                }
                else
                {
                    stackConditions.add(comparison(field.equals("item_id") ? "itemId" : field, op,
                        new JsonPrimitive(Wire.integer(clause.get("value"), Integer.MIN_VALUE, Integer.MAX_VALUE))));
                }
                continue;
            }
            boolean capture = extended && type == ObservationType.GAME_MESSAGE
                && (field.equals("quantity") || field.equals("item_kind"));
            JsonPrimitive fieldType = capture ? type.maxFields.getAsJsonPrimitive(field)
                : type.filterField(field).getAsJsonPrimitive();
            if (op.equals("in"))
            {
                Wire.require(LIST_FIELDS.contains(field) && fieldType.isNumber(), "Unsupported filter field");
                Set<Integer> ids = idList(clause.get("value"));
                conditions.add(fields -> fields.has(field) && ids.contains(fields.get(field).getAsInt()));
                continue;
            }
            if (op.equals("matches"))
            {
                String target = Wire.string(clause.get("value"), 256);
                Wire.require((field.equals("text") || extended && fieldType.isString()) && !target.isEmpty(),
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
                Wire.require(field.equals("text") || captures.isEmpty(), "Only message text supports captures");
                if (capture)
                {
                    requiredCaptures.add(field);
                }
                (capture ? captureConditions : conditions).add(fields -> fields.has(field)
                    && regexMatch(pattern.matcher(fields.get(field).getAsString()), captures, fields));
            }
            else
            {
                Wire.require(!clause.has("captures"), "Captures require a regex");
                JsonPrimitive target = comparisonTarget(field, fieldType, clause.get("value"), op);
                if (capture)
                {
                    requiredCaptures.add(field);
                    captureConditions.add(comparison(field, op, target));
                    continue;
                }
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
        Wire.require(captured.containsAll(requiredCaptures), "Missing regex capture for filter");
        conditions.addAll(captureConditions);
        if (!stackConditions.isEmpty())
        {
            conditions.add(fields -> {
                if (!fields.has("items"))
                {
                    return false;
                }
                JsonArray selected = new JsonArray();
                for (JsonElement stack : fields.getAsJsonArray("items"))
                {
                    if (stackConditions.stream().allMatch(c -> c.test(stack.getAsJsonObject())))
                    {
                        if (type != ObservationType.ACTIVITY_LOOT)
                        {
                            return true;
                        }
                        selected.add(stack);
                    }
                }
                if (selected.size() == 0)
                {
                    return false;
                }
                fields.add("items", selected);
                return true;
            });
        }
        Wire.require(type != ObservationType.GAME_MESSAGE || positiveTextMatch,
            "Each game-message rule needs a positive text filter");
        for (EvidenceAction action : actions)
        {
            Wire.require(type.allows(action, npcSelected, localHit && positiveAmount, itemSelected,
                previouslyAbsent && nowPresent), "Evidence is unavailable for this event or predicate");
        }

        if (object.has("output"))
        {
            return new Rule(id, conditions, compileOutput(type, object.get("output"), captured), actions, null);
        }

        JsonObject callback = Wire.object(object.get("callback"));
        String kind = Wire.string(callback.get("type"), 8);
        if (kind.equals("Webhook"))
        {
            Wire.keys(callback, Set.of("type", "url", "template"), Set.of());
            URI callbackUrl = receiver(Wire.string(callback.get("url"), 2048), endpoint);
            Wire.require(uploadUrl.toASCIIString().equals(callbackUrl.toASCIIString()),
                "Webhook URL must match the config upload URL");
            List<Projection> projections = new ArrayList<>();
            compileTemplate(type, Wire.object(callback.get("template")), captured, List.of(), projections);
            return new Rule(id, conditions, projections, actions, null);
        }
        Wire.require(actions.isEmpty(), "Aggregate callbacks cannot request evidence");
        Aggregate aggregate = compileAggregate(type, callback, captured, kind);
        return new Rule(id, conditions, List.of(), actions, aggregate);
    }

    private static List<Projection> compileOutput(ObservationType type, JsonElement source, Set<String> captured)
    {
        List<Projection> projections = new ArrayList<>();
        for (JsonElement value : Wire.array(source, 0, MAX_PROJECTIONS))
        {
            JsonObject mapping = Wire.object(value);
            Wire.keys(mapping, Set.of("field", "path"), Set.of());
            String field = exportField(type, mapping.get("field"), captured);
            List<String> path = new ArrayList<>();
            for (JsonElement key : Wire.array(mapping.get("path"), 1, MAX_PATH_SEGMENTS))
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
        return projections;
    }

    private static void compileTemplate(ObservationType type, JsonObject template, Set<String> captured,
        List<String> parent, List<Projection> projections)
    {
        for (var entry : template.entrySet())
        {
            List<String> path = new ArrayList<>(parent);
            path.add(Wire.field(new JsonPrimitive(entry.getKey())));
            Wire.require(path.size() <= MAX_PATH_SEGMENTS, "Webhook template is nested too deeply");
            JsonObject node = Wire.object(entry.getValue());
            if (node.has("$field"))
            {
                Wire.keys(node, Set.of("$field"), Set.of());
                Wire.require(projections.size() < MAX_PROJECTIONS, "Too many webhook field references");
                projections.add(new Projection(exportField(type, node.get("$field"), captured), List.copyOf(path)));
            }
            else
            {
                Wire.require(node.size() > 0, "Nested webhook template object must contain field references");
                compileTemplate(type, node, captured, path, projections);
            }
        }
    }

    private static Aggregate compileAggregate(ObservationType type, JsonObject callback, Set<String> captured, String kind)
    {
        AggregateKind aggregateKind = Map.of("Count", AggregateKind.COUNT, "Sum", AggregateKind.SUM,
            "Max", AggregateKind.MAX, "Distinct", AggregateKind.DISTINCT).get(kind);
        Wire.require(aggregateKind != null, "Unsupported reporting callback");
        boolean count = aggregateKind == AggregateKind.COUNT;
        Wire.keys(callback, count ? Set.of("type", "windowSeconds") : Set.of("type", "windowSeconds", "field"), Set.of());
        int seconds = Wire.integer(callback.get("windowSeconds"), ReportingAggregates.MIN_WINDOW_SECONDS,
            ReportingAggregates.MAX_WINDOW_SECONDS);
        if (count)
        {
            return new Aggregate(aggregateKind, seconds, null);
        }
        String field = exportField(type, callback.get("field"), captured);
        JsonElement example = type.maxFields.get(field);
        Wire.require(example.isJsonPrimitive() && (aggregateKind == AggregateKind.DISTINCT
            || example.getAsJsonPrimitive().isNumber()), "Field is unavailable for this aggregate");
        return new Aggregate(aggregateKind, seconds, field);
    }

    private static String exportField(ObservationType type, JsonElement value, Set<String> captured)
    {
        String field = Wire.field(value);
        Wire.require(type.maxFields.has(field) && (type != ObservationType.GAME_MESSAGE
            || field.equals("message_type") || captured.contains(field)), "Unsupported output field");
        return field;
    }

    private static Set<Integer> idList(JsonElement value)
    {
        Set<Integer> ids = new LinkedHashSet<>();
        for (JsonElement id : Wire.array(value, 1, 64))
        {
            ids.add(Wire.integer(id, 1, Integer.MAX_VALUE));
        }
        return ids;
    }

    private static boolean impliesPositive(String op, int value)
    {
        return op.equals("gt") && value >= 0 || (op.equals("gte") || op.equals("eq")) && value > 0;
    }

    private static JsonPrimitive comparisonTarget(String field, JsonPrimitive fieldType, JsonElement value, String op)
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
        Wire.require(!field.equals("message_type") || MESSAGE_TYPES.contains(target) || (op.equals("ieq")
            && MESSAGE_TYPES.stream().anyMatch(type -> type.equalsIgnoreCase(target))), "Unsupported message type");
        return new JsonPrimitive(target);
    }

    private static Condition comparison(String field, String operation, JsonPrimitive target)
    {
        switch (operation)
        {
            case "eq": return fields -> target.equals(fields.get(field));
            case "ne": return fields -> fields.has(field) && !target.equals(fields.get(field));
            case "ieq":
                Wire.require(target.isString(), "Case-insensitive equality requires text");
                return fields -> fields.has(field) && target.getAsString().equalsIgnoreCase(fields.get(field).getAsString());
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
        if (Wire.bytes(text).length > 512 || text.isEmpty())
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
        if (catalogVersion == 1 && type == ObservationType.GAME_MESSAGE
            && !ELIGIBLE_TEXT.matches(fields.get("text").getAsString()))
        {
            return new Match(new JsonObject(), Set.of(), List.of());
        }
        JsonObject outputs = new JsonObject();
        Set<EvidenceAction> actions = EnumSet.noneOf(EvidenceAction.class);
        List<AggregateContribution> aggregates = new ArrayList<>();
        for (Rule rule : rules.getOrDefault(type, List.of()))
        {
            JsonObject ruleFields;
            if (type == ObservationType.GAME_MESSAGE || type == ObservationType.ACTIVITY_LOOT)
            {
                // Captures and stack selection replace top-level fields only.
                ruleFields = new JsonObject();
                fields.entrySet().forEach(entry -> ruleFields.add(entry.getKey(), entry.getValue()));
            }
            else
            {
                ruleFields = fields;
            }
            if (rule.conditions.stream().allMatch(condition -> condition.test(ruleFields)))
            {
                if (rule.aggregate == null)
                {
                    outputs.add(rule.id, rule.project(ruleFields));
                    actions.addAll(rule.actions);
                }
                else if (rule.aggregate.field == null || ruleFields.has(rule.aggregate.field))
                {
                    JsonPrimitive value = rule.aggregate.field == null ? null : ruleFields.getAsJsonPrimitive(rule.aggregate.field);
                    aggregates.add(new AggregateContribution(rule.id, rule.aggregate.kind, rule.aggregate.windowSeconds, value));
                }
            }
        }
        return new Match(outputs, actions, aggregates);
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
        final List<AggregateContribution> aggregates;

        private Match(JsonObject outputs, Set<EvidenceAction> actions, List<AggregateContribution> aggregates)
        {
            this.outputs = outputs;
            this.actions = actions;
            this.aggregates = aggregates;
        }
    }

    enum AggregateKind
    {
        COUNT, SUM, MAX, DISTINCT
    }

    static final class AggregateContribution
    {
        final String ruleId;
        final AggregateKind kind;
        final int windowSeconds;
        final JsonPrimitive value;

        private AggregateContribution(String ruleId, AggregateKind kind, int windowSeconds, JsonPrimitive value)
        {
            this.ruleId = ruleId;
            this.kind = kind;
            this.windowSeconds = windowSeconds;
            this.value = value;
        }
    }

    private static final class Aggregate
    {
        private final AggregateKind kind;
        private final int windowSeconds;
        private final String field;

        private Aggregate(AggregateKind kind, int windowSeconds, String field)
        {
            this.kind = kind;
            this.windowSeconds = windowSeconds;
            this.field = field;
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
        private final Aggregate aggregate;

        private Rule(String id, List<Condition> conditions, List<Projection> projections, Set<EvidenceAction> actions,
            Aggregate aggregate)
        {
            this.id = id;
            this.conditions = List.copyOf(conditions);
            this.projections = List.copyOf(projections);
            this.actions = Set.copyOf(actions);
            this.aggregate = aggregate;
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
