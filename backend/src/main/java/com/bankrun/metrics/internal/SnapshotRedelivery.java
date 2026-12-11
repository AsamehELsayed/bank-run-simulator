package com.bankrun.metrics.internal;

import java.time.Duration;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Retries snapshot events whose listener did not complete; the insert is idempotent. */
@Component
public class SnapshotRedelivery {

    private static final Duration IN_FLIGHT = Duration.ofSeconds(30);

    private final IncompleteEventPublications publications;

    SnapshotRedelivery(IncompleteEventPublications publications) {
        this.publications = publications;
    }

    @Scheduled(fixedDelayString = "PT30S")
    void retry() {
        resubmitOlderThan(IN_FLIGHT);
    }

    public void resubmitOlderThan(Duration age) {
        publications.resubmitIncompletePublicationsOlderThan(age);
    }
}
