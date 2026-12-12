package io.streamrs;

import io.streamrs.StreamRsConfig.ScreenshotChatVisibility;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.widgets.Widget;
import net.runelite.api.widgets.WidgetInfo;
import net.runelite.client.ui.DrawManager;

final class RuneLiteScreenshot implements StreamSession.ScreenshotSource
{
    private final Client client;
    private final DrawManager drawManager;
    private final Executor encoder;
    private final Consumer<Runnable> clientThread;
    private final Consumer<String> diagnostics;
    private Capture pending;

    RuneLiteScreenshot(Client client, DrawManager drawManager, Executor encoder, Consumer<Runnable> clientThread,
        Consumer<String> diagnostics)
    {
        this.client = client;
        this.drawManager = drawManager;
        this.encoder = encoder;
        this.clientThread = clientThread;
        this.diagnostics = diagnostics;
    }

    @Override
    public void request(ScreenshotChatVisibility visibility, BooleanSupplier allowed, Consumer<byte[]> complete)
    {
        request(visibility, null, allowed, complete);
    }

    @Override
    public void request(ScreenshotChatVisibility visibility, String watermarkId, BooleanSupplier allowed,
        Consumer<byte[]> complete)
    {
        if (!client.isClientThread() || client.getGameState() != GameState.LOGGED_IN || pending != null)
        {
            omitted("the client could not start a new capture");
            complete.accept(null);
            return;
        }
        pending = new Capture(visibility, watermarkId, allowed, complete);
    }

    // Like Dink, hide the selected widgets just before RuneLite renders its next frame.
    void beforeRender()
    {
        Capture capture = pending;
        if (capture == null)
        {
            return;
        }
        if (capture.armed)
        {
            cancel();
            return;
        }
        if (!capture.eligible())
        {
            fail(capture, "the capture expired or sharing changed");
            return;
        }
        try
        {
            if (capture.visibility == ScreenshotChatVisibility.HIDE_ALL)
            {
                capture.hide(WidgetInfo.CHATBOX);
            }
            if (capture.visibility != ScreenshotChatVisibility.SHOW_ALL)
            {
                capture.hide(WidgetInfo.PRIVATE_CHAT_MESSAGE);
            }
            capture.armed = true;
            drawManager.registerEveryFrameListener(capture);
            drawManager.requestNextFrameListener(frame ->
            {
                if (client.isClientThread())
                {
                    finish(capture, frame);
                }
                else
                {
                    clientThread.accept(() ->
                    {
                        if (pending == capture)
                        {
                            fail(capture, "the renderer returned a frame outside the client thread");
                        }
                    });
                }
            });
        }
        catch (RuntimeException error)
        {
            fail(capture, "the chat widgets could not be prepared");
        }
    }

    void cancel()
    {
        Capture capture = pending;
        if (capture != null)
        {
            capture.cancelled = true;
            capture.restore();
            if (!capture.armed || capture.sawDraw)
            {
                fail(capture, "RuneLite did not supply a usable frame");
            }
            // An undrained DrawManager listener keeps the slot occupied until it returns.
        }
    }

    void afterClientTick()
    {
        if (pending != null && pending.armed)
        {
            cancel();
        }
    }

    private void finish(Capture capture, Image frame)
    {
        if (pending != capture)
        {
            return;
        }
        try
        {
            if (!capture.eligible() || !capture.chatIsHidden())
            {
                fail(capture, "the selected chat visibility could not be verified");
                return;
            }
            if (!(frame instanceof BufferedImage) || frame.getWidth(null) <= 0 || frame.getHeight(null) <= 0
                || (long) frame.getWidth(null) * frame.getHeight(null) > 3840L * 2160)
            {
                fail(capture, "the rendered frame was unavailable or outside the capture limit");
                return;
            }
            release(capture);
            // DrawManager supplies an image detached from RuneLite's live render buffer.
            Instant capturedAt = Instant.now();
            encoder.execute(() -> encodeCapture(capture, (BufferedImage) frame, capturedAt));
        }
        catch (RuntimeException error)
        {
            fail(capture, "the frame could not be processed");
        }
    }

    private void encodeCapture(Capture capture, BufferedImage frame, Instant capturedAt)
    {
        byte[] result = null;
        try
        {
            if (capture.allowed.getAsBoolean())
            {
                result = encode(frame, capture.watermarkId == null ? null : capture.watermarkId + "  " + capturedAt);
                if (result == null)
                {
                    omitted("the PNG encoder did not produce an image");
                }
            }
        }
        catch (IOException | RuntimeException error)
        {
            omitted("the frame could not be encoded");
        }
        capture.complete.accept(result);
    }

    private void fail(Capture capture, String reason)
    {
        release(capture);
        omitted(reason);
        capture.complete.accept(null);
    }

    private void release(Capture capture)
    {
        if (pending == capture)
        {
            pending = null;
        }
        drawManager.unregisterEveryFrameListener(capture);
        capture.restore();
    }

