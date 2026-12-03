# Production Load Pack MCP Spec

Status: draft concept

Scope: MCP only

Audience: stakeholders, novice users, maintainers, AI agents

This proposal describes a future capability. The
[PocketHive MCP contract](../mcp/README.md) defines the tools available today.

## 1. Goal And Bounds

Goal: run a repeatable group of background scenarios to create production-like noise. MCP coordinates the pack. Orchestrator still owns create/start/stop/remove lifecycle.

Hard bounds:

- Use the [Orchestrator REST lifecycle](../ORCHESTRATOR-REST.md).
- Read the Scenario Manager catalogue and validate against the
  [Scenario Bundle REST contract](../scenarios/SCENARIO_MANAGER_BUNDLE_REST.md).
- Scenario bundles own scenario definitions.
- Pack tools accept explicit profile selections and derive swarm IDs.
  UI changes and direct AMQP lifecycle calls are outside this proposal.

## 2. Startup

Run the proposed tools in the Java 21 PocketHive MCP service. Clients
connect through the environment's public `/mcp` ingress using Streamable HTTP.
The server reads scenario metadata through the configured owner service. Pack
configuration requires an explicit source and remains separate from client
startup. Dependency failures use the existing MCP error contract.

## 3. Config

```text
scenarios/
  bundles/<scenarioId>/
  collections/<collectionId>/
    collection.yaml
    load-profiles/<loadProfileId>.yaml
    runner-profiles/<runnerProfileId>.yaml
```

```yaml
# collection.yaml
version: 1
id: production-load-pack
name: Production Load Pack
allowedLoadProfiles: [production-noise]
allowedRunnerProfiles: [local]
---
# load-profiles/production-noise.yaml
version: 1
id: production-noise
scenarios:
  - scenarioId: db-query-postgres-smoke
    scenarioAlias: db-query
    sutId: postgres-local
    variablesProfileId: local
    autoPullImages: false
    networkMode: DIRECT
    networkProfileId: null
---
# runner-profiles/local.yaml
version: 1
id: local
maxParallelRequests: 1
healthWaitTimeoutMs: 300000
operationWaitTimeoutMs: 300000
failureMode: CONTINUE_AND_REPORT
```

Rules:

- IDs use lowercase slug chars: `a-z`, `0-9`, `-`.
- `collection.id`, profile `id`, `scenarioAlias`: max `32`; visible ID budget: `collectionId + loadProfileId + scenarioAlias <= 65`; final `swarmId <= 80`.
- `allowedLoadProfiles` / `allowedRunnerProfiles` are allowlists, not auto-run lists.
- MCP runs only requested `loadProfileId`; no load profile default.
- Require `runnerProfileId` in every pack selection.
- profile file `id` must match requested/listed ID.
- `scenarioAlias` unique per load profile.
- `sutId` and `variablesProfileId` required for MVP.
- Every scenario entry declares image-pull and network settings explicitly.
  Validate them using the Orchestrator create contract, including the nullable
  network profile field.
- runner settings control MCP wait/parallelism only.
- `failureMode`: `FAIL_FAST` or `CONTINUE_AND_REPORT`.

Mutating tool input:

```json
{
  "collectionId": "production-load-pack",
  "loadProfileId": "production-noise",
  "runnerProfileId": "local"
}
```

## 4. Generated Swarm ID

Format:

```text
<collectionId>-<loadProfileId>-<scenarioAlias>-<hash12>
```

Example:

```text
production-load-pack-production-noise-db-query-32ddbcbe9791
```

`hash12` = first 12 SHA-256 hex chars of:

```text
<collectionId>|<loadProfileId>|<scenarioId>|<scenarioAlias>|<sutId>|<variablesProfileId>
```

No normal truncation. Overlong result rejects config.

## 5. MCP Tools

The names below are proposed. The existing MCP catalogue owns environment
status, scenario inspection and Scenario Manager authoring tools. Reuse those
capabilities for diagnosis and repair.

| Proposed tool | Purpose |
| --- | --- |
| `pack_validate_config` | Validate selected pack configuration without remote calls. |
| `pack_validate` | Check profiles, scenario IDs, SUT IDs and variable profile IDs. |
| `pack_preflight` | Validate and show the exact plan and generated swarm IDs. |
| `pack_create` | Create missing swarms in the reviewed plan. |
| `pack_start` | Create missing swarms, wait for readiness and start them. |
| `pack_stop` | Stop swarms in the reviewed plan. |
| `pack_remove` | Remove swarms after explicit approval for the affected targets. |
| `pack_status` | Read resolved swarm IDs, outcomes and the pack run manifest. |

The proposed success payload contains `status`, `packRunId`, `summary`,
`items[]`, `errors[]` and `fixes[]`. A status read can include previously
recorded partial failures. Tool refusals and failed mutations use the MCP
error contract. Finalize the schemas in the canonical Java tool descriptors
before implementation.

