package io.streamrs;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import okhttp3.Headers;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

final class RecordingReceiver implements Interceptor
{
    private static final MediaType JSON = MediaType.get("application/json");
    private final SubmissionRecorder recorder;
    private final Consumer<Post> record;
    private final Consumer<String> announce;
    volatile String config;
    volatile boolean loseNextAcknowledgment;
    volatile UnaryOperator<String> responseBody = body -> body;

    int processedObservations()
    {
        return recorder.processedObservations();
    }

    RecordingReceiver(Path screenshotDirectory, Consumer<Post> record, Consumer<String> announce)
    {
        this.recorder = new SubmissionRecorder(screenshotDirectory);
        this.record = record;
        this.announce = announce;
    }

    @Override
    public Response intercept(Chain chain) throws IOException
    {
        String method = chain.request().method();
        if (!method.equals("POST") && config == null)
        {
            return chain.proceed(chain.request());
        }
        var response = new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(200).message("OK");
        if (method.equals("GET"))
        {
            return response.body(ResponseBody.create(JSON, config)).build();
        }
        var body = chain.request().body();
        Buffer bytes = new Buffer();
        body.writeTo(bytes);
        byte[] wireBytes = bytes.readByteArray();
        var submission = recorder.record(body.contentType().toString(), wireBytes);
        record.accept(new Post(chain.request().url().toString(), method, chain.request().headers(), submission.wire,
            submission.envelope, submission.screenshots, submission.screenshotFiles, submission.acknowledgment,
            Wire.digest(wireBytes)));
        submission.completedTiles.forEach(tile -> announce.accept("Player completed " + tile));
        if (loseNextAcknowledgment)
        {
            loseNextAcknowledgment = false;
            throw new IOException("Fixture lost the acknowledgment after committing messages");
        }
        return response.body(ResponseBody.create(JSON, responseBody.apply(submission.acknowledgment.toString()))).build();
    }

    static final class Post
    {
        final String url;
        final String method;
        final Headers headers;
        final String wire;
        final JsonObject envelope;
        final Map<String, byte[]> screenshots;
        final Map<String, Path> screenshotFiles;
        final JsonObject acknowledgment;
        final String digest;

        Post(String url, String method, Headers headers, String wire, JsonObject envelope, Map<String, byte[]> screenshots,
            Map<String, Path> screenshotFiles, JsonObject acknowledgment, String digest)
        {
            this.url = url;
            this.method = method;
            this.headers = headers;
            this.wire = wire;
            this.envelope = envelope;
            this.screenshots = screenshots;
            this.screenshotFiles = screenshotFiles;
            this.acknowledgment = acknowledgment;
            this.digest = digest;
        }
    }
}
