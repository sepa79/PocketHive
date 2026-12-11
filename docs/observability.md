# Observability

## Buzz Panel

The Buzz panel aggregates REST and STOMP activity from both the Hive services and the UI.

1. Open the **Buzz** view in the UI header.
2. Use the **Source** and **Channel** dropdowns to filter entries.
3. Adjust the **Limit** field to control how many recent messages are retained.

Each entry displays its timestamp, origin, channel and payload to help operators trace system interactions.

## Runtime Logs

PocketHive does not run a central Loki/Log Aggregator pipeline. Services write
logs to container stdout/stderr, and product-owned tools read them on demand
through Orchestrator's runtime debug API:

- UI runtime inspector: bounded `Logs` action for workers and managers.
- PocketHive MCP: `runtime_tail_worker_logs`, backed by Orchestrator.
- REST: `POST /api/runtime/debug/resources/logs` as documented in
  `docs/ORCHESTRATOR-REST.md`.

The runtime debug path returns finite, redacted Docker/Swarm log reads. It is for
debugging current runtime state, not durable log retention.

For failure context, Orchestrator also listens to scoped
`event.alert.alert` messages with `data.level=error`. It captures the same
bounded, redacted runtime log tail and appends a separate Journal entry:

- `runtime-log-snapshot` when the scoped runtime can be read.
- `runtime-log-snapshot-unavailable` when the alert scope is missing,
  ambiguous, or the runtime log read fails.

Grafana lifecycle annotations include Swarm Controller lifecycle results and
recorded lifecycle outcomes. Results report the Controller's execution evidence.
Outcomes report the Orchestrator's decision. The Run Overview retains the
journal kind alongside the event so those records remain distinguishable.

Alert `logRef` stays `null` until PocketHive has a product-owned log reference
contract. Journal snapshots are diagnostic context, not a central log store.

## Product Metrics (ClickHouse)

PocketHive product metrics use the explicit metrics adapter and are stored in
ClickHouse. Runtime targets must declare one adapter (`CLICKHOUSE` for active
metrics, or an explicit disabled/test state for targets that intentionally do
  not publish metrics). Do not add a secondary metrics backend as a silent fallback.

- **Storage.** Aggregate service metrics are written to `ph_metrics_samples`.
  The table stores `eventTime`, `swarmId`, `runId`, `role`, `instance`,
  `metricName`, `metricKind`, `statistic`, `value`, `unit`, and bounded
  `labels`. The ClickHouse schema enforces a 30-day TTL.
- **Service wiring.** Active runtimes set `POCKETHIVE_METRICS_ADAPTER=CLICKHOUSE`
  together with explicit ClickHouse settings:
  `POCKETHIVE_METRICS_CLICKHOUSE_ENDPOINT`,
  `POCKETHIVE_METRICS_CLICKHOUSE_TABLE`, credentials when required, batching,
  timeout, buffer, and label-bound settings. Identity fields
  (`POCKETHIVE_METRICS_SWARM_ID`, `POCKETHIVE_METRICS_RUN_ID`,
  `POCKETHIVE_METRICS_ROLE`, `POCKETHIVE_METRICS_INSTANCE`) must be explicit for
  swarm-scoped components.
- **Semantics.** Counters are stored as cumulative samples; dashboards compute
  rates from the difference between the first and last sample in each time
  bucket. Timers store `COUNT` and `SUM` samples where applicable; gauges store
  current `VALUE` snapshots.
- **Bounds.** Label count, key length, and value length are rejected at the
  ClickHouse metrics sink boundary. Rejected samples are skipped individually
  and logged so one bad meter does not stop a full publish cycle.
- **Agent access.** The removed Node MCP `metrics_query` tool is not carried
  forward. It remains `BLOCKED_BY_MISSING_OWNER_API` in
  `docs/mcp/NODE_TOOL_MIGRATION_LEDGER.md` until PocketHive publishes an owned
  metrics read-model API. The Java MCP does not query Grafana, ClickHouse, or a
  local database as a fallback.

## Queue depth snapshots

Raw worker `status-full` events may include `data.io.work.queueStats`, keyed by
queue name. This is not a root envelope field or a REST
`SwarmStateView.observation.workers[]` / `bees[]` field. Each entry surfaces the
latest broker snapshot for that queue:

- `depth` — current message count in the queue.
- `consumers` — number of active consumers bound to the queue.
- `oldestAgeSec` (optional) — age, in seconds, of the oldest message when the broker exposes it.

Operators can correlate these numbers with raw worker `data.io.work.queues` and
Controller `data.context.bindings` (REST `observation.bindings`) to understand
which bindings map to a growing backlog. Queue statistics are full-only, not
delta fields. Empty or unavailable stats simply omit `data.io.work.queueStats`.