## 6. Validation

`pack_validate` rejects before mutation when selected profiles are missing/not allowed, profile `id` mismatches requested ID, `scenarioId` is absent/defunct in `/api/templates`, `sutId` does not exist for scenario, or `variablesProfileId` does not resolve for `(scenarioId, sutId)`. Failures identify the affected scenario and field for inspection or repair through the existing Scenario Manager tools.

Possible preflight finding inside the proposed plan payload:

```json
{
  "code": "PACK_SUT_NOT_FOUND",
  "path": "loadProfile.scenarios[0].sutId",
  "message": "SUT 'postgres-local' was not found for scenario 'db-query-postgres-smoke'.",
  "fix": "Choose a listed SUT or add the missing bundle SUT."
}
```

## 7. Agentic And Runtime Safety

Flow: `Intent -> Validate -> Preflight -> Execute -> Observe -> Record -> Report`.

Rules: AI states intent before mutation; MCP shows exact plan before action; MCP observes Orchestrator outcomes; unknown outcomes are reconciled against Orchestrator before resubmission with the same idempotency key; MCP never swaps scenario, SUT, profile, runner, or adapter; MCP never auto-removes failed swarms; remove shows affected swarms first.

Each new mutating call creates a `packRunId`. Resuming the same operation
reuses that pack run and its idempotency keys. After creation, record the
Orchestrator `runId` for each swarm and use that exact run identity for
subsequent lifecycle operations. Reject a generated ID already occupied by a
swarm outside the plan.

Store manifests in the environment's explicitly configured runtime storage.
Keep run manifests, operational data and test results out of the repository
and GitHub.

Manifest item:

```json
{
  "scenarioId": "db-query-postgres-smoke",
  "scenarioAlias": "db-query",
  "swarmId": "production-load-pack-production-noise-db-query-32ddbcbe9791",
  "runId": "example-run-id",
  "status": "STARTED",
  "correlationIds": ["..."],
  "idempotencyKeys": ["..."]
}
```

Runtime safety: no secrets in manifests; no success unless Orchestrator proves success; one active mutation per `collectionId + loadProfileId`; lock conflict returns `PACK_LOCKED`; partial failure never reports success; `CONTINUE_AND_REPORT` continues then reports failed items; immutable plan before action; bounded concurrency from runner profile; REST/outcome waits have timeouts; stable idempotency keys per pack run; no unbounded concurrency.

## 8. Design

SOLID split: `PackConfigLoader`, `PackConfigValidator`, `PackPlanner`, `PackRunner`, `OrchestratorLifecycleClient`, `PackRunStore`, `PackReporter`. Domain depends on interfaces. HTTP/file code stays at edges.

## 9. TDD

Must test:

- Config: valid load, invalid YAML, missing fields, raw `swarmId`, duplicate alias, ID limits, visible budget, deterministic `swarmId`, `swarmId <= 80`.
- Connection: the Java MCP tools work through public ingress, need no client-side scenario bundle directory, and report dependency failures.
- Validation: missing/disallowed profiles, missing/defunct scenario before Orchestrator call, bad `sutId` / `variablesProfileId`, registry unavailable.
- Scenario tools: inspect explains defunct/missing IDs; variables/SUT tools read, validate, write, and return clear fixes.
- Preflight: exact plan returned, generated IDs shown, no mutation.
- Runner: `maxParallelRequests`, `FAIL_FAST`, `CONTINUE_AND_REPORT`, timeout behavior.
- Outcomes: unknown outcome never becomes success; success/failure manifests written.
- Tools/HTTP: common result shape, `PACK_LOCKED`, partial failure reporting, Orchestrator calls use generated `swarmId` and idempotency keys, `/api/templates` guard before create.

## 10. Acceptance

- proposed tools are advertised by the Java MCP catalogue: `pack_validate_config`, `pack_validate`, `pack_preflight`, `pack_create`, `pack_start`, `pack_stop`, `pack_remove`, `pack_status`.
- clients use the existing Streamable HTTP connection and authorization contract.
- Orchestrator and Scenario Manager unchanged.
- validation proves profiles, scenarios, SUT IDs, variables profile IDs before mutation.
- all mutating calls expose `packRunId`.
- runner waits follow the explicitly selected profile.
- pack runs write manifests.
- tests cover config, validation, runner, MCP tools, HTTP client behavior.

## 11. Nice To Have

- PocketHive VS Code plugin calls `pack_validate_config` / `pack_validate` and highlights duplicate aliases, duplicate profile IDs, duplicate generated `swarmId`, exact duplicate scenario tuples, unknown scenarios, bad SUT IDs, and bad variable profile IDs.
- YAML schema covers structure: required fields, ID format, max lengths, valid enums, and duplicate map keys where parser supports strict mode.
