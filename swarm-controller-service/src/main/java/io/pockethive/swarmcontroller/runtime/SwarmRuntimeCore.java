package io.pockethive.swarmcontroller.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.pockethive.manager.runtime.ConfigFanout;
import io.pockethive.manager.runtime.WorkerSpec;
import io.pockethive.manager.scenario.ScenarioLifecyclePort;
import io.pockethive.swarm.model.Bee;
import io.pockethive.swarm.model.SutEnvironment;
import io.pockethive.swarm.model.SwarmPlan;
import io.pockethive.swarm.model.TrafficPolicy;
import io.pockethive.swarm.model.lifecycle.RemoveResource;
import io.pockethive.swarm.model.lifecycle.Target;
import io.pockethive.swarm.model.lifecycle.WorkloadState;
import io.pockethive.swarmcontroller.SwarmLifecycleCore;
import io.pockethive.swarmcontroller.SwarmMetrics;
import io.pockethive.swarmcontroller.SwarmReadinessTracker;
import io.pockethive.swarmcontroller.WorkerStatusRequestCallback;
import io.pockethive.swarmcontroller.config.SwarmControllerProperties;
import io.pockethive.swarmcontroller.scenario.SwarmScenarioCoordinator;
import io.pockethive.swarmcontroller.scenario.TimelineScenario;
import io.pockethive.topology.work.ResolvedWorkTopology;
import io.pockethive.topology.work.WorkTopologyResolver;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
/**
 * Responsibility: Coordinate the Swarm lifecycle using explicit runtime collaborators.
 * Must not: Consume transport messages, directly execute infrastructure operations, or duplicate readiness state.
 * Contract: RESP-CONTROLLER-CONTROL — docs/architecture/runtime-responsibilities.md#resp-controller-control;
 * validate all worker candidates before changing accepted state or requesting infrastructure effects.
 */
public final class SwarmRuntimeCore implements SwarmLifecycleCore {

  private static final Logger log = LoggerFactory.getLogger(SwarmRuntimeCore.class);

  private final ObjectMapper mapper;
  private final ConfigFanout configFanout;
  private final SwarmRuntimeInfrastructure infrastructure;
  private final SwarmQueueStatsCollector queueStatsCollector;
  private final Object queueObservationLock = new Object();
  private final SwarmRuntimeJournal runtimeJournal;
  private final SwarmReadinessTracker readinessTracker;
  private final String instanceId;
  private final String role;
  private final String swarmId;
  private final SwarmWorkerSpecFactory workerSpecFactory;
  private final SwarmScenarioCoordinator scenarios;
  private final SwarmWorkBindingsProjector workBindingsProjector;
  private final WorkTopologyResolver workTopologyResolver;
  private volatile ResolvedWorkTopology workTopology;

  private volatile SwarmRuntimeContext runtimeContext;
  private volatile SwarmRuntimeState runtimeState;
  private TrafficPolicy trafficPolicy;
  private WorkloadState workloadState =
      WorkloadState.STOPPED;
  private boolean controllerEnabled = false;
  private String template;

  public SwarmRuntimeCore(ObjectMapper mapper,
                          SwarmControllerProperties properties,
                          ConfigFanout configFanout,
                          SwarmJournal journal,
                          String instanceId,
                          SwarmWorkerSpecFactory workerSpecFactory,
                          SwarmRuntimeInfrastructure infrastructure,
                          SwarmQueueStatsCollector queueStatsCollector,
                          WorkerStatusRequestCallback statusRequests,
                          WorkTopologyResolver workTopologyResolver) {
    this.mapper = Objects.requireNonNull(mapper, "mapper");
    Objects.requireNonNull(properties, "properties");
    this.configFanout = Objects.requireNonNull(configFanout, "configFanout");
    this.infrastructure = Objects.requireNonNull(infrastructure, "infrastructure");
    this.queueStatsCollector = Objects.requireNonNull(queueStatsCollector, "queueStatsCollector");
    this.instanceId = Objects.requireNonNull(instanceId, "instanceId");
    this.role = properties.getRole();
    this.swarmId = properties.getSwarmId();
    this.runtimeJournal = new SwarmRuntimeJournal(journal, swarmId, role, instanceId);
    this.workerSpecFactory = Objects.requireNonNull(workerSpecFactory, "workerSpecFactory");
    this.workTopologyResolver = Objects.requireNonNull(workTopologyResolver, "workTopologyResolver");
    this.workTopology = workTopologyResolver.resolve(swarmId, Set.of());
    this.workBindingsProjector = new SwarmWorkBindingsProjector();
    this.readinessTracker = new SwarmReadinessTracker(
        Objects.requireNonNull(statusRequests, "statusRequests"));
    ScenarioLifecyclePort scenarioLifecycle = new ScenarioLifecyclePort() {
      @Override
      public void enableAll() {
        SwarmRuntimeCore.this.setSwarmEnabled(true);
      }

      @Override
      public void setWorkEnabled(boolean enabled) {
        SwarmRuntimeCore.this.setSwarmEnabled(enabled);
      }
    };
    this.scenarios = new SwarmScenarioCoordinator(
        mapper,
        swarmId,
        configFanout,
        runtimeJournal,
        scenarioLifecycle,
        this::getWorkloadState,
        this::getMetrics);
  }

