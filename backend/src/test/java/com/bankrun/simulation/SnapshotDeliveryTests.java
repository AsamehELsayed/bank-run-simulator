package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.metrics.internal.MetricSnapshotRepository;
import com.bankrun.metrics.internal.SnapshotRedelivery;
import com.bankrun.metrics.web.RunStreamController;
import com.bankrun.simulation.internal.engine.RunEngine;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "bankrun.metrics.stream-timeout=2s")
class SnapshotDeliveryTests {

	@LocalServerPort
	int port;

	@Autowired
	private RunEngine engine;
	@Autowired
	private ScenarioRepository scenarios;
	@Autowired
	private SimRunRepository runRows;
	@Autowired
	private SnapshotRedelivery redelivery;
	@Autowired
	private RunStreamController streams;
	@MockitoSpyBean
	private MetricSnapshotRepository snapshots;

	private static void await(BooleanSupplier condition) throws InterruptedException {
		for (int i = 0; i < 200 && !condition.getAsBoolean(); i++) {
			Thread.sleep(50);
		}
		assertThat(condition.getAsBoolean()).isTrue();
	}

	@Test
	void aSnapshotLostByTheListenerIsRedelivered() throws Exception {
		doThrow(new IllegalStateException("database unavailable")).when(AopTestUtils.<MetricSnapshotRepository>getUltimateTargetObject(snapshots))
				.insertIfAbsent(any());
		long id = SimulationFixtures.run(engine, scenarios, runRows, "CALM", 7L, 100, 1);
		Thread.sleep(1_000);
		assertThat(snapshots.count(id)).isZero();
		reset(AopTestUtils.<MetricSnapshotRepository>getUltimateTargetObject(snapshots));

		redelivery.resubmitOlderThan(Duration.ZERO);

		await(() -> snapshots.count(id) == 2);
	}

	@Test
	void theStreamThreadStopsWhenTheEmitterTimesOut() throws Exception {
		long queued = SimulationFixtures.queue(scenarios, runRows, "CALM", 8L, 100, 1);
		HttpResponse<InputStream> response = HttpClient.newHttpClient().send(
				HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/runs/" + queued + "/stream"))
						.build(),
				HttpResponse.BodyHandlers.ofInputStream());
		await(() -> streams.activeFeeds() == 1);
		response.body().close();

		await(() -> streams.activeFeeds() == 0);
		runRows.markError(queued);
	}
}
