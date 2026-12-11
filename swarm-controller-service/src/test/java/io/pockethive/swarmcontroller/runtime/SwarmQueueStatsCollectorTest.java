package io.pockethive.swarmcontroller.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.pockethive.manager.ports.QueueStatsPort;
import io.pockethive.manager.runtime.QueueStats;
import io.pockethive.swarmcontroller.infra.amqp.SwarmQueueMetrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class SwarmQueueStatsCollectorTest {

  @Test
  void collectsEveryResolvedQueueAndUpdatesItsMatchingMetrics() {
    QueueStatsPort queueStats = mock(QueueStatsPort.class);
    SwarmQueueMetrics queueMetrics = mock(SwarmQueueMetrics.class);
    QueueStats inputStats = new QueueStats(5, 2, OptionalLong.of(17));
    QueueStats outputStats = QueueStats.empty();
    when(queueStats.getQueueStats("selected.input")).thenReturn(inputStats);
    when(queueStats.getQueueStats("selected.output")).thenReturn(outputStats);
    SwarmQueueStatsCollector collector = new SwarmQueueStatsCollector(
        queueStats, queueMetrics, Duration.ofSeconds(10));

    Map<String, QueueStats> snapshot = collector.snapshot(
        new io.pockethive.rabbit.work.RabbitWorkTopologyResolver(new io.pockethive.rabbit.api.RabbitResourceNames(),
            swarm -> new io.pockethive.rabbit.api.RabbitWorkTopologySettings("selected", "selected.hive"))
            .resolve("swarm-1", new LinkedHashSet<>(java.util.List.of("input", "output")))).queues();

    assertThat(snapshot).containsExactlyInAnyOrderEntriesOf(Map.of(
        "selected.input", inputStats,
        "selected.output", outputStats));
    verify(queueMetrics).update("selected.input", inputStats);
    verify(queueMetrics).update("selected.output", outputStats);
  }

  @Test
  void reusesOneTimestampAndPreservesLegacyGaugeOnFailedRefresh() {
    QueueStatsPort queueStats = mock(QueueStatsPort.class);
    SwarmQueueMetrics queueMetrics = mock(SwarmQueueMetrics.class);
    Clock clock = mock(Clock.class);
    Instant start = Instant.parse("2026-01-01T00:00:00Z");
    when(clock.instant()).thenReturn(start, start.plusSeconds(1), start.plusSeconds(10), start.plusSeconds(11));
    when(queueStats.getQueueStats("selected.input"))
        .thenReturn(QueueStats.missing())
        .thenThrow(new IllegalStateException("broker unavailable"))
        .thenReturn(QueueStats.empty());
    var topology = new io.pockethive.rabbit.work.RabbitWorkTopologyResolver(
        new io.pockethive.rabbit.api.RabbitResourceNames(),
        swarm -> new io.pockethive.rabbit.api.RabbitWorkTopologySettings("selected", "selected.hive"))
        .resolve("swarm-1", java.util.Set.of("input"));
    var collector = new SwarmQueueStatsCollector(queueStats, queueMetrics, Duration.ofSeconds(10), clock);

    var initial = collector.snapshot(topology);
    assertThat(initial.sampledAt()).isEqualTo(start);
    assertThat(collector.snapshot(topology)).isSameAs(initial);
    verify(queueStats).getQueueStats("selected.input");

    var unavailable = collector.snapshot(topology);
    assertThat(unavailable.sampledAt()).isEqualTo(start.plusSeconds(10));
    assertThat(unavailable.queues()).containsEntry("selected.input", QueueStats.unavailable());
    verify(queueMetrics).update("selected.input", QueueStats.missing());
    org.mockito.Mockito.verifyNoMoreInteractions(queueMetrics);

    collector.invalidate();
    var measured = collector.snapshot(topology);
    assertThat(measured.queues()).containsEntry("selected.input", QueueStats.empty());
    verify(queueMetrics).update("selected.input", QueueStats.empty());
  }
}
