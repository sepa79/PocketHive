package io.pockethive.swarmcontroller;

import io.pockethive.observability.metrics.PocketHiveMetricsProperties;
import io.pockethive.sink.clickhouse.metrics.ClickHouseMetricKind;
import io.pockethive.sink.clickhouse.metrics.ClickHouseMetricSample;
import io.pockethive.sink.clickhouse.metrics.ClickHouseMetricSampleSink;
import io.pockethive.sink.clickhouse.metrics.ClickHouseMetricStatistic;
import io.pockethive.swarm.model.BeeRoles;
import io.pockethive.swarm.model.lifecycle.Target;
import io.pockethive.swarm.model.lifecycle.WorkloadState;
import io.pockethive.swarmcontroller.runtime.SwarmQueueSnapshot;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/**
 * Responsibility: Publish run-scoped postprocessor rosters and queue observations to ClickHouse.
 * Must not: Probe the broker directly, manage legacy gauges, or infer workload activity.
 * Contract: RESP-CONTROLLER-CONTROL — docs/architecture/runtime-responsibilities.md#resp-controller-control.
 * Queue samples retain the lifecycle snapshot timestamp, including when a full-status read collected it.
 */
@Component
final class SwarmDashboardMetrics {

  private static final Logger log = LoggerFactory.getLogger(SwarmDashboardMetrics.class);
  private final SwarmLifecycle lifecycle;
  private final ObjectProvider<ClickHouseMetricSampleSink> sinks;
  private final ObjectProvider<PocketHiveMetricsProperties> identities;
  private final String epoch = UUID.randomUUID().toString();

  SwarmDashboardMetrics(
      SwarmLifecycle lifecycle,
      ObjectProvider<ClickHouseMetricSampleSink> sinks,
      ObjectProvider<PocketHiveMetricsProperties> identities) {
    this.lifecycle = lifecycle;
    this.sinks = sinks;
    this.identities = identities;
  }

  @Bean(defaultCandidate = false)
  static ThreadPoolTaskScheduler dashboardObservationScheduler() {
    var scheduler = new ThreadPoolTaskScheduler();
    scheduler.setThreadNamePrefix("pockethive-dashboard-observations-");
    return scheduler;
  }

  @Scheduled(fixedDelayString = "${pockethive.metrics.publish-interval:10s}",
      scheduler = "dashboardObservationScheduler")
  void publish() {
    ClickHouseMetricSampleSink sink = sinks.getIfAvailable();
    if (sink == null) {
      return;
    }
    PocketHiveMetricsProperties identity = identities.getObject();
    try {
      publishRoster(sink, identity);
    } catch (Exception failure) {
      log.warn("Failed to publish dashboard roster for swarm {}", identity.getSwarmId(), failure);
    }
    try {
      publishQueues(sink, identity);
    } catch (Exception failure) {
      log.warn("Failed to publish dashboard queue observations for swarm {}", identity.getSwarmId(), failure);
    }
    try {
      sink.flush();
    } catch (Exception failure) {
      log.warn("Failed to flush dashboard metrics for swarm {}", identity.getSwarmId(), failure);
    }
  }

  private void publishRoster(ClickHouseMetricSampleSink sink, PocketHiveMetricsProperties identity)
      throws Exception {
    Instant sampledAt = Instant.now();
    WorkloadState before = lifecycle.getWorkloadState();
    var workers = lifecycle.expectedWorkers().stream()
        .filter(target -> BeeRoles.POSTPROCESSOR.equals(target.role()))
        .map(Target::instance)
        .sorted()
        .distinct()
        .toList();
    boolean running = before == WorkloadState.RUNNING && lifecycle.getWorkloadState() == before;
    Map<String, String> labels = Map.of("epoch", epoch, "state", running ? "running" : "transition",
        "ph_observed_through_ms", Long.toString(Instant.now().toEpochMilli() + 1));
    write(sink, identity, sampledAt, "ph_swarm_postprocessor_roster", workers.size(), "workers", labels);
    for (String worker : workers) {
      Map<String, String> member = new HashMap<>(labels);
      member.put("member", worker);
      write(sink, identity, sampledAt, "ph_swarm_postprocessor_roster", workers.size(), "workers", member);
    }
  }

  private void publishQueues(ClickHouseMetricSampleSink sink, PocketHiveMetricsProperties identity)
      throws Exception {
    SwarmQueueSnapshot snapshot = lifecycle.snapshotQueueStats();
    Instant sampledAt = snapshot.sampledAt();
    for (var entry : snapshot.queues().entrySet()) {
      String queue = entry.getKey();
      var stats = entry.getValue();
      write(sink, identity, sampledAt, "ph_swarm_queue_observation", stats.depth(), "messages",
          Map.of("queue", queue, "status", stats.observation().name().toLowerCase(Locale.ROOT)));
      if (stats.observed() && stats.oldestAgeSec().isPresent()) {
        write(sink, identity, sampledAt, "ph_swarm_queue_observation_oldest_age_seconds",
            stats.oldestAgeSec().getAsLong(), "seconds", Map.of("queue", queue));
      }
    }
  }

  private static void write(ClickHouseMetricSampleSink sink, PocketHiveMetricsProperties identity,
      Instant sampledAt, String metric, double value, String unit, Map<String, String> labels)
      throws Exception {
    sink.write(new ClickHouseMetricSample(sampledAt, identity.getSwarmId(), identity.getRunId(),
        identity.getRole(), identity.getInstance(), metric, ClickHouseMetricKind.GAUGE,
        ClickHouseMetricStatistic.VALUE, value, unit, labels));
  }
}
