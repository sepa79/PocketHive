package io.pockethive.manager.runtime;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * Responsibility: Represent one queue observation with its depth, consumer count and optional message age.
 * Must not: Infer broker availability from numeric values.
 * Contract: The status identifies whether the reading is measured, missing or unavailable.
 */
public record QueueStats(long depth, int consumers, OptionalLong oldestAgeSec, QueueObservationStatus observation) {

  public QueueStats(long depth, int consumers, OptionalLong oldestAgeSec) {
    this(depth, consumers, oldestAgeSec, QueueObservationStatus.OBSERVED);
  }

  public QueueStats {
    Objects.requireNonNull(observation, "observation");
    if (oldestAgeSec == null) {
      throw new IllegalArgumentException("oldestAgeSec must not be null");
    }
  }

  public static QueueStats missing() {
    return new QueueStats(0L, 0, OptionalLong.empty(), QueueObservationStatus.MISSING);
  }

  public boolean observed() {
    return observation == QueueObservationStatus.OBSERVED;
  }

  public static QueueStats unavailable() {
    return new QueueStats(0L, 0, OptionalLong.empty(), QueueObservationStatus.UNAVAILABLE);
  }

  public static QueueStats empty() {
    return new QueueStats(0L, 0, OptionalLong.empty());
  }
}
