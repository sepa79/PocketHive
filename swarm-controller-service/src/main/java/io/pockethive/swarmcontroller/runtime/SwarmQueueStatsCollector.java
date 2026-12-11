package io.pockethive.swarmcontroller.runtime;

import io.pockethive.manager.ports.QueueStatsPort;
import io.pockethive.manager.runtime.QueueObservationStatus;
import io.pockethive.manager.runtime.QueueStats;
import io.pockethive.swarmcontroller.infra.amqp.SwarmQueueMetrics;
import io.pockethive.topology.work.ResolvedWorkTopology;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Responsibility: Own Controller queue observations and project them to legacy gauges.
 * Must not: Declare or delete queues, derive lifecycle state, or interpret scenario plans.
 * Contract: RESP-CONTROLLER-CONTROL — docs/architecture/runtime-responsibilities.md#resp-controller-control.
 * The lifecycle serializes calls with topology changes. A snapshot holds one observation per
 * resolved input address and is reused for the configured interval while the topology is unchanged.
 */
public final class SwarmQueueStatsCollector {

  private static final Logger log = LoggerFactory.getLogger(SwarmQueueStatsCollector.class);

  private final QueueStatsPort queueStats;
  private final SwarmQueueMetrics queueMetrics;
  private final Duration publishInterval;
  private final Clock clock;
  private ResolvedWorkTopology sampledTopology;
  private SwarmQueueSnapshot latest;

  public SwarmQueueStatsCollector(
      QueueStatsPort queueStats,
      SwarmQueueMetrics queueMetrics,
      Duration publishInterval) {
    this(queueStats, queueMetrics, publishInterval, Clock.systemUTC());
  }

  SwarmQueueStatsCollector(
      QueueStatsPort queueStats,
      SwarmQueueMetrics queueMetrics,
      Duration publishInterval,
      Clock clock) {
    this.queueStats = Objects.requireNonNull(queueStats, "queueStats");
    this.queueMetrics = Objects.requireNonNull(queueMetrics, "queueMetrics");
    this.publishInterval = Objects.requireNonNull(publishInterval, "publishInterval");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  void invalidate() {
    sampledTopology = null;
    latest = null;
  }

  public SwarmQueueSnapshot snapshot(ResolvedWorkTopology topology) {
    Objects.requireNonNull(topology, "topology");
    Instant now = clock.instant();
    if (latest != null && topology.equals(sampledTopology) && !now.isBefore(latest.sampledAt())
        && now.isBefore(latest.sampledAt().plus(publishInterval))) {
      return latest;
    }
    Set<String> queueNames = new LinkedHashSet<>(topology.channels().size());
    topology.channels().values().stream().map(channel -> channel.inputAddress()).forEach(queueNames::add);
    Map<String, QueueStats> snapshot = new LinkedHashMap<>(queueNames.size());
    for (String queueName : queueNames) {
      QueueStats stats = observe(queueName);
      snapshot.put(queueName, stats);
      if (stats.observation() != QueueObservationStatus.UNAVAILABLE) {
        queueMetrics.update(queueName, stats);
      }
    }
    latest = new SwarmQueueSnapshot(now, snapshot);
    sampledTopology = topology;
    return latest;
  }

  private QueueStats observe(String queueName) {
    try {
      return queueStats.getQueueStats(queueName);
    } catch (RuntimeException failure) {
      log.warn("Failed to observe Work queue {}", queueName, failure);
      return QueueStats.unavailable();
    }
  }
}
