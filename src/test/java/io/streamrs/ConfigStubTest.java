package io.streamrs;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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
}
