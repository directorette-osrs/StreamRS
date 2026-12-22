package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.streamrs.StreamRsConfig.ScreenshotChatVisibility;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;
import okio.BufferedSink;

final class DeliveryProtocol
{
    static final int MAX_RESPONSE_BYTES = 128 * 1024;
    static final int MAX_SUBMISSION_BYTES = 4 * 1024 * 1024;
    // Leave room for the observation, envelope, and multipart framing.
    static final int MAX_SCREENSHOT_BYTES = MAX_SUBMISSION_BYTES - 16 * 1024;
    private static final MediaType JSON = MediaType.get("application/json");
    private static final MediaType PNG = MediaType.get("image/png");

    private DeliveryProtocol()
    {
    }

    static Batch prepare(EventConfig config, UUID participant, long accountHash, String playerName,
        List<Record> pending, Instant time)
    {
        return prepare(config, participant, accountHash, playerName, pending, time, UUID.randomUUID().toString());
    }

    static Batch prepare(EventConfig config, UUID participant, long accountHash, String playerName,
        List<Record> pending, Instant time, String id)
    {
        String name = playerName.replace('\u00A0', ' ');
        JsonObject envelope = new JsonObject();
        envelope.addProperty("schemaVersion", 1);
        envelope.addProperty("submissionId", id);
        envelope.addProperty("createdAt", time.toString());
        envelope.addProperty("eventId", config.eventId);
        envelope.addProperty("participantId", participant.toString());
        envelope.addProperty("playerName", name);
        envelope.addProperty("accountHash", Long.toString(accountHash));
        envelope.addProperty("configNonce", config.nonce);
        JsonArray messages = new JsonArray();
        envelope.add("messages", messages);
        List<Record> members = new ArrayList<>();
        int bytes = Wire.bytes(envelope.toString()).length;
        int images = 0;
        for (Record record : pending)
        {
            int partOverhead = record.png == null ? 0 : 512;
            if (record.awaitingScreenshot || members.size() == 64 || record.png != null && images == 2
                || bytes + record.bytes + partOverhead + 1 > MAX_SUBMISSION_BYTES)
            {
                break;
            }
            messages.add(record.value);
            members.add(record);
            bytes += record.bytes + partOverhead + 1;
            if (record.png != null)
            {
                images++;
            }
        }
        if (members.isEmpty())
        {
            return null;
        }
        String text = envelope.toString();
        RequestBody body = RequestBody.create(JSON, Wire.bytes(text));
        if (images != 0)
        {
            MultipartBody.Builder parts = new MultipartBody.Builder(id).setType(MultipartBody.FORM)
                .addFormDataPart("submission", null, body);
            for (Record record : members)
            {
                if (record.png != null)
                {
                    parts.addFormDataPart(record.attachmentId, "screenshot.png", RequestBody.create(PNG, record.png));
                }
            }
            body = parts.build();
        }
        return new Batch(id, config.nonce, name, time, List.copyOf(members), body, images, EventConfig.isSocket(config.uploadUrl) ? text : null);
    }

    static ReceiptResponse receipts(Batch batch, byte[] bytes) throws IOException
    {
        Set<String> invalidFields = new HashSet<>();
        JsonObject body = Wire.object(bytes, Set.of("status", "replacementConfig"), invalidFields);
        return receipts(batch, body, invalidFields);
    }

