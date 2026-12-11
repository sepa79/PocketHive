package io.pockethive.swarmcontroller.runtime;

import io.pockethive.manager.runtime.QueueStats;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * Responsibility: Carry one immutable Controller queue observation batch.
 * Must not: Refresh broker state or change the observation timestamp when reused.
 * Contract: RESP-CONTROLLER-CONTROL. The timestamp is the start of collection.
 */
public record SwarmQueueSnapshot(Instant sampledAt, Map<String, QueueStats> queues) {
  public SwarmQueueSnapshot {
    Objects.requireNonNull(sampledAt, "sampledAt");
    queues = Map.copyOf(queues);
  }
}
