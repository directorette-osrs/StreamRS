package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.JsonNull;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

final class Wire
{
    private Wire()
    {
    }

    static JsonObject object(byte[] bytes) throws IOException
    {
        return object(bytes, Set.of(), Set.of());
    }

    static JsonObject object(byte[] bytes, Set<String> independentFields, Set<String> invalidFields) throws IOException
    {
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        verifyStrings(text);
        try (JsonReader reader = new JsonReader(new StringReader(text)))
        {
            require(reader.peek() == JsonToken.BEGIN_OBJECT, "Expected one JSON object");
            JsonObject object = new JsonObject();
            Set<String> seen = new HashSet<>();
            reader.beginObject();
            while (reader.hasNext())
            {
                String key = reader.nextName();
                boolean first = seen.add(key);
                if (independentFields.contains(key))
                {
                    ParseValidity validity = new ParseValidity();
                    JsonElement field = read(reader, 0, validity);
                    if (first)
                    {
                        object.add(key, field);
                    }
                    else
                    {
                        object.remove(key);
                    }
                    if (!first || !validity.valid)
                    {
                        invalidFields.add(key);
                    }
                }
                else
                {
                    require(first, "Duplicate JSON key");
                    object.add(key, read(reader, 1, null));
                }
            }
            reader.endObject();
            require(reader.peek() == JsonToken.END_DOCUMENT, "Expected one JSON object");
            return object;
        }
    }