    static ReceiptResponse receipts(Batch batch, JsonObject body, Set<String> invalidFields)
    {
        Wire.keys(body, Set.of("schemaVersion", "submissionId", "receipts"), Set.of("status", "replacementConfig"));
        Wire.integer(body.get("schemaVersion"), 1, 1);
        Wire.require(batch.id.equals(Wire.string(body.get("submissionId"), 36)), "Incorrect submission ID");
        var byId = new java.util.HashMap<String, String>();
        for (JsonElement value : Wire.array(body.get("receipts"), batch.members.size(), batch.members.size()))
        {
            JsonObject receipt = Wire.object(value);
            Wire.keys(receipt, Set.of("id", "result"), Set.of("code"));
            String id = Wire.string(receipt.get("id"), 36);
            String result = Wire.string(receipt.get("result"), 12);
            Wire.require(Set.of("accepted", "duplicate", "retry", "rejected").contains(result)
                && byId.putIfAbsent(id, result) == null, "Invalid or repeated receipt");
            if (receipt.has("code"))
            {
                Wire.field(receipt.get("code"));
            }
        }
        List<String> results = new ArrayList<>();
        boolean pendingPermission = false;
        boolean pendingObservation = false;
        for (Record record : batch.members)
        {
            String result = byId.get(record.value.get("id").getAsString());
            Wire.require(result != null, "Missing receipt");
            if (record.permission)
            {
                Wire.require(!pendingPermission || result.equals("retry"), "Permission receipts are out of order");
                pendingPermission |= result.equals("retry") || result.equals("rejected");
            }
            else if (record.observation || record.aggregate)
            {
                Wire.require(!(pendingPermission || pendingObservation) || result.equals("retry"), "Gameplay receipts are out of order");
                pendingObservation |= result.equals("retry");
            }
            else if (record.configReceipt)
            {
                Wire.require(!pendingPermission || result.equals("retry"), "Config receipt preceded its permission state");
            }
            results.add(result);
        }
        String status = null;
        try
        {
            String candidate = body.has("status") && !invalidFields.contains("status")
                ? Wire.string(body.get("status"), 800) : "";
            if (!candidate.isBlank() && candidate.codePointCount(0, candidate.length()) <= 200
                && candidate.codePoints().noneMatch(ch -> Character.isISOControl(ch)
                    || Character.getType(ch) == Character.FORMAT))
            {
                status = candidate;
            }
        }
        catch (IllegalArgumentException ignored)
        {
            // Optional status does not affect receipts or replacement config.
        }
        return new ReceiptResponse(List.copyOf(results), status,
            Replacement.read(body.get("replacementConfig"), invalidFields.contains("replacementConfig")));
    }

    static final class ReceiptResponse
    {
        final List<String> results;
        final String status;
        final Replacement replacement;

        private ReceiptResponse(List<String> results, String status, Replacement replacement)
        {
            this.results = results;
            this.status = status;
            this.replacement = replacement;
        }
    }

    static final class Replacement
    {
        final byte[] bytes;
        final String nonce;

        private Replacement(byte[] bytes, String nonce)
        {
            this.bytes = bytes;
            this.nonce = nonce;
        }

        static Replacement read(JsonElement value, boolean malformed)
        {
            if (value == null)
            {
                return malformed ? new Replacement(null, null) : null;
            }
            if (!value.isJsonObject())
            {
                return new Replacement(null, null);
            }
            String nonce = null;
            try
            {
                nonce = Wire.token(value.getAsJsonObject().get("configNonce"));
            }
            catch (IllegalArgumentException ignored)
            {
                // The rest of the response is usable without a readable config nonce.
            }
            return new Replacement(malformed ? null : Wire.bytes(value.toString()), nonce);
        }
    }

    static final class Record
    {
        final JsonObject value;
        int bytes;
        final long queuedAt;
        final boolean permission;
        final boolean observation;
        final boolean aggregate;
        final boolean heartbeat;
        final boolean configReceipt;
        boolean awaitingScreenshot;
        boolean attempted;
        private byte[] png;
        private String pngDigest;
        private String attachmentId;
        private ScreenshotChatVisibility screenshotVisibility;

        Record(JsonObject message, long queuedAt)
        {
            this.value = message;
            this.bytes = Wire.bytes(message.toString()).length;
            this.queuedAt = queuedAt;
            String kind = message.get("kind").getAsString();
            permission = kind.startsWith("permission_");
            observation = kind.equals("observation");
            aggregate = kind.equals("aggregate_summary");
            heartbeat = kind.equals("heartbeat");
            configReceipt = kind.equals("config_receipt");
        }

        boolean hasScreenshot()
        {
            return png != null;
        }

        String attachmentId()
        {
            return attachmentId;
        }

        byte[] screenshot()
        {
            return png;
        }

