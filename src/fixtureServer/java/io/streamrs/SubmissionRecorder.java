package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

final class SubmissionRecorder
{
    static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    private static final int MAX_SCREENSHOT_BYTES = MAX_BODY_BYTES - 16 * 1024;
    private static final String JSON = "application/json";
    private static final Pattern BOUNDARY = Pattern.compile(
        "(?i)multipart/form-data\\s*;\\s*boundary\\s*=\\s*(\"?)([A-Za-z0-9'()+_,./:=?-]{1,70})\\1");
    private static final Pattern DISPOSITION = Pattern.compile(
        "(?im)^Content-Disposition:[ \\t]*form-data;[ \\t]*name=\"([^\"]+)\"(?:;[ \\t]*filename=\"[^\"]*\")?\\r?$");
    private static final Pattern CONTENT_TYPE = Pattern.compile("(?im)^Content-Type:[ \\t]*([^\\r\\n]+)\\r?$");
    private final Path screenshotDirectory;
    private final Map<List<String>, JsonObject> received = new HashMap<>();
    private final Set<List<String>> completedTiles = new HashSet<>();
    private static final Pattern PAIR = Pattern.compile("pair[.]([1-9][0-9]{0,3})[.]([a-zA-Z0-9_-]+)[.]([ab])"
        + "(?:[.]([0-9]{1,8})[.]([0-9]{1,8})[.](hit|death))?");
    private final CombatPairs combatPairs = new CombatPairs();
    private final Map<List<String>, NavigableSet<Instant>> pairTimes = new HashMap<>();
    private int processedObservations;

    SubmissionRecorder(Path screenshotDirectory)
    {
        this.screenshotDirectory = screenshotDirectory.toAbsolutePath().normalize();
    }