    private static void verifyStrings(String text) throws IOException
    {
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++)
        {
            char ch = text.charAt(i);
            if (ch == '"')
            {
                quoted = !quoted;
            }
            else if (quoted && ch == '\\')
            {
                if (++i == text.length() || "\"\\/bfnrtu".indexOf(text.charAt(i)) < 0)
                {
                    throw new IOException("Invalid JSON string escape");
                }
            }
            else if (quoted && ch < 0x20)
            {
                throw new IOException("Unescaped JSON control character");
            }
        }
    }

    private static JsonElement read(JsonReader reader, int depth, ParseValidity validity) throws IOException
    {
        if (depth > 16)
        {
            require(validity != null, "JSON is nested too deeply");
            validity.valid = false;
            reader.skipValue();
            return JsonNull.INSTANCE;
        }
        switch (reader.peek())
        {
            case BEGIN_OBJECT:
                JsonObject object = new JsonObject();
                Set<String> repeated = validity == null ? Set.of() : new HashSet<>();
                reader.beginObject();
                while (reader.hasNext())
                {
                    String key = reader.nextName();
                    if (object.has(key))
                    {
                        require(validity != null, "Duplicate JSON key");
                        validity.valid = false;
                        repeated.add(key);
                        object.remove(key);
                    }
                    JsonElement field = read(reader, depth + 1, validity);
                    if (!repeated.contains(key))
                    {
                        object.add(key, field);
                    }
                }
                reader.endObject();
                return object;
            case BEGIN_ARRAY:
                JsonArray array = new JsonArray();
                reader.beginArray();
                while (reader.hasNext())
                {
                    array.add(read(reader, depth + 1, validity));
                }
                reader.endArray();
                return array;
            case STRING:
                return new JsonPrimitive(reader.nextString());
            case NUMBER:
                String number = reader.nextString();
                try
                {
                    return new JsonPrimitive(new BigDecimal(number));
                }
                catch (NumberFormatException e)
                {
                    throw new IOException("Invalid JSON number");
                }
            case BOOLEAN:
                return new JsonPrimitive(reader.nextBoolean());
            case NULL:
                reader.nextNull();
                return JsonNull.INSTANCE;
            default:
                throw new IOException("Invalid JSON value");
        }
    }

    private static final class ParseValidity
    {
        private boolean valid = true;
    }

    static JsonElement canonical(JsonElement element)
    {
        if (element.isJsonObject())
        {
            JsonObject sorted = new JsonObject();
            element.getAsJsonObject().entrySet().stream().sorted(java.util.Map.Entry.comparingByKey())
                .forEach(entry -> sorted.add(entry.getKey(), canonical(entry.getValue())));
            return sorted;
        }
        if (element.isJsonArray())
        {
            JsonArray array = new JsonArray();
            element.getAsJsonArray().forEach(value -> array.add(canonical(value)));
            return array;
        }
        if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber())
        {
            return new JsonPrimitive(element.getAsBigDecimal().intValueExact());
        }
        return element;
    }

    static void keys(JsonObject object, Set<String> required, Set<String> optional)
    {
        for (String key : required)
        {
            require(object.has(key), "Missing required JSON field");
        }
        for (var entry : object.entrySet())
        {
            require(required.contains(entry.getKey()) || optional.contains(entry.getKey()), "Unknown JSON field");
        }
    }

    static String string(JsonElement value, int maxBytes)
    {
        require(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString(), "Expected text");
        String text = value.getAsString();
        require(bytes(text).length <= maxBytes, "Text is too long");
        return text;
    }

    static String token(JsonElement value)
    {
        String text = string(value, 64);
        require(text.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"), "Invalid identifier");
        return text;
    }

    static String field(JsonElement value)
    {
        String name = string(value, 32);
        require(name.matches("[a-z][a-z0-9_]{0,31}"), "Invalid field name");
        return name;
    }

    static int integer(JsonElement value, int min, int max)
    {
        require(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber(), "Expected integer");
        try
        {
            int number = value.getAsBigDecimal().intValueExact();
            require(number >= min && number <= max, "Integer is outside bounds");
            return number;
        }
        catch (ArithmeticException e)
        {
            throw new IllegalArgumentException("Expected bounded integer");
        }
    }

    static JsonArray array(JsonElement element, int min, int max)
    {
        require(element != null && element.isJsonArray(), "Expected array");
        JsonArray array = element.getAsJsonArray();
        require(array.size() >= min && array.size() <= max, "Array is outside bounds");
        return array;
    }

    static JsonObject object(JsonElement element)
    {
        require(element != null && element.isJsonObject(), "Expected object");
        return element.getAsJsonObject();
    }

    static byte[] bytes(String text)
    {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static String digest(byte[] bytes)
    {
        try
        {
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
        }
        catch (NoSuchAlgorithmException e)
        {
            throw new IllegalStateException(e);
        }
    }

    static void require(boolean condition, String message)
    {
        if (!condition)
        {
            throw new IllegalArgumentException(message);
        }
    }

    static boolean isLoopback(URI uri)
    {
        String host = uri.getHost();
        return "127.0.0.1".equals(host) || "[::1]".equals(host);
    }

    static URI endpoint(String text)
    {
        require(!text.isBlank() && bytes(text).length <= 2048, "Enter a valid HTTPS URL");
        URI uri;
        try
        {
            uri = URI.create(text);
        }
        catch (IllegalArgumentException e)
        {
            throw new IllegalArgumentException("Enter a valid HTTPS URL");
        }
        require("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
            && uri.getRawUserInfo() == null && uri.getRawFragment() == null
            && (uri.getPort() == -1 || uri.getPort() > 0 && uri.getPort() <= 65535),
            "Use an HTTPS URL without credentials or a fragment");
        String port = uri.getPort() == -1 || uri.getPort() == 443 ? "" : ":" + uri.getPort();
        String path = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        URI canonical = URI.create("https://" + uri.getHost().toLowerCase(Locale.ROOT) + port + path + query);
        // Refuse paths that the HTTP client would rewrite before sending the request.
        okhttp3.HttpUrl parsed = okhttp3.HttpUrl.parse(canonical.toASCIIString());
        require(parsed != null && canonical.toASCIIString().equals(parsed.toString()), "URL changes during HTTP normalization");
        return canonical;
    }

    static JsonObject message(String kind, Instant createdAt)
    {
        JsonObject message = new JsonObject();
        message.addProperty("kind", kind);
        message.addProperty("id", UUID.randomUUID().toString());
        message.addProperty("createdAt", createdAt.toString());
        return message;
    }
}
