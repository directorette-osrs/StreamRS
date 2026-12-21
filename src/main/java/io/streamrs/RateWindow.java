package io.streamrs;

import java.util.ArrayDeque;

/** A sliding budget: at most {@code capacity} units charged within any {@code duration} of ticker time. */
final class RateWindow
{
    private final ArrayDeque<long[]> charges = new ArrayDeque<>();
    private final long duration;
    private final int capacity;
    private long spent;

    RateWindow(long duration, int capacity)
    {
        this.duration = duration;
        this.capacity = capacity;
    }

    boolean allows(long now, long amount)
    {
        while (!charges.isEmpty() && now - charges.peek()[0] >= duration)
        {
            spent -= charges.remove()[1];
        }
        return spent + amount <= capacity;
    }

    void charge(long time, int amount)
    {
        charges.add(new long[]{time, amount});
        spent += amount;
    }
}