The Swarm Controller publishes run-scoped broker observations to
`ph_metrics_samples` as `ph_swarm_queue_observation`. A confirmed queue
observation carries `labels['status']='observed'` and a ready-message depth.
A broker-confirmed missing queue carries status `missing`. A failed broker probe carries status `unavailable`. The dashboard
withholds depth for missing, stale, and conflicting observations. The optional
`ph_swarm_queue_observation_oldest_age_seconds` uses the same observation
timestamp. Full status and dashboard publication share the controller's
timestamped broker observation. The legacy gauges report zero depth and
consumers for a confirmed absent queue and retain their previous readings on
a failed probe. Grafana uses the explicit status of each observation.

The Controller also samples the lifecycle-owned set of expected postprocessors
as `ph_swarm_postprocessor_roster` for each run. Each complete snapshot has a
header and one `member` sample per expected worker at the same timestamp and
with the same expected count. Its `epoch` label identifies the Controller
process. Partial snapshots cannot establish coverage.
Only a stable, running roster can establish coverage of a completed TPS bucket.
A zero also requires stable, bracketing postprocessor hop counts for every
expected worker with the same `ph_counter_epoch`, with no contradictory processor-call counts. Workload transitions,
restarts, degraded telemetry, and missing brackets can prevent confirmation.
Grafana uses the selected range end as its evidence cutoff.

## Postprocessor ClickHouse tx-outcomes sink

Per-transaction postprocessor observability relies on the ClickHouse
tx-outcomes sink. Transaction-level analysis (latency tails, success ratios,
error mixes, segment drill-downs) should be done from `ph_tx_outcome_v2`.
Aggregated service metrics for runtime dashboards are stored in
`ph_metrics_samples`. The bundled Grafana transaction dashboards target
`ph_tx_outcome_v2` only. The legacy `ph_tx_outcome_v1` table is no longer
created for fresh ClickHouse volumes; when it exists in an old volume, treat it
as read-only historical source data for migration and benchmark work.

For wide time ranges, prefer the long-term RTT dashboard. It requires selecting one `swarmId` first, uses hourly-or-coarser buckets, and avoids high-cardinality `swarm/callId/businessCode` time-series fan-out except for bounded drill-down tables.

## Buffer Guard runbook

1. **Confirm prerequisites**
   - Controller feature flag `POCKETHIVE_CONTROL_PLANE_SWARM_CONTROLLER_FEATURES_BUFFER_GUARD_ENABLED` must be `true` (default).
   - The active scenario must define `trafficPolicy.bufferGuard.enabled: true` and point `queueAlias` at the queue you want to regulate (e.g., `moderator-a-out`).
2. **Watch the guard gauges**
   - Depth: `metricName = 'ph_swarm_buffer_guard_depth'` in
     `ph_metrics_samples` — moving average of the guarded queue.
   - Target/min/max: `ph_swarm_buffer_guard_target` and
     `ph_swarm_queue_depth` for queue-depth context.
   - Rate override: `ph_swarm_buffer_guard_rate_per_sec` — the last rate pushed
     to the producer role.
   - State: `ph_swarm_buffer_guard_state` — numeric code (0=disabled, 1=steady,
     2=prefill, 3=filling, 4=draining, 5=backpressure).
   - Dashboards should plot depth vs. target and rate vs. time for each guarded
     swarm using `swarmId` and `labels['queue']`.
3. **Inspect logs**
   - Set `io.pockethive.swarmcontroller.guard` to `INFO` (already defaulted in `logback-spring.xml`) to view lines such as:
     - `Buffer guard [moderator-a-out] state -> DRAINING (...)`
     - `Buffer guard [moderator-a-out] adjusting generator rate 40.0 -> 28.5 (...)`
   - Suppress noisy `[CTRL]` logs by keeping the root `io.pockethive` logger at `WARN`.
4. **Runbook actions**
   - **Target drifting low/high**: adjust `targetDepth` and the `[minDepth, maxDepth]` window in the scenario; redeploy/restart the swarm.
   - **Guard thrashing**: widen the min/max bracket or reduce `adjust.maxIncreasePct` / `maxDecreasePct`.
   - **Backpressure events**: verify the downstream queue alias and thresholds (`highDepth`, `recoveryDepth`, `moderatorReductionPct`). If backpressure toggles constantly, raise the thresholds or add more capacity downstream.
   - **No guard activity**: check the scenario config was applied (UI component detail shows `trafficPolicy.bufferGuard`) and ensure the guarded queue name resolves via `properties.queueName(queueAlias)`; the controller logs a warning if the alias is invalid.
5. **Grafana panels**
   - Create a template variable for `swarm` and `queue`.
   - Panel 1: Line chart showing `ph_swarm_buffer_guard_depth` vs. `ph_swarm_buffer_guard_target`.
   - Panel 2: Rate overrides (`ph_swarm_buffer_guard_rate_per_sec`) alongside the current generator rate (from worker metrics) to spot divergence.
   - Panel 3: State transitions using `ph_swarm_buffer_guard_state` (use thresholds/legend for state labels).
