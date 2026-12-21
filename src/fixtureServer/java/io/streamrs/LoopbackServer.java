package io.streamrs;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.SSLContext;

// Just enough HTTP/1.1 and RFC 6455 for the StreamRS client. The JDK's HttpServer cannot upgrade to a WebSocket.
final class LoopbackServer implements AutoCloseable
{
    interface Handler
    {
        // Returns null to close the connection without replying.
        Response request(Request request) throws IOException;

        // Returns 101 to accept a WebSocket, or the status that refuses it.
        int upgrade(Request request);

        // Returns the reply, or null to close the connection.
        byte[] message(Connection socket, byte[] text) throws IOException;

        void closed(Connection socket);
    }

    private final ServerSocket listener;
    private final Handler handler;
    private final int maxBytes;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();

    LoopbackServer(int port, SSLContext tls, int maxBytes, Handler handler) throws IOException
    {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        this.listener = tls == null ? new ServerSocket(port, 256, loopback)
            : tls.getServerSocketFactory().createServerSocket(port, 256, loopback);
        this.handler = handler;
        this.maxBytes = maxBytes;
        new Thread(this::accept, "streamrs-fixture-accept").start();
    }

    int port()
    {
        return listener.getLocalPort();
    }

    private void accept()
    {
        while (!listener.isClosed())
        {
            try
            {
                Socket socket = listener.accept();
                open.add(socket);
                Thread worker = new Thread(() -> serve(socket), "streamrs-fixture-connection");
                worker.setDaemon(true);
                worker.start();
            }
            catch (IOException closed)
            {
                // close() ends the loop. A failed accept leaves the listener usable.
            }
        }
    }

    private void serve(Socket socket)
    {
        try (socket)
        {
            var input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            var connection = new Connection(socket);
            for (String line = line(input); line != null; line = line(input))
            {
                String[] start = line.split(" ");
                Map<String, String> headers = new HashMap<>();
                for (String header = line(input); header != null && !header.isEmpty(); header = line(input))
                {
                    int colon = header.indexOf(':');
                    headers.put(header.substring(0, colon).toLowerCase(Locale.ROOT), header.substring(colon + 1).trim());
                }
                int length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
                if (length > maxBytes || headers.containsKey("transfer-encoding"))
                {
                    connection.respond(new Response(413));
                    return;
                }
                var request = new Request(start[0], start[1].split("\\?", 2)[0], headers, input.readNBytes(length));
                if ("websocket".equalsIgnoreCase(headers.get("upgrade")))
                {
                    int status = handler.upgrade(request);
                    if (status != 101)
                    {
                        connection.respond(new Response(status));
                        return;
                    }
                    exchange(input, connection, headers.get("sec-websocket-key"));
                    return;
                }
                Response response = handler.request(request);
                if (response == null)
                {
                    return;
                }
                connection.respond(response);
            }
        }
        catch (IOException | IllegalArgumentException | IndexOutOfBoundsException disconnected)
        {
            // The client went away or sent something this fixture does not speak.
        }
        finally
        {
            open.remove(socket);
        }
    }

    private void exchange(DataInputStream input, Connection connection, String key) throws IOException
    {
        connection.accept(key);
        try
        {
            var message = new java.io.ByteArrayOutputStream();
            while (true)
            {
                int first = input.readUnsignedByte();
                int second = input.readUnsignedByte();
                long length = second & 0x7f;
                if (length == 126)
                {
                    length = input.readUnsignedShort();
                }
                else if (length == 127)
                {
                    length = input.readLong();
                }
                if ((second & 0x80) == 0 || length < 0 || length + message.size() > maxBytes)
                {
                    return;
                }
                byte[] mask = input.readNBytes(4);
                byte[] payload = input.readNBytes((int) length);
                if (payload.length != length)
                {
                    throw new EOFException();
                }
                for (int i = 0; i < payload.length; i++)
                {
                    payload[i] ^= mask[i % 4];
                }
                int opcode = first & 0x0f;
                if (opcode == 9)
                {
                    connection.frame(10, payload);
                    continue;
                }
                if (opcode == 10)
                {
                    continue;
                }
                if (opcode != 0 && opcode != 1)
                {
                    return;
                }
                message.write(payload);
                if ((first & 0x80) != 0)
                {
                    byte[] reply = handler.message(connection, message.toByteArray());
                    if (reply == null)
                    {
                        return;
                    }
                    connection.send(reply);
                    message.reset();
                }
            }
        }
        finally
        {
            handler.closed(connection);
        }
    }

    private static String line(InputStream input) throws IOException
    {
        var line = new StringBuilder();
        for (int next = input.read(); next != '\n'; next = input.read())
        {
            if (next < 0)
            {
                return null;
            }
            if (line.length() > 8192)
            {
                throw new IOException("Header line is too long");
            }
            if (next != '\r')
            {
                line.append((char) next);
            }
        }
        return line.toString();
    }

    @Override
    public void close()
    {
        try
        {
            listener.close();
            for (Socket socket : open)
            {
                socket.close();
            }
        }
        catch (IOException error)
        {
            throw new java.io.UncheckedIOException(error);
        }
    }

    static final class Request
    {
        final String method;
        final String path;
        final Map<String, String> headers;
        final byte[] body;

        private Request(String method, String path, Map<String, String> headers, byte[] body)
        {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.body = body;
        }
    }

    static final class Response
    {
        private final int status;
        private final String headers;
        private final byte[] body;

        Response(int status)
        {
            this(status, "", new byte[0]);
        }

        Response(int status, String headers, byte[] body)
        {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        static Response json(byte[] body)
        {
            return new Response(200, "Content-Type: application/json\r\nCache-Control: no-store\r\n", body);
        }
    }

    static final class Connection
    {
        private final Socket socket;

        private Connection(Socket socket)
        {
            this.socket = socket;
        }

        private synchronized void write(String head, byte[] body) throws IOException
        {
            OutputStream output = socket.getOutputStream();
            byte[] bytes = head.getBytes(StandardCharsets.ISO_8859_1);
            output.write(ByteBuffer.allocate(bytes.length + body.length).put(bytes).put(body).array());
            output.flush();
        }

        private void respond(Response response) throws IOException
        {
            write("HTTP/1.1 " + response.status + " Fixture\r\n" + response.headers
                + "Content-Length: " + response.body.length + "\r\n\r\n", response.body);
        }

        private void accept(String key) throws IOException
        {
            try
            {
                byte[] hash = MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
                write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + Base64.getEncoder().encodeToString(hash) + "\r\n\r\n", new byte[0]);
            }
            catch (NoSuchAlgorithmException impossible)
            {
                throw new IllegalStateException(impossible);
            }
        }

        private synchronized void frame(int opcode, byte[] payload) throws IOException
        {
            var head = ByteBuffer.allocate(10).put((byte) (0x80 | opcode));
            if (payload.length < 126)
            {
                head.put((byte) payload.length);
            }
            else if (payload.length <= 0xffff)
            {
                head.put((byte) 126).putShort((short) payload.length);
            }
            else
            {
                head.put((byte) 127).putLong(payload.length);
            }
            OutputStream output = socket.getOutputStream();
            output.write(head.array(), 0, head.position());
            output.write(payload);
            output.flush();
        }

        void send(byte[] text) throws IOException
        {
            frame(1, text);
        }

        void close()
        {
            try (socket)
            {
                frame(8, new byte[] {3, (byte) 232});
            }
            catch (IOException alreadyGone)
            {
                // Closing is all that was asked.
            }
        }
    }
}
