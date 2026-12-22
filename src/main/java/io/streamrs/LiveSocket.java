package io.streamrs;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

// One listener per connection. Demand one fragment at a time so even a fragmented
// message must fit the response limit before it reaches the JSON parser.
final class LiveSocket implements WebSocket.Listener
{
    private static final HttpClient CLIENT = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final StreamSession session;
    private final StringBuilder text = new StringBuilder();
    private CompletableFuture<WebSocket> connecting;
    private WebSocket socket;

    LiveSocket(StreamSession session)
    {
        this.session = session;
    }

    // The session lock guards connect/send/abort and publication of the open socket.
    void connect(URI destination)
    {
        connecting = CLIENT.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15))
            .buildAsync(destination, this);
        connecting.whenComplete((opened, error) -> {
            if (error != null)
            {
                session.disconnected(this, "connect failed: " + describe(error));
            }
        });
    }

    boolean ready()
    {
        return socket != null;
    }

    void send(String message)
    {
        socket.sendText(message, true).whenComplete((ignored, error) -> {
            if (error != null)
            {
                session.disconnected(this, "send failed: " + describe(error));
            }
        });
    }

    void abort()
    {
        if (socket != null)
        {
            socket.abort();
        }
        if (connecting != null)
        {
            connecting.cancel(true);
        }
    }

    @Override
    public void onOpen(WebSocket opened)
    {
        synchronized (session)
        {
            if (!session.connected(this))
            {
                opened.abort();
                return;
            }
            socket = opened;
            opened.request(1);
        }
    }

    @Override
    public CompletionStage<?> onText(WebSocket source, CharSequence data, boolean last)
    {
        if (data.length() > DeliveryProtocol.MAX_RESPONSE_BYTES - text.length())
        {
            session.disconnected(this, "response too large");
            return null;
        }
        text.append(data);
        if (last)
        {
            byte[] bytes = Wire.bytes(text.toString());
            text.setLength(0);
            session.receive(this, bytes);
        }
        source.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket source, ByteBuffer data, boolean last)
    {
        session.disconnected(this, "binary message");
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket source, int code, String reason)
    {
        session.disconnected(this, "closed by server (code " + code + ")");
        return null;
    }

    @Override
    public void onError(WebSocket source, Throwable error)
    {
        session.disconnected(this, "error: " + describe(error));
    }

    // A short cause for the player. URLs are removed so a receiver address never appears in diagnostics.
    private static String describe(Throwable error)
    {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause)
        {
            cause = cause.getCause();
        }
        String text = cause.getClass().getSimpleName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
        text = text.replaceAll("\\S+://\\S+", "<url>");
        return text.length() > 120 ? text.substring(0, 120) : text;
    }
}