    synchronized Submission record(String contentType, byte[] body) throws IOException
    {
        require(body.length <= MAX_BODY_BYTES, "Submission exceeds 4 MiB");
        Map<String, byte[]> screenshots = new LinkedHashMap<>();
        byte[] json = body;
        if (!JSON.equalsIgnoreCase(contentType))
        {
            var boundary = BOUNDARY.matcher(contentType == null ? "" : contentType);
            require(boundary.matches(), "Expected application/json or multipart/form-data");
            json = readParts(body, boundary.group(2), screenshots);
        }
        String wire = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(json)).toString();
        JsonObject envelope = parseEnvelope(wire, screenshots);
        Map<String, Path> files = saveScreenshots(screenshots);
        List<String> completions = new ArrayList<>();
        JsonObject acknowledgment = accept(envelope, completions);
        return new Submission(wire, envelope, Map.copyOf(screenshots), files, acknowledgment, completions);
    }

    private static byte[] readParts(byte[] body, String boundary, Map<String, byte[]> screenshots)
    {
        // ISO-8859-1 preserves byte offsets while searching for MIME framing.
        String wire = new String(body, StandardCharsets.ISO_8859_1);
        String separator = "\r\n--" + boundary;
        require(wire.startsWith("--" + boundary + "\r\n"), "Missing initial multipart boundary");
        int cursor = boundary.length() + 2;
        byte[] json = null;
        while (wire.startsWith("\r\n", cursor))
        {
            int headersEnd = wire.indexOf("\r\n\r\n", cursor + 2);
            require(headersEnd >= 0 && headersEnd - cursor <= 1024, "Invalid multipart headers");
            String headers = wire.substring(cursor + 2, headersEnd);
            var disposition = DISPOSITION.matcher(headers);
            var type = CONTENT_TYPE.matcher(headers);
            require(disposition.find() && type.find(), "Missing multipart part headers");
            int start = headersEnd + 4;
            int end = wire.indexOf(separator, start);
            while (end >= 0)
            {
                cursor = end + separator.length();
                if (wire.startsWith("\r\n", cursor) || closesMultipart(wire, cursor))
                {
                    break;
                }
                end = wire.indexOf(separator, end + separator.length());
            }
            require(end >= 0, "Unterminated multipart part");
            String name = disposition.group(1);
            String mediaType = type.group(1).trim();
            if (json == null)
            {
                require(name.equals("submission") && JSON.equalsIgnoreCase(mediaType), "Missing multipart submission envelope");
                json = Arrays.copyOfRange(body, start, end);
            }
            else
            {
                require("image/png".equalsIgnoreCase(mediaType) && end > start && end - start <= MAX_SCREENSHOT_BYTES
                    && screenshots.size() < 2 && !screenshots.containsKey(name), "Invalid screenshot part");
                screenshots.put(name, Arrays.copyOfRange(body, start, end));
            }
        }
        require(json != null && !screenshots.isEmpty() && closesMultipart(wire, cursor),
            "Invalid multipart closing boundary");
        return json;
    }

    private static boolean closesMultipart(String wire, int offset)
    {
        return wire.length() == offset + 2 && wire.startsWith("--", offset)
            || wire.length() == offset + 4 && wire.startsWith("--\r\n", offset);
    }

    private static JsonObject parseEnvelope(String wire, Map<String, byte[]> screenshots)
    {
        try
        {
            JsonObject envelope = new JsonParser().parse(wire).getAsJsonObject();
            string(envelope, "eventId");
            string(envelope, "participantId");
            string(envelope, "submissionId");
            utc(envelope, "createdAt");
            JsonArray messages = envelope.getAsJsonArray("messages");
            require(messages != null && messages.size() > 0 && messages.size() <= 64, "Invalid submission messages");
            Set<String> expected = new HashSet<>();
            for (JsonElement value : messages)
            {
                JsonObject message = value.getAsJsonObject();
                string(message, "id");
                utc(message, "createdAt");
                String kind = string(message, "kind");
                if (kind.equals("heartbeat"))
                {
                    string(message, "configNonce");
                    string(message, "pluginVersion");
                }
                if (kind.equals("observation"))
                {
                    JsonArray rules = message.getAsJsonArray("matchingRuleIds");
                    require(rules != null, "Missing matching rule IDs");
                    rules.forEach(rule -> require(rule.isJsonPrimitive() && rule.getAsJsonPrimitive().isString(),
                        "Invalid matching rule ID"));
                    Set<String> pairTiles = new HashSet<>();
                    for (JsonElement rule : rules)
                    {
                        var pair = PAIR.matcher(rule.getAsString());
                        if (pair.matches())
                        {
                            require(pairTiles.add(pair.group(2)), "One observation cannot count for both halves of a pair");
                            string(message, "matchedConfigNonce");
                            if (pair.group(4) != null)
                            {
                                string(message, "sessionId");
                                String type = string(message, "eventType");
                                require(type.equals(pair.group(6).equals("hit") ? "npc_hit" : "actor_death"),
                                    "Unexpected combat event");
                                require(message.has("outputs") && message.getAsJsonObject("outputs").has(rule.getAsString()),
                                    "Missing combat output");
                                JsonObject fields = message.getAsJsonObject("outputs").getAsJsonObject(rule.getAsString());
                                require(integer(fields, "npc_id", 1) == Integer.parseInt(pair.group(5)), "Unexpected NPC");
                                integer(fields, "npc_index", 0);
                                integer(fields, "world", 1);
                                integer(fields, "tick", 0);
                                if (type.equals("npc_hit"))
                                {
                                    integer(fields, "amount", 1);
                                }
                            }
                        }
                    }
                }
                if (message.has("evidence"))
                {
                    Set<String> actions = new HashSet<>();
                    for (JsonElement item : message.getAsJsonArray("evidence"))
                    {
                        JsonObject manifest = item.getAsJsonObject();
                        String action = string(manifest, "kind");
                        require(actions.add(action), "Repeated evidence type");
                        if (action.equals("equipment") || action.equals("inventory"))
                        {
                            validateContainer(manifest);
                            continue;
                        }
                        String id = string(manifest, "attachmentId");
                        byte[] image = screenshots.get(id);
                        require("screenshot".equals(action) && "image/png".equals(string(manifest, "contentType"))
                            && UUID.fromString(id).toString().equals(id) && expected.add(id)
                            && image != null && integer(manifest, "bytes", 1) == image.length,
                            "Screenshot parts do not match the manifest");
                    }
                }
            }
            require(expected.equals(screenshots.keySet()), "Unexpected screenshot part");
            return envelope;
        }
        catch (JsonParseException | IllegalStateException | ClassCastException | ArithmeticException
            | java.time.DateTimeException error)
        {
            throw new IllegalArgumentException("Invalid submission envelope", error);
        }
    }

    private static void validateContainer(JsonObject evidence)
    {
        String status = string(evidence, "status");
        if ("unavailable".equals(status))
        {
            require(!evidence.has("items"), "Unavailable containers cannot include items");
            return;
        }
        require("available".equals(status) && evidence.has("items"), "Invalid container evidence");
        JsonArray items = evidence.getAsJsonArray("items");
        require(items.size() <= 64, "Too many container items");
        Set<Integer> slots = new HashSet<>();
        for (JsonElement value : items)
        {
            JsonObject item = value.getAsJsonObject();
            int slot = integer(item, "slot", 0);
            require(slot < 64 && slots.add(slot), "Invalid or repeated item slot");
            integer(item, "itemId", 0);
            integer(item, "quantity", 1);
        }
    }

    private static void utc(JsonObject object, String key)
    {
        String timestamp = string(object, key);
        require(timestamp.endsWith("Z"), "Expected a UTC timestamp");
        Instant.parse(timestamp);
    }

    private static int integer(JsonObject object, String key, int minimum)
    {
        JsonElement value = object.get(key);
        require(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber(), "Expected number");
        int number = value.getAsBigDecimal().intValueExact();
        require(number >= minimum, "Number is below the minimum");
        return number;
    }

    private static String string(JsonObject object, String key)
    {
        JsonElement value = object.get(key);
        require(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString(),
            "Expected text field " + key);
        return value.getAsString();
    }

    private static void require(boolean condition, String message)
    {
        if (!condition)
        {
            throw new IllegalArgumentException(message);
        }
    }

    private Map<String, Path> saveScreenshots(Map<String, byte[]> screenshots) throws IOException
    {
        if (screenshots.isEmpty())
        {
            return Map.of();
        }
        Files.createDirectories(screenshotDirectory);
        Map<String, Path> paths = new LinkedHashMap<>();
        for (var entry : screenshots.entrySet())
        {
            Path target = screenshotDirectory.resolve(entry.getKey() + ".png");
            byte[] png = entry.getValue();
            if (Files.exists(target) && (Files.size(target) != png.length || !Arrays.equals(Files.readAllBytes(target), png)))
            {
                throw new IllegalArgumentException("Screenshot attachment ID already exists with different bytes");
            }
            paths.put(entry.getKey(), target);
        }
        for (var entry : paths.entrySet())
        {
            Path target = entry.getValue();
            if (Files.notExists(target))
            {
                Path temporary = Files.createTempFile(screenshotDirectory, ".screenshot-", ".tmp");
                try
                {
                    Files.write(temporary, screenshots.get(entry.getKey()));
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                }
                finally
                {
                    Files.deleteIfExists(temporary);
                }
            }
        }
        return Map.copyOf(paths);
    }

    private JsonObject accept(JsonObject envelope, List<String> completions)
    {
        JsonArray receipts = new JsonArray();
        String event = envelope.get("eventId").getAsString();
        String participant = envelope.get("participantId").getAsString();
        for (JsonElement value : envelope.getAsJsonArray("messages"))
        {
            JsonObject message = value.getAsJsonObject();
            String id = message.get("id").getAsString();
            JsonObject previous = received.putIfAbsent(List.of(event, participant, id), message);
            if (previous == null && message.get("kind").getAsString().equals("observation"))
            {
                processedObservations++;
                for (JsonElement rule : message.getAsJsonArray("matchingRuleIds"))
                {
                    String tile = rule.getAsString();
                    if (tile.startsWith("diagnostic."))
                    {
                        System.out.println("StreamRS " + tile + " " + message.get("outputs"));
                        continue;
                    }
                    var pair = PAIR.matcher(tile);
                    if (pair.matches())
                    {
                        tile = pair.group(2);
                        String nonce = string(message, "matchedConfigNonce");
                        if (completedTiles.contains(List.of(event, participant, tile)))
                        {
                            continue;
                        }
                        Instant observed = Instant.parse(string(message, "createdAt"));
                        if (pair.group(4) != null)
                        {
                            observed = combatPairs.observe(event, participant, nonce, pair, message, observed);
                        }
                        if (observed == null || !matchesPair(List.of(event, participant, nonce, tile, pair.group(1)),
                                pair.group(3), Duration.ofSeconds(Long.parseLong(pair.group(1))), observed))
                        {
                            continue;
                        }
                    }
                    if (completedTiles.add(List.of(event, participant, tile)))
                    {
                        completions.add(tile);
                    }
                }
            }
            JsonObject receipt = new JsonObject();
            receipt.addProperty("id", id);
            receipt.addProperty("result", previous == null ? "accepted" : previous.equals(message) ? "duplicate" : "rejected");
            if (previous != null && !previous.equals(message))
            {
                receipt.addProperty("code", "id_conflict");
            }
            receipts.add(receipt);
        }
        JsonObject acknowledgment = new JsonObject();
        acknowledgment.addProperty("schemaVersion", 1);
        acknowledgment.add("submissionId", envelope.get("submissionId"));
        acknowledgment.add("receipts", receipts);
        return acknowledgment;
    }

    // Use observation time so batching, retries and out-of-order POSTs do not change the result.
    private boolean matchesPair(List<String> scope, String side, Duration window, Instant time)
    {
        List<String> own = new ArrayList<>(scope);
        own.add(side);
        List<String> opposite = new ArrayList<>(scope);
        opposite.add(side.equals("a") ? "b" : "a");
        NavigableSet<Instant> other = pairTimes.get(opposite);
        if (other != null)
        {
            Instant before = other.floor(time);
            Instant after = other.ceiling(time);
            if ((before != null && Duration.between(before, time).compareTo(window) <= 0)
                || (after != null && Duration.between(time, after).compareTo(window) <= 0))
            {
                pairTimes.remove(own);
                pairTimes.remove(opposite);
                return true;
            }
        }
        pairTimes.computeIfAbsent(own, ignored -> new TreeSet<>()).add(time);
        return false;
    }

    synchronized int processedObservations()
    {
        return processedObservations;
    }

    static final class Submission
    {
        final String wire;
        final JsonObject envelope;
        final Map<String, byte[]> screenshots;
        final Map<String, Path> screenshotFiles;
        final JsonObject acknowledgment;
        final List<String> completedTiles;

        Submission(String wire, JsonObject envelope, Map<String, byte[]> screenshots, Map<String, Path> screenshotFiles,
            JsonObject acknowledgment, List<String> completedTiles)
        {
            this.wire = wire;
            this.envelope = envelope;
            this.screenshots = screenshots;
            this.screenshotFiles = screenshotFiles;
            this.acknowledgment = acknowledgment;
            this.completedTiles = completedTiles;
        }
    }
}
