package io.pockethive.postprocessor;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.pockethive.sink.clickhouse.ClickHouseInsert;
import io.pockethive.sink.clickhouse.ClickHouseJsonEachRowTransport;
import io.pockethive.sink.clickhouse.ClickHouseSinkProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Responsibility: Serialize and buffer transaction outcomes and flush pending batches during traffic and idle periods.
 * Must not: Construct ClickHouse HTTP requests, credentials or INSERT destinations.
 * Contract: RESP-CLICKHOUSE-INSERT — docs/architecture/runtime-responsibilities.md#resp-clickhouse-insert.
 */
@Component
class ClickHouseTxOutcomeSink implements TxOutcomeSink {

  private static final Logger log = LoggerFactory.getLogger(ClickHouseTxOutcomeSink.class);

  private final ClickHouseSinkProperties properties;
  private final ObjectMapper objectMapper;
  private final ClickHouseJsonEachRowTransport transport;
  private final ArrayDeque<String> buffer = new ArrayDeque<>();
  private final AtomicLong lastFlushAtMs = new AtomicLong();
  private final ReentrantLock flushLock = new ReentrantLock();
  private ScheduledExecutorService flushTimer;

  ClickHouseTxOutcomeSink(ClickHouseSinkProperties properties, ObjectMapper objectMapper) {
    this.properties = Objects.requireNonNull(properties, "properties");
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    this.transport = new ClickHouseJsonEachRowTransport(properties);
  }

  @PostConstruct
  void startFlushTimer() {
    if (!properties.configured()) {
      return;
    }
    long interval = flushIntervalMs();
    flushTimer = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("pockethive-clickhouse-outcome-flush").factory());
    flushTimer.scheduleWithFixedDelay(this::flushOnTimer, interval, interval, TimeUnit.MILLISECONDS);
  }

  @Override
  public TxOutcomeSinkMode mode() {
    return TxOutcomeSinkMode.CLICKHOUSE_V2;
  }

  @Override
  public void write(TxOutcomeEvent event) throws Exception {
    if (!properties.configured()) {
      throw new IllegalStateException("ClickHouse sink is enabled but endpoint/table is not configured");
    }

    int maxBuffered = Math.max(1, properties.getMaxBufferedEvents());
    String line = objectMapper.writeValueAsString(event);
    int count;
    synchronized (buffer) {
      if (buffer.size() >= maxBuffered) {
        throw new ClickHouseTxOutcomeBufferFullException(
            "ClickHouse tx-outcome buffer is full: maxBufferedEvents=" + maxBuffered);
      }
      buffer.addLast(line);
      count = buffer.size();
    }

    if (count >= batchSize() || System.currentTimeMillis() - lastFlushAtMs.get() >= flushIntervalMs()) {
      flush();
    }
  }

  void flush() throws Exception {
    if (flushLock.tryLock()) {
      try {
        flushPending();
      } finally {
        flushLock.unlock();
      }
    }
  }

  private void flushOnTimer() {
    try {
      flush();
    } catch (Exception failure) {
      log.warn("Failed to flush buffered ClickHouse transaction outcomes", failure);
    }
  }

  @PreDestroy
  void flushOnShutdown() {
    if (flushTimer != null) {
      flushTimer.shutdown();
    }
    flushLock.lock();
    try {
      flushPending();
    } catch (Exception failure) {
      log.warn("Failed to flush buffered ClickHouse transaction outcomes on shutdown", failure);
    } finally {
      flushLock.unlock();
    }
  }

  private void flushPending() throws Exception {
    int pending;
    synchronized (buffer) {
      pending = buffer.size();
    }
    if (pending == 0) {
      return;
    }

    int batchSize = batchSize();
    ClickHouseInsert insert = transport.prepareInsert();
    while (pending > 0) {
      int count = Math.min(batchSize, pending);
      var lines = new ArrayList<String>(count);
      synchronized (buffer) {
        var queued = buffer.iterator();
        for (int i = 0; i < count; i++) {
          lines.add(queued.next());
        }
      }
      // Acknowledge only batches ClickHouse accepted. In-flight rows still count toward capacity.
      insert.write(lines);
      synchronized (buffer) {
        for (int i = 0; i < count; i++) {
          buffer.removeFirst();
        }
      }
      pending -= count;
    }
    lastFlushAtMs.set(System.currentTimeMillis());
  }

  private int batchSize() {
    return Math.max(1, properties.getBatchSize());
  }

  private long flushIntervalMs() {
    return Math.max(1, properties.getFlushIntervalMs());
  }
}