  @Override
  public void start(String planJson) {
    log.info("Starting swarm {}", swarmId);
    if (runtimeState == null || runtimeState.containersByRole().isEmpty()) {
      prepare(planJson);
    } else if (template == null) {
      template = planJson;
    }
    setControllerEnabled(true);
    setSwarmEnabled(true);
  }

  @Override
  public void prepare(String templateJson) {
    log.info("Preparing swarm {}", swarmId);
    try {
      SwarmPlan plan = mapper.readValue(templateJson, SwarmPlan.class);
      SwarmRuntimeContext analyzedContext = SwarmRuntimePlanAnalyzer.analyze(plan);
      var plannedTopology = workTopologyResolver.resolve(swarmId, analyzedContext.queueSuffixes());
      SwarmRuntimeState plannedState = new SwarmRuntimeState(analyzedContext);
      List<PlannedSwarmWorker> plannedWorkers = new ArrayList<>();
      List<WorkerSpec> workerSpecs = new ArrayList<>();
      SutEnvironment sutEnv = plan.sutEnvironment();
      Set<String> roles = new LinkedHashSet<>();
      for (Bee bee : analyzedContext.runnableBees()) {
        PlannedSwarmWorker plannedWorker = workerSpecFactory.plan(bee, sutEnv, plannedTopology);
        plannedWorkers.add(plannedWorker);
        WorkerSpec workerSpec = plannedWorker.spec();
        workerSpecs.add(workerSpec);
        roles.add(workerSpec.role());
        plannedState.registerWorker(workerSpec.role(), workerSpec.id(), workerSpec.id());
      }

      this.template = templateJson;
      this.trafficPolicy = plan.trafficPolicy();
      readinessTracker.reset();
      for (Bee bee : plan.bees()) {
        readinessTracker.registerExpected(bee.role());
      }
      synchronized (queueObservationLock) {
        queueStatsCollector.invalidate();
        infrastructure.declareWorkTopology(plannedTopology);
        workTopology = plannedTopology;
        runtimeContext = analyzedContext;
      }
      runtimeState = plannedState;

      for (PlannedSwarmWorker plannedWorker : plannedWorkers) {
        WorkerSpec workerSpec = plannedWorker.spec();
        if (!plannedWorker.bootstrapConfig().isEmpty()) {
          configFanout.registerBootstrapConfig(
              workerSpec.id(), workerSpec.role(), plannedWorker.bootstrapConfig());
        }
      }
      runtimeJournal.workersPlanned(workerSpecs.size(), List.copyOf(roles));
      infrastructure.provisionWorkers(workerSpecs);
      runtimeJournal.workersProvisioned(workerSpecs.size());
      workloadState = WorkloadState.STOPPED;
    } catch (JsonProcessingException e) {
      log.warn("Invalid template payload", e);
      runtimeJournal.templateInvalid(e);
    }
  }

  public void applyScenarioPlan(String planJson) {
    scenarios.applyPlan(planJson);
  }

  public void resetScenarioPlan() {
    scenarios.reset();
  }

  public void setScenarioRuns(Integer runs) {
    scenarios.setRunCount(runs);
  }

  @Override
  public void stop() {
    log.info("Stopping swarm {}", swarmId);
    setSwarmEnabled(false);
    setControllerEnabled(false);
    this.workloadState = WorkloadState.STOPPED;
  }

  @Override
  public String sutId() {
    SwarmRuntimeContext ctx = runtimeContext;
    if (ctx == null) {
      return null;
    }
    SwarmPlan plan = ctx.plan();
    if (plan != null && plan.sutId() != null && !plan.sutId().isBlank()) {
      return plan.sutId().trim();
    }
    SutEnvironment sutEnvironment = ctx.sutEnvironment();
    if (sutEnvironment != null && sutEnvironment.id() != null && !sutEnvironment.id().isBlank()) {
      return sutEnvironment.id().trim();
    }
    return null;
  }

  @Override
  public List<RemoveResource> remove() {
    log.info("Removing swarm {}", swarmId);
    List<RemoveResource> removed = new ArrayList<>();
    setSwarmEnabled(false);
    trafficPolicy = null;
    SwarmRuntimeState state = runtimeState;
    if (state != null) {
      removed.addAll(infrastructure.removeWorkers(state.instancesByRole()));
    }

    synchronized (queueObservationLock) {
      queueStatsCollector.invalidate();
      removed.addAll(infrastructure.removeWorkTopology(workTopology()));
      workTopology = workTopology.retainChannels(Set.of());
      runtimeContext = null;
    }
    runtimeState = null;

    workloadState = WorkloadState.UNAVAILABLE;
    return List.copyOf(removed);
  }

  @Override
  public WorkloadState getWorkloadState() {
    return workloadState;
  }

  @Override
  public void updateHeartbeat(String role, String instance) {
    updateHeartbeat(role, instance, System.currentTimeMillis());
  }

