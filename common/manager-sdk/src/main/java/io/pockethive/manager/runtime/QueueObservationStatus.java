package io.pockethive.manager.runtime;

/**
 * Responsibility: Classify the result of reading a queue.
 * Must not: Imply a measured depth when the queue is missing or the probe failed.
 * Contract: OBSERVED carries broker measurements, MISSING indicates confirmed absence,
 * and UNAVAILABLE indicates a failed observation.
 */
public enum QueueObservationStatus {
  OBSERVED,
  MISSING,
  UNAVAILABLE
}