    private void omitted(String reason)
    {
        diagnostics.accept("screenshot omitted: " + reason + ".");
    }

    static byte[] encode(BufferedImage frame) throws IOException
    {
        return encode(frame, null);
    }

    static byte[] encode(BufferedImage frame, String watermark) throws IOException
    {
        BufferedImage image = frame;
        while (true)
        {
            BufferedImage outputImage = watermark == null ? image : watermark(image, watermark);
            if (outputImage == null)
            {
                return null;
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (MemoryCacheImageOutputStream output = new MemoryCacheImageOutputStream(bytes))
            {
                if (!ImageIO.write(outputImage, "png", output))
                {
                    return null;
                }
            }
            if (bytes.size() <= DeliveryProtocol.MAX_SCREENSHOT_BYTES)
            {
                return bytes.toByteArray();
            }

            // Use the encoded size to estimate a new pixel count, with room for PNG compression to vary.
            double ratio = 0.95 * Math.sqrt((double) DeliveryProtocol.MAX_SCREENSHOT_BYTES / bytes.size());
            BufferedImage smaller = new BufferedImage(Math.max(1, (int) (image.getWidth() * ratio)),
                Math.max(1, (int) (image.getHeight() * ratio)), BufferedImage.TYPE_INT_RGB);
            Graphics2D scale = smaller.createGraphics();
            try
            {
                scale.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                scale.drawImage(frame, 0, 0, smaller.getWidth(), smaller.getHeight(), null);
            }
            finally
            {
                scale.dispose();
            }
            image = smaller;
        }
    }

    private static BufferedImage watermark(BufferedImage frame, String text)
    {
        BufferedImage marked = new BufferedImage(frame.getWidth(), frame.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = marked.createGraphics();
        try
        {
            graphics.drawImage(frame, 0, 0, null);
            graphics.setFont(new Font(Font.MONOSPACED, Font.BOLD, 12));
            FontMetrics metrics = graphics.getFontMetrics();
            int width = metrics.stringWidth(text) + 12;
            int height = metrics.getHeight() + 8;
            if (width > marked.getWidth() || height > marked.getHeight())
            {
                return null;
            }
            int y = marked.getHeight() - height;
            graphics.setColor(new Color(0, 0, 0, 180));
            graphics.fillRect(0, y, width, height);
            graphics.setColor(Color.WHITE);
            graphics.drawString(text, 6, y + 4 + metrics.getAscent());
            return marked;
        }
        finally
        {
            graphics.dispose();
        }
    }

    private final class Capture implements Runnable
    {
        private final ScreenshotChatVisibility visibility;
        private final String watermarkId;
        private final BooleanSupplier allowed;
        private final Consumer<byte[]> complete;
        private final long account = client.getAccountHash();
        private final int world = client.getWorld();
        private final int layout = client.getTopLevelInterfaceId();
        private final int canvasWidth = client.getCanvasWidth();
        private final int canvasHeight = client.getCanvasHeight();
        private final Map<WidgetInfo, Widget> targets = new EnumMap<>(WidgetInfo.class);
        private final Map<WidgetInfo, Widget> hidden = new EnumMap<>(WidgetInfo.class);
        private boolean armed;
        private boolean sawDraw;
        private boolean cancelled;

        private Capture(ScreenshotChatVisibility visibility, String watermarkId, BooleanSupplier allowed,
            Consumer<byte[]> complete)
        {
            this.visibility = visibility;
            this.watermarkId = watermarkId;
            this.allowed = allowed;
            this.complete = complete;
        }

        private boolean eligible()
        {
            return !cancelled && client.isClientThread() && client.getGameState() == GameState.LOGGED_IN
                && account == client.getAccountHash() && world == client.getWorld() && layout == client.getTopLevelInterfaceId()
                && canvasWidth == client.getCanvasWidth() && canvasHeight == client.getCanvasHeight()
                && allowed.getAsBoolean();
        }

        private void hide(WidgetInfo id)
        {
            Widget widget = client.getWidget(id);
            targets.put(id, widget);
            if (widget != null && !widget.isHidden())
            {
                hidden.put(id, widget);
                widget.setHidden(true);
            }
        }

        private boolean chatIsHidden()
        {
            return targets.entrySet().stream().allMatch(entry ->
            {
                Widget current = client.getWidget(entry.getKey());
                return current == entry.getValue() && (current == null || current.isHidden());
            });
        }

        private void restore()
        {
            hidden.values().forEach(widget -> widget.setHidden(false));
            hidden.clear();
        }

        @Override
        public void run()
        {
            if (!client.isClientThread())
            {
                return;
            }
            // DrawManager can discard its next-frame listeners when the renderer supplies no image.
            if (sawDraw)
            {
                fail(this, "RuneLite did not supply a frame");
            }
            sawDraw = true;
        }
    }
}
