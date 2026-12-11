package com.bankrun.simulation.internal.engine;

/**
 * Maps ticks to simulated seconds (D6, D10). Tick {@code t} covers {@code (t*tick, (t+1)*tick]}.
 * Never reads the wall clock.
 *
 * @param tickSeconds     length of one tick; divides one hour, so every hour boundary is a tick end
 * @param durationSeconds length of the run; a whole number of ticks
 */
public record VirtualClock(int tickSeconds, long durationSeconds) {

    private static final long SECONDS_PER_HOUR = 3_600L;
    private static final long SECONDS_PER_DAY = 86_400L;

    public VirtualClock {
        if (tickSeconds <= 0 || SECONDS_PER_HOUR % tickSeconds != 0) {
            throw new IllegalArgumentException("Tick must be a positive divisor of one hour: " + tickSeconds);
        }
        if (durationSeconds <= 0 || durationSeconds % tickSeconds != 0
                || durationSeconds / tickSeconds > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Duration must be a positive number of ticks: " + durationSeconds);
        }
    }

    /** Number of ticks in the run. */
    public int ticks() {
        return (int) (durationSeconds / tickSeconds);
    }

    /** Sim time in seconds at the end of tick {@code t}, for {@code 0 <= t < ticks()}. */
    public long endOfTick(int t) {
        if (t < 0 || t >= ticks()) {
            throw new IllegalArgumentException("Tick out of range: " + t);
        }
        return (t + 1L) * tickSeconds;
    }

    /** True for 0 and every whole simulated hour. */
    public boolean isHourBoundary(long simTime) {
        return requireSimTime(simTime) % SECONDS_PER_HOUR == 0;
    }

    /** Zero-based virtual day: {@code simTime / 86400}. */
    public long day(long simTime) {
        return requireSimTime(simTime) / SECONDS_PER_DAY;
    }

    private static long requireSimTime(long simTime) {
        if (simTime < 0) {
            throw new IllegalArgumentException("Sim time must not be negative: " + simTime);
        }
        return simTime;
    }
}
