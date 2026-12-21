package io.streamrs;

import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ConfigStub implements AutoCloseable
{
    private static final int DEFAULT_PORT = 8765;
    private static final String UPLOAD_PATH = "/recorded-submissions";
    private final HttpServer server;

    public static void main(String[] args) throws IOException
    {
        if (args.length < 1 || args.length > 3)
        {
            throw new IllegalArgumentException("Usage: ConfigStub <config file> [port] [response file]");
        }
        Path file = Path.of(args[0]).toAbsolutePath().normalize();
        int port = args.length >= 2 ? Integer.parseInt(args[1]) : DEFAULT_PORT;
        Path screenshots = Path.of("build", "recorded-submissions", "screenshots").toAbsolutePath().normalize();
        ConfigStub stub = new ConfigStub(file, port, screenshots, args.length == 3 ? Path.of(args[2]) : null);
        Runtime.getRuntime().addShutdownHook(new Thread(stub::close, "streamrs-config-shutdown"));
        System.out.println("StreamRS config server at " + stub.url() + " serving " + file);
        System.out.println("StreamRS receiving uploads at " + stub.url().resolve(UPLOAD_PATH));
        System.out.println("StreamRS fixture screenshot directory " + screenshots);
    }

    ConfigStub(Path config, int port, Path screenshots) throws IOException
    {
        this(config, port, screenshots, null);
    }

    ConfigStub(Path config, int port, Path screenshots, Path response) throws IOException
    {
        SubmissionRecorder recorder = new SubmissionRecorder(screenshots);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", exchange -> serve(exchange, config, recorder, response));
        server.start();
    }

    URI url()
    {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/config");
    }

    private static void serve(HttpExchange request, Path config, SubmissionRecorder recorder, Path response)
        throws IOException
    {
        try
        {
            String path = request.getRequestURI().getRawPath();
            if (path.equals(UPLOAD_PATH))
            {
                if (allowMethod(request, "POST"))
                {
                    receive(request, recorder, config, response);
                }
                return;
            }
            if (!path.equals("/config"))
            {
                request.sendResponseHeaders(404, -1);
                return;
            }
            if (!allowMethod(request, "GET"))
            {
                return;
            }
            if (!Files.isRegularFile(config))
            {
                request.sendResponseHeaders(404, -1);
                return;
            }
            try (var input = Files.newInputStream(config))
            {
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.getResponseHeaders().set("Cache-Control", "no-store");
                request.sendResponseHeaders(200, 0);
                input.transferTo(request.getResponseBody());
            }
        }
        finally
        {
            request.close();
        }
    }

    private static boolean allowMethod(HttpExchange request, String method) throws IOException
    {
        if (request.getRequestMethod().equals(method))
        {
            return true;
        }
        request.getResponseHeaders().set("Allow", method);
        request.sendResponseHeaders(405, -1);
        return false;
    }

    private static void receive(HttpExchange request, SubmissionRecorder recorder, Path config, Path responseFile) throws IOException
    {
        byte[] body = request.getRequestBody().readNBytes(SubmissionRecorder.MAX_BODY_BYTES + 1);
        if (body.length > SubmissionRecorder.MAX_BODY_BYTES)
        {
            request.sendResponseHeaders(413, -1);
            return;
        }
        SubmissionRecorder.Submission submission;
        try
        {
            submission = recorder.record(request.getRequestHeaders().getFirst("Content-Type"), body);
        }
        catch (IllegalArgumentException | CharacterCodingException error)
        {
            request.sendResponseHeaders(400, -1);
            return;
        }
        catch (IOException error)
        {
            System.err.println("StreamRS could not save screenshot evidence: " + error.getMessage());
            request.sendResponseHeaders(500, -1);
            return;
        }
        System.out.println("POST 127.0.0.1" + UPLOAD_PATH + " " + submission.wire);
        submission.screenshotFiles.values().forEach(path -> System.out.println("StreamRS saved screenshot " + path));
        submission.completedTiles.forEach(tile -> System.out.println("Player completed " + tile));
        try
        {
            if (responseFile == null)
            {
                offerChangedConfig(config, submission);
            }
            else if (Files.isRegularFile(responseFile))
            {
                var options = new JsonParser().parse(Files.readString(responseFile)).getAsJsonObject();
                if (options.has("loseAcknowledgment") && options.get("loseAcknowledgment").getAsBoolean())
                {
                    System.out.println("StreamRS fixture withheld the acknowledgment for " + submission.envelope.get("submissionId"));
                    return;
                }
                for (String key : java.util.List.of("replacementConfig", "status"))
                {
                    if (options.has(key))
                    {
                        submission.acknowledgment.add(key, options.get(key));
                    }
                }
            }
        }
        catch (IOException | JsonParseException | IllegalStateException | ClassCastException e)
        {
            System.err.println("StreamRS could not read the fixture config or response options. Acknowledging without changes.");
        }
        byte[] response = submission.acknowledgment.toString().getBytes(StandardCharsets.UTF_8);
        request.getResponseHeaders().set("Content-Type", "application/json");
        request.sendResponseHeaders(200, response.length);
        request.getResponseBody().write(response);
    }

    private static void offerChangedConfig(Path file, SubmissionRecorder.Submission submission) throws IOException
    {
        if (!Files.isRegularFile(file))
        {
            return;
        }
        byte[] bytes;
        try (var input = Files.newInputStream(file))
        {
            bytes = input.readNBytes(65537);
        }
        if (bytes.length > 65536)
        {
            System.err.println("StreamRS fixture config exceeds 64 KiB. Acknowledging without changes.");
            return;
        }
        var candidate = new JsonParser().parse(StandardCharsets.UTF_8.newDecoder()
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()).getAsJsonObject();
        var nonce = candidate.get("configNonce");
        if (nonce != null && nonce.isJsonPrimitive() && nonce.getAsJsonPrimitive().isString()
            && !nonce.equals(submission.envelope.get("configNonce")))
        {
            submission.acknowledgment.add("replacementConfig", candidate);
            System.out.println("StreamRS offering replacementConfig " + nonce + " in POST response.");
        }
    }

    @Override
    public void close()
    {
        server.stop(0);
    }
}