        ScreenshotChatVisibility screenshotVisibility()
        {
            return screenshotVisibility;
        }

        String screenshotDigest()
        {
            if (pngDigest == null)
            {
                pngDigest = Wire.digest(png);
            }
            return pngDigest;
        }

        void restoreScreenshot(String id, byte[] image, String digest, ScreenshotChatVisibility visibility)
        {
            attachmentId = id;
            png = image;
            pngDigest = digest;
            screenshotVisibility = visibility;
            bytes += image.length;
        }

        String id()
        {
            return value.get("id").getAsString();
        }

        boolean authorizedBy(LocalState.Approval approval)
        {
            if (heartbeat && value.has("lootTrackerActive"))
            {
                return approval.allows(ObservationType.ACTIVITY_LOOT.category);
            }
            if (aggregate)
            {
                ObservationType type = ObservationType.lookup(Wire.field(value.get("eventType")));
                return approval.allows(type.category);
            }
            if (!observation)
            {
                return permission || configReceipt || approval.permissions.containsValue(true);
            }
            ObservationType type = ObservationType.lookup(value.get("eventType").getAsString());
            if (!approval.allows(type.category))
            {
                return false;
            }
            for (JsonElement item : value.getAsJsonArray("evidence"))
            {
                ObservationType.EvidenceAction action =
                    ObservationType.EvidenceAction.lookup(item.getAsJsonObject().get("kind").getAsString());
                if (!approval.allows(action.category)
                    || action.isContainer() && !approval.containerScope.contains(action.category))
                {
                    return false;
                }
            }
            return true;
        }

        void addEvidence(JsonObject evidence)
        {
            value.getAsJsonArray("evidence").add(evidence);
            bytes = Wire.bytes(value.toString()).length + (png == null ? 0 : png.length);
        }

        void attachScreenshot(byte[] image, ScreenshotChatVisibility visibility)
        {
            png = image;
            screenshotVisibility = visibility;
            attachmentId = UUID.randomUUID().toString();
            JsonObject manifest = new JsonObject();
            manifest.addProperty("kind", "screenshot");
            manifest.addProperty("attachmentId", attachmentId);
            manifest.addProperty("contentType", "image/png");
            manifest.addProperty("bytes", image.length);
            addEvidence(manifest);
        }

        void removeScreenshot()
        {
            png = null;
            pngDigest = null;
            screenshotVisibility = null;
            attachmentId = null;
            JsonArray evidence = value.getAsJsonArray("evidence");
            for (int index = 0; index < evidence.size(); index++)
            {
                if (evidence.get(index).getAsJsonObject().get("kind").getAsString().equals("screenshot"))
                {
                    evidence.remove(index);
                    break;
                }
            }
            bytes = Wire.bytes(value.toString()).length;
        }
    }

    static final class Batch
    {
        final String id;
        final String nonce;
        final String playerName;
        final Instant createdAt;
        final List<Record> members;
        private final RequestBody body;
        final long bytes;
        final int screenshots;
        final String text;

        Batch(String id, String nonce, String playerName, Instant createdAt, List<Record> members, RequestBody body, int screenshots, String text)
        {
            this.id = id;
            this.nonce = nonce;
            this.playerName = playerName;
            this.createdAt = createdAt;
            this.members = members;
            this.body = body;
            this.screenshots = screenshots;
            this.text = text;
            try
            {
                bytes = body.contentLength();
            }
            catch (IOException error)
            {
                throw new java.io.UncheckedIOException(error);
            }
        }

        RequestBody bodyForAttempt()
        {
            // Block OkHttp follow-ups for this attempt. The uploader charges and dispatches a fresh
            // wrapper when it explicitly retries the same immutable batch.
            return new RequestBody()
            {
                @Override
                public MediaType contentType()
                {
                    return body.contentType();
                }

                @Override
                public long contentLength()
                {
                    return bytes;
                }

                @Override
                public boolean isOneShot()
                {
                    return true;
                }

                @Override
                public void writeTo(BufferedSink sink) throws IOException
                {
                    body.writeTo(sink);
                }
            };
        }
    }
}
