package com.bankrun.metrics.internal;

import com.bankrun.simulation.RunSnapshotTaken;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/** Persists snapshots after the tick commits: async, own transaction, tracked in {@code event_publication}. */
@Component
class SnapshotListener {

    private final MetricSnapshotRepository snapshots;

    SnapshotListener(MetricSnapshotRepository snapshots) {
        this.snapshots = snapshots;
    }

    @ApplicationModuleListener
    void on(RunSnapshotTaken snapshot) {
        snapshots.insertIfAbsent(snapshot);
    }
}
