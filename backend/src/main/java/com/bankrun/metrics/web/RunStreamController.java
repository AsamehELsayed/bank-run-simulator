package com.bankrun.metrics.web;

import com.bankrun.metrics.internal.MetricSnapshotRepository;
import com.bankrun.simulation.RunNotFoundException;
import com.bankrun.simulation.RunSnapshotTaken;
import com.bankrun.simulation.RunStatus;
import com.bankrun.simulation.RunView;
import com.bankrun.simulation.SimulationRuns;
import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Live snapshots by polling the table, which also gives late joiners a full replay. Wall time is allowed here:
 * this is delivery, not the economic run.
 */
@RestController
public class RunStreamController {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long HOUR = 3600L;

    private final SimulationRuns runs;
    private final MetricSnapshotRepository snapshots;

    private final Duration timeout;

    RunStreamController(SimulationRuns runs, MetricSnapshotRepository snapshots,
                        @Value("${bankrun.metrics.stream-timeout:15m}") Duration timeout) {
        this.timeout = timeout;
        this.runs = runs;
        this.snapshots = snapshots;
    }

    private final java.util.concurrent.atomic.AtomicInteger feeds = new java.util.concurrent.atomic.AtomicInteger();

    public int activeFeeds() {
        return feeds.get();
    }

    @GetMapping(path = "/api/runs/{runId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter stream(@PathVariable long runId,
                      @RequestHeader(name = "Last-Event-ID", required = false) Long lastEventId) {
        runs.find(runId).orElseThrow(() -> new RunNotFoundException(runId));
        SseEmitter emitter = new SseEmitter(timeout.toMillis());
        AtomicBoolean closed = new AtomicBoolean();
        emitter.onTimeout(() -> closed.set(true));
        emitter.onError(e -> closed.set(true));
        emitter.onCompletion(() -> closed.set(true));
        Thread.ofVirtual().name("sse-run-" + runId)
                .start(() -> feed(emitter, closed, runId, lastEventId == null ? -1L : lastEventId));
        return emitter;
    }

    private void feed(SseEmitter emitter, AtomicBoolean closed, long runId, long last) {
        feeds.incrementAndGet();
        try {
            for (int poll = 0; !closed.get(); poll++) {
                if (poll % 60 == 0) {
                    // sends the headers at once, and notices a client that has gone away
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                }
                RunView run = runs.find(runId).orElseThrow();
                // decided before reading the rows, so a terminal run's rows are all visible below
                boolean complete = run.status() == RunStatus.COMPLETED && snapshots.count(runId) >= run.snapshotCount();
                boolean stopped = run.status() == RunStatus.ABORTED || run.status() == RunStatus.ERROR;
                for (RunSnapshotTaken row : snapshots.after(runId, last)) {
                    // listeners are async: hold back a row until the hours before it have arrived
                    long next = last < 0 ? 0 : (last / HOUR + 1) * HOUR;
                    if (!complete && !stopped && row.simTime() != next) {
                        break;
                    }
                    emitter.send(SseEmitter.event().id(Long.toString(row.simTime())).name("snapshot")
                            .data(JSON.writeValueAsString(row), MediaType.TEXT_PLAIN));
                    last = row.simTime();
                }
                if (complete || stopped) {
                    Map<String, Object> end = new LinkedHashMap<>();
                    end.put("runId", runId);
                    end.put("status", run.status().name());
                    end.put("outcome", run.outcome() == null ? null : run.outcome().name());
                    emitter.send(SseEmitter.event().name("end")
                            .data(JSON.writeValueAsString(end), MediaType.TEXT_PLAIN));
                    emitter.complete();
                    return;
                }
                Thread.sleep(250);
            }
        } catch (IOException | IllegalStateException e) {
            emitter.completeWithError(e); // the client went away
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (RuntimeException e) {
            emitter.completeWithError(e);
        } finally {
            feeds.decrementAndGet();
        }
    }
}
