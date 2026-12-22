package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class ConfigStubTest
{
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void readsTheSelectedFileOnEachGetAndKeepsHttpLocalToTheFixture() throws Exception
    {
        Path config = folder.newFolder().toPath().resolve("config.json");
        Files.writeString(config, "{\"revision\":1}");
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        try (ConfigStub stub = new ConfigStub(config, 0, config.resolveSibling("screenshots")))
        {
            URI url = stub.url();
            HttpRequest get = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(3)).build();
            var first = client.send(get, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, first.statusCode());
            assertEquals("application/json", first.headers().firstValue("Content-Type").orElse(""));
            assertEquals("{\"revision\":1}", first.body());
            Files.writeString(config, "{malformed");
            assertEquals("{malformed", client.send(get, HttpResponse.BodyHandlers.ofString()).body());
            var wrongMethod = HttpRequest.newBuilder(url).POST(HttpRequest.BodyPublishers.noBody()).build();
            assertEquals(405, client.send(wrongMethod, HttpResponse.BodyHandlers.discarding()).statusCode());
            var wrongPath = HttpRequest.newBuilder(url.resolve("/other")).build();
            assertEquals(404, client.send(wrongPath, HttpResponse.BodyHandlers.discarding()).statusCode());
            Files.delete(config);
            assertEquals(404, client.send(get, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(url, FixtureEndpoint.parse(url.toString()));
            assertThrows(IllegalArgumentException.class, () -> Wire.endpoint(url.toString()));
            assertThrows(IllegalArgumentException.class, () -> FixtureEndpoint.parse("http://example.org/config"));
        }
    }

    @Test
    public void stubCanDropAReplyAndThenReturnTheDuplicateReceiptWithReplacementOptions() throws Exception
    {
        Path directory = folder.newFolder().toPath();
        Path config = directory.resolve("config.json");
        Path options = directory.resolve("response.json");
        Files.writeString(options, "{\"loseAcknowledgment\":true}");
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        try (ConfigStub stub = new ConfigStub(config, 0, directory.resolve("screenshots"), options))
        {
            Instant now = Instant.parse("2026-12-12T06:00:00Z");
            JsonObject beat = Wire.message("heartbeat", now);
            beat.addProperty("pluginVersion", "test");
            beat.addProperty("configNonce", "old");
            JsonObject request = new JsonObject();
            request.addProperty("schemaVersion", 1);
            request.addProperty("submissionId", UUID.randomUUID().toString());
            request.addProperty("createdAt", now.toString());
            request.addProperty("eventId", "fixture");
            request.addProperty("participantId", UUID.randomUUID().toString());
            request.addProperty("playerName", "Tester");
            request.addProperty("accountHash", "-42");
            request.addProperty("configNonce", "old");
            JsonArray messages = new JsonArray();
            messages.add(beat);
            request.add("messages", messages);
            HttpRequest post = HttpRequest.newBuilder(stub.url().resolve("/recorded-submissions"))
                .timeout(Duration.ofSeconds(3)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request.toString())).build();
            assertThrows(IOException.class, () -> client.send(post, HttpResponse.BodyHandlers.discarding()));
            Files.writeString(options, "{\"status\":\"ok\",\"replacementConfig\":{\"configNonce\":\"new\"}}");
            var response = client.send(post, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, response.statusCode());
            JsonObject receipt = Wire.object(response.body());
            assertEquals("ok", receipt.get("status").getAsString());
            assertEquals("new", receipt.getAsJsonObject("replacementConfig").get("configNonce").getAsString());
            JsonObject duplicate = receipt.getAsJsonArray("receipts").get(0).getAsJsonObject();
            assertEquals(beat.get("id"), duplicate.get("id"));
            assertEquals("duplicate", duplicate.get("result").getAsString());
        }
    }
}
