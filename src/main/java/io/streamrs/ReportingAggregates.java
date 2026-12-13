package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import io.streamrs.EventConfig.AggregateContribution;
import io.streamrs.EventConfig.AggregateKind;
import io.streamrs.LocalState.Approval;
import java.math.BigInteger;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

final class ReportingAggregates
{
    static final int MIN_WINDOW_SECONDS = 60;
    static final int MAX_WINDOW_SECONDS = 3600;
    private static final int MAX_DISTINCT = 64;

    private final Map<String, Window> windows = new LinkedHashMap<>();

    void clear()
    {
        windows.clear();
    }

    void retainAllowed(Approval approval)
    {
        windows.values().removeIf(window -> !approval.allows(window.event.category));
    }

    void add(ObservationType event, List<AggregateContribution> contributions, Instant time)
    {
        for (AggregateContribution contribution : contributions)
        {
            long start = Math.floorDiv(time.getEpochSecond(), contribution.windowSeconds) * contribution.windowSeconds;
            Window window = windows.get(contribution.ruleId);
            if (window == null || start >= window.end)
            {
                window = new Window(contribution, event, start);
                windows.put(contribution.ruleId, window);
            }
            // A clock rollback does not reopen an earlier or already reported window.
            if (window.start == start && !window.closed)
            {
                window.add(contribution.value);
            }
        }
    }

    void finish(Instant time, String nonce, Approval approval, Consumer<JsonObject> enqueue)
    {
        for (Window window : windows.values())
        {
            if (!window.closed && time.getEpochSecond() >= window.end && approval.allows(window.event.category))
            {
                window.closed = true;
                enqueue.accept(window.report(time, nonce, approval.sequence));
            }
        }
    }

    static void validate(JsonObject message)
    {
        Wire.keys(message, Set.of("kind", "id", "createdAt", "eventType", "ruleId", "callback", "configNonce",
            "permissionSeq", "windowStart", "windowEnd", "value"), Set.of("truncated"));
        ObservationType.lookup(Wire.field(message.get("eventType")), true);
        Wire.token(message.get("ruleId"));
        Wire.token(message.get("configNonce"));
        Instant start = DeliveryJournal.timestamp(Wire.string(message.get("windowStart"), 64));
        Instant end = DeliveryJournal.timestamp(Wire.string(message.get("windowEnd"), 64));
        Instant createdAt = DeliveryJournal.timestamp(Wire.string(message.get("createdAt"), 64));
        long duration = end.getEpochSecond() - start.getEpochSecond();
        Wire.require(duration >= MIN_WINDOW_SECONDS && duration <= MAX_WINDOW_SECONDS
            && start.getNano() == 0 && end.getNano() == 0 && start.getEpochSecond() % duration == 0
            && !createdAt.isBefore(end), "Invalid aggregate window");
        String callback = Wire.field(message.get("callback"));
        JsonElement value = message.get("value");
        Wire.require("distinct".equals(callback) == message.has("truncated"), "Invalid aggregate truncation flag");
        switch (callback)
        {
            case "count":
            case "sum":
                Wire.require(value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                    && value.getAsBigDecimal().stripTrailingZeros().scale() <= 0
                    && (!callback.equals("count") || value.getAsBigDecimal().signum() > 0), "Invalid aggregate total");
                break;
            case "max":
                Wire.integer(value, Integer.MIN_VALUE, Integer.MAX_VALUE);
                break;
            case "distinct":
                JsonPrimitive truncated = message.getAsJsonPrimitive("truncated");
                Wire.require(truncated.isBoolean(), "Invalid aggregate truncation flag");
                JsonArray values = Wire.array(value, truncated.getAsBoolean() ? MAX_DISTINCT : 1, MAX_DISTINCT);
                Set<JsonElement> distinct = new LinkedHashSet<>();
                for (JsonElement entry : values)
                {
                    Wire.require(entry.isJsonPrimitive() && distinct.add(entry), "Invalid distinct aggregate value");
                    JsonPrimitive primitive = entry.getAsJsonPrimitive();
                    if (primitive.isNumber())
                    {
                        Wire.integer(entry, Integer.MIN_VALUE, Integer.MAX_VALUE);
                    }
                    else if (primitive.isString())
                    {
                        Wire.string(entry, 512);
                    }
                }
                break;
            default:
                throw new IllegalArgumentException("Invalid aggregate callback");
        }
    }

    private static final class Window
    {
        private final String ruleId;
        private final AggregateKind kind;
        private final ObservationType event;
        private final long start;
        private final long end;
        private final Set<JsonPrimitive> distinct = new LinkedHashSet<>();
        private BigInteger total = BigInteger.ZERO;
        private int max = Integer.MIN_VALUE;
        private boolean truncated;
        private boolean closed;

        private Window(AggregateContribution contribution, ObservationType event, long start)
        {
            this.ruleId = contribution.ruleId;
            this.kind = contribution.kind;
            this.event = event;
            this.start = start;
            this.end = start + contribution.windowSeconds;
        }

        private void add(JsonPrimitive value)
        {
            switch (kind)
            {
                case COUNT:
                    total = total.add(BigInteger.ONE);
                    break;
                case SUM:
                    total = total.add(BigInteger.valueOf(value.getAsInt()));
                    break;
                case MAX:
                    max = Math.max(max, value.getAsInt());
                    break;
                case DISTINCT:
                    if (distinct.size() < MAX_DISTINCT)
                    {
                        distinct.add(value);
                    }
                    else if (!distinct.contains(value))
                    {
                        truncated = true;
                    }
                    break;
            }
        }

        private JsonObject report(Instant time, String nonce, long permission)
        {
            JsonObject summary = Wire.message("aggregate_summary", time);
            summary.addProperty("eventType", event.key);
            summary.addProperty("ruleId", ruleId);
            summary.addProperty("callback", kind.name().toLowerCase(Locale.ROOT));
            summary.addProperty("configNonce", nonce);
            summary.addProperty("permissionSeq", permission);
            summary.addProperty("windowStart", Instant.ofEpochSecond(start).toString());
            summary.addProperty("windowEnd", Instant.ofEpochSecond(end).toString());
            switch (kind)
            {
                case COUNT:
                case SUM:
                    summary.addProperty("value", total);
                    break;
                case MAX:
                    summary.addProperty("value", max);
                    break;
                case DISTINCT:
                    JsonArray values = new JsonArray();
                    distinct.forEach(values::add);
                    summary.add("value", values);
                    summary.addProperty("truncated", truncated);
                    break;
            }
            return summary;
        }
    }
}
