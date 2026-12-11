package com.bankrun.simulation.internal.engine;

/** A policy change at a virtual time; {@code seq} makes the order of equal times deterministic. */
record ScheduledEvent(long simTime, long seq, Type type) implements Comparable<ScheduledEvent> {

    enum Type { CB_TOGGLE, GATE_CLOSE, GATE_OPEN }

    @Override
    public int compareTo(ScheduledEvent other) {
        int byTime = Long.compare(simTime, other.simTime);
        return byTime != 0 ? byTime : Long.compare(seq, other.seq);
    }
}
