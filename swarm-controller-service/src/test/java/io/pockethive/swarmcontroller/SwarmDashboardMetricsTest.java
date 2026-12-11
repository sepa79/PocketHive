package io.pockethive.swarmcontroller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.pockethive.manager.runtime.QueueStats;
import io.pockethive.observability.metrics.PocketHiveMetricsProperties;
import io.pockethive.sink.clickhouse.metrics.ClickHouseMetricSample;
import io.pockethive.sink.clickhouse.metrics.ClickHouseMetricSampleSink;
import io.pockethive.swarm.model.lifecycle.Target;
import io.pockethive.swarm.model.lifecycle.WorkloadState;
import io.pockethive.swarmcontroller.runtime.SwarmQueueSnapshot;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class SwarmDashboardMetricsTest {

  @Test
  void publishesAuthoritativeRosterAndDistinctQueueObservations() {
    SwarmLifecycle lifecycle = mock(SwarmLifecycle.class);
    when(lifecycle.getWorkloadState()).thenReturn(WorkloadState.RUNNING);
    when(lifecycle.expectedWorkers()).thenReturn(List.of(
        new Target("postprocessor", "pp-2"), new Target("processor", "processor"),
        new Target("postprocessor", "pp-1")));
    Instant sampledAt = Instant.parse("2026-01-01T00:00:00Z");
    when(lifecycle.snapshotQueueStats()).thenReturn(new SwarmQueueSnapshot(sampledAt, Map.of(
        "backlog", new QueueStats(3, 1, OptionalLong.of(8)),
        "empty", QueueStats.empty(),
        "missing", QueueStats.missing(),
        "offline", QueueStats.unavailable())));

    var identity = new PocketHiveMetricsProperties();
    identity.setSwarmId("synthetic-swarm");
    identity.setRunId("synthetic-run");
    identity.setRole("swarm-controller");
    identity.setInstance("controller");
    var sink = new RecordingSink();
    var factory = new StaticListableBeanFactory(Map.of("sink", sink, "identity", identity));
    var publisher = new SwarmDashboardMetrics(lifecycle,
        factory.getBeanProvider(ClickHouseMetricSampleSink.class),
        factory.getBeanProvider(PocketHiveMetricsProperties.class));

    publisher.publish();

    assertThat(sink.samples).allMatch(sample -> sample.runId().equals("synthetic-run"));
    var roster = sink.samples.stream().filter(s -> s.metricName().equals("ph_swarm_postprocessor_roster"))
        .toList();
    assertThat(roster).hasSize(3).allSatisfy(sample -> {
      assertThat(sample.labels()).containsEntry("state", "running").containsKey("epoch");
      assertThat(sample.value()).isEqualTo(2);
      assertThat(sample.eventTime()).isEqualTo(roster.getFirst().eventTime());
    });
    assertThat(roster.stream().map(sample -> sample.labels().getOrDefault("member", "header")))
        .containsExactly("header", "pp-1", "pp-2");
    assertThat(queue(sink, "empty").labels()).containsEntry("status", "observed");
    assertThat(queue(sink, "empty").eventTime()).isEqualTo(sampledAt);
    assertThat(queue(sink, "missing").labels()).containsEntry("status", "missing");
    assertThat(queue(sink, "offline").labels()).containsEntry("status", "unavailable");
    assertThat(sink.samples).anySatisfy(sample -> {
      assertThat(sample.metricName()).isEqualTo("ph_swarm_queue_observation_oldest_age_seconds");
      assertThat(sample.eventTime()).isEqualTo(queue(sink, "backlog").eventTime());
      assertThat(sample.value()).isEqualTo(8);
    });
  }

  private static ClickHouseMetricSample queue(RecordingSink sink, String queue) {
    return sink.samples.stream()
        .filter(s -> s.metricName().equals("ph_swarm_queue_observation") && queue.equals(s.labels().get("queue")))
        .findFirst().orElseThrow();
  }

  private static final class RecordingSink implements ClickHouseMetricSampleSink {
    private final List<ClickHouseMetricSample> samples = new ArrayList<>();

    @Override public void write(ClickHouseMetricSample sample) { samples.add(sample); }
    @Override public void flush() {}
    @Override public void close() {}
  }
}
