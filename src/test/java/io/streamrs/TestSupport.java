package io.streamrs;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.junit.Assert.assertTrue;

/** Helpers shared by the test classes. */
final class TestSupport
{
    private TestSupport()
    {
    }

    static void await(BooleanSupplier ready) throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() - deadline < 0)
        {
            Thread.sleep(5);
        }
        assertTrue("Timed out waiting", ready.getAsBoolean());
    }

    static String fixture(String name) throws IOException
    {
        return Files.readString(Path.of("fixtures", name));
    }

    static List<JsonObject> messages(RecordingReceiver.Post post, String kind)
    {
        return StreamSupport.stream(post.envelope.getAsJsonArray("messages").spliterator(), false)
            .map(JsonElement::getAsJsonObject).filter(message -> kind.equals(message.get("kind").getAsString()))
            .collect(Collectors.toList());
    }

    /** A clock the test moves by hand. {@link #nanos} doubles as the session's ticker. */
    static final class TestClock extends Clock
    {
        private final Instant start;
        private volatile long nanos;

        TestClock()
        {
            this(Instant.EPOCH);
        }

        TestClock(Instant start)
        {
            this.start = start;
        }

        long nanos()
        {
            return nanos;
        }

        void setNanos(long value)
        {
            nanos = value;
        }

        void setSeconds(long seconds)
        {
            nanos = TimeUnit.SECONDS.toNanos(seconds);
        }

        void advance(Duration duration)
        {
            nanos += duration.toNanos();
        }

        @Override
        public Instant instant()
        {
            return start.plusNanos(nanos);
        }

        @Override
        public ZoneId getZone()
        {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone)
        {
            return Clock.fixed(instant(), zone);
        }
    }
}