  public void updateHeartbeat(String role, String instance, long timestamp) {
    readinessTracker.recordHeartbeat(role, instance, timestamp);
    configFanout.publishBootstrapConfigIfNecessary(instance, false);
    // Scenario plans, guards and other manager-side helpers must not run while
    // the controller is disabled. Only tick the scenario engine once the
    // controller has been started via the normal lifecycle (REST
    // swarm-start / startSwarm or equivalent).
    if (controllerEnabled) {
      scenarios.tick();
    }
  }

  @Override
  public void recordStatusSnapshot(String role, String instance, boolean enabled) {
    readinessTracker.recordStatusSnapshot(role, instance, enabled);
  }

  @Override
  public long workerStatusObservationRevision() {
    return readinessTracker.statusObservationRevision();
  }

  @Override
  public boolean hasWorkerStatusSnapshotsAfter(long observationRevision) {
    return readinessTracker.hasSnapshotsAfter(observationRevision);
  }

  @Override
  public List<Target> nonConvergedWorkersAfter(
      long observationRevision, boolean expectedEnabled) {
    return readinessTracker.nonConvergedWorkersAfter(observationRevision, expectedEnabled, expectedWorkers());
  }

  @Override
  public void updateEnabled(String role, String instance, boolean flag) {
    readinessTracker.recordEnabled(role, instance, flag);
  }

  @Override
  public Map<Target, io.pockethive.swarmcontroller.WorkerObservation> workerObservations() {
    return readinessTracker.workerObservations();
  }

  @Override
  public SwarmMetrics getMetrics() {
    return readinessTracker.metrics();
  }

  @Override
  public List<Target> expectedWorkers() {
    SwarmRuntimeState state = runtimeState;
    if (state == null) {
      return List.of();
    }
    return state.instancesByRole().entrySet().stream()
        .flatMap(entry -> entry.getValue().stream()
            .map(instance -> new Target(entry.getKey(), instance)))
        .sorted(java.util.Comparator.comparing(Target::role)
            .thenComparing(Target::instance))
        .toList();
  }

  /**
   * Snapshot of scenario progress for status reporting.
   */
  public TimelineScenario.Progress timelineScenarioProgress() {
    return scenarios.progress();
  }

  public ResolvedWorkTopology workTopology() {
    return runtimeContext == null ? infrastructure.declaredWorkTopology(workTopology) : workTopology;
  }

  @Override
  public SwarmQueueSnapshot snapshotQueueStats() {
    synchronized (queueObservationLock) {
      return queueStatsCollector.snapshot(workTopology());
    }
  }

  @Override
  public Map<String, Object> workBindingsSnapshot() {
    SwarmRuntimeContext ctx = runtimeContext;
    SwarmPlan plan = ctx != null ? ctx.plan() : null;
    SwarmRuntimeState state = runtimeState;
    Map<String, List<String>> instancesByRole = state == null ? Map.of() : state.instancesByRole();
    return workBindingsProjector.project(plan, instancesByRole, workTopology);
  }

  @Override
  public synchronized boolean markReady(String role, String instance) {
    configFanout.acknowledgeBootstrap(instance);
    return readinessTracker.markReady(role, instance);
  }

  @Override
  public synchronized boolean isReadyForWork() {
    return readinessTracker.isReadyForWork();
  }

  @Override
  public TrafficPolicy trafficPolicy() {
    return trafficPolicy;
  }

  @Override
  public synchronized Optional<String> handleConfigUpdateError(String role, String instance, String error) {
    Optional<String> message = configFanout.handleConfigUpdateError(instance, error);
    message.ifPresent(log::warn);
    // The command owner decides whether config failure affects the current lifecycle operation.
    return message;
  }

  @Override
  public synchronized void fail(String reason) {
    log.warn("Marking swarm {} failed: {}", swarmId, reason);
    workloadState = WorkloadState.UNKNOWN;
  }

  @Override
  public boolean hasPendingConfigUpdates() {
    return configFanout.hasPendingAcks();
  }

  @Override
  public synchronized void enableAll() {
    var data = mapper.createObjectNode();
    data.put("enabled", true);
    log.info("Issuing swarm-wide enable config-update for swarm {} (role={} instance={})",
        swarmId, role, instanceId);
    configFanout.publishConfigUpdate(data, "enable");
    workloadState = WorkloadState.RUNNING;
  }

  @Override
  public synchronized void setSwarmEnabled(boolean enabledFlag) {
    if (enabledFlag) {
      enableAll();
    } else {
      disableAll();
      workloadState = WorkloadState.STOPPED;
    }
  }

  @Override
  public synchronized void setControllerEnabled(boolean enabled) {
    if (this.controllerEnabled == enabled) {
      return;
    }
    this.controllerEnabled = enabled;
    log.info("Swarm controller {} for swarm {} (role {})", enabled ? "enabled" : "disabled", swarmId, role);
  }

  private synchronized void disableAll() {
    var data = mapper.createObjectNode();
    data.put("enabled", false);
    log.info("Issuing swarm-wide disable config-update for swarm {} (role={} instance={})",
        swarmId, role, instanceId);
    configFanout.publishConfigUpdate(data, "disable");
  }
}
