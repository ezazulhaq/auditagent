package com.cb.auditagent.graph;

import org.bsc.langgraph4j.CompileConfig;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphInput;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.StateGraph;
import org.bsc.langgraph4j.checkpoint.BaseCheckpointSaver;
import org.springframework.stereotype.Service;

import com.cb.auditagent.config.AgentConfig;
import com.cb.auditagent.domain.Skill;
import com.cb.auditagent.domain.Vulnerability;
import com.cb.auditagent.graph.agent.AgentStage;
import com.cb.auditagent.graph.agent.RemediationProfile;
import com.cb.auditagent.graph.agent.StageMilestone;
import com.cb.auditagent.graph.agent.WorkerAgentGraphFactory;
import com.cb.auditagent.graph.node.AbortNode;
import com.cb.auditagent.graph.node.CompleteNode;
import com.cb.auditagent.graph.node.InitNode;
import com.cb.auditagent.graph.node.SupervisorNode;
import com.cb.auditagent.graph.state.MultiAgentState;
import com.cb.auditagent.service.ConversationMemoryService;
import com.cb.auditagent.service.SkillManagerService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;
import static org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

@Service
public class MultiAgentRemediationGraph {

    private static final Logger logger = LoggerFactory.getLogger(MultiAgentRemediationGraph.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final CompiledGraph<MultiAgentState> graph;
    private final AgentConfig config;
    private final WorkerAgentGraphFactory workerFactory;
    private final ConversationMemoryService memoryService;
    private final SkillManagerService skillManager;
    private final SupervisorNode supervisorNode;

    public MultiAgentRemediationGraph(
            AgentConfig config,
            BaseCheckpointSaver checkpointSaver,
            InitNode initNode,
            SupervisorNode supervisorNode,
            WorkerAgentGraphFactory workerFactory,
            CompleteNode completeNode,
            AbortNode abortNode,
            ConversationMemoryService memoryService,
            SkillManagerService skillManager) throws Exception {

        this.config = config;
        this.workerFactory = workerFactory;
        this.memoryService = memoryService;
        this.skillManager = skillManager;
        this.supervisorNode = supervisorNode;

        StateGraph<MultiAgentState> builder = new StateGraph<>(MultiAgentState::new);

        builder.addNode("init", node_async(state -> {
            RemediationState remState = new RemediationState(state.data());
            return initNode.apply(remState);
        }));

        builder.addNode("supervisor", node_async(supervisorNode));

        // Generate routing map for conditional edges
        Map<String, String> routingMap = new HashMap<>();
        routingMap.put("COMPLETE", "complete");
        routingMap.put("FAIL", "fail");
        routingMap.put(SupervisorNode.PARALLEL_ANALYTICAL_NODE, SupervisorNode.PARALLEL_ANALYTICAL_NODE);

        Map<AgentStage, CompiledGraph<RemediationState>> stageGraphs = new EnumMap<>(AgentStage.class);

        // Add dynamic agent nodes for all stages (including PLANNING)
        for (AgentStage stage : AgentStage.values()) {
            String nodeName = stage.name();
            routingMap.put(nodeName, nodeName);

            // Build the graph once for this stage
            CompiledGraph<RemediationState> stageGraph = workerFactory.createWorkerGraph(stage);
            stageGraphs.put(stage, stageGraph);

            builder.addNode(nodeName, node_async(state -> executeSequentialStage(stage, stageGraph, state)));

            // Link each worker back to the supervisor
            builder.addEdge(nodeName, "supervisor");
        }

        // Pillar 4: Fan-out / fan-in node for concurrent read-only analytical review stages
        builder.addNode(SupervisorNode.PARALLEL_ANALYTICAL_NODE,
                node_async(state -> executeParallelAnalyticalStages(state, stageGraphs)));
        builder.addEdge(SupervisorNode.PARALLEL_ANALYTICAL_NODE, "supervisor");

        builder.addNode("complete", node_async(state -> {
            RemediationState remState = new RemediationState(state.data());
            return completeNode.apply(remState);
        }));

        builder.addNode("fail", node_async(state -> {
            RemediationState remState = new RemediationState(state.data());
            return abortNode.apply(remState);
        }));

        builder.addEdge(StateGraph.START, "init");
        builder.addEdge("init", "supervisor");

        // Conditional router from supervisor
        builder.addConditionalEdges("supervisor", edge_async(state -> state.getNextAgent()), routingMap);

        builder.addEdge("complete", StateGraph.END);
        builder.addEdge("fail", StateGraph.END);

        this.graph = builder.compile(CompileConfig.builder()
                .checkpointSaver(checkpointSaver)
                .releaseThread(false)
                .recursionLimit(150)
                .build());
    }

    public CompiledGraph<MultiAgentState> getGraph() {
        return graph;
    }

    private Map<String, Object> executeSequentialStage(
            AgentStage stage,
            CompiledGraph<RemediationState> stageGraph,
            MultiAgentState state) throws Exception {
        StageOutcome outcome = invokeWorkerStage(stage, stageGraph, state, state.getThreadId(), false);
        Map<String, Object> updates = new HashMap<>(outcome.result().data());

        Map<String, String> agentOutputs = new HashMap<>(state.getAgentOutputs());
        agentOutputs.put(stage.name(), outcome.finalResponse());
        updates.put("agentOutputs", agentOutputs);

        List<StageMilestone> milestones = new ArrayList<>(state.getMilestones());
        milestones.add(outcome.milestone());
        updates.put("milestones", milestones);

        Map<String, Integer> stageRetries = new HashMap<>(state.getStageRetries());
        if (!outcome.milestone().success()) {
            stageRetries.put(stage.name(), stageRetries.getOrDefault(stage.name(), 0) + 1);
        }
        updates.put("stageRetries", stageRetries);
        updates.put("lastStage", stage.name());
        updates.put("lastStageSuccess", outcome.milestone().success());

        // Special handling for PLANNING stage: mark plan generated and initialize adaptive profile
        if (stage == AgentStage.PLANNING) {
            updates.put("planGenerated", true);
            updates.put("remediationPlan", outcome.finalResponse());
            RemediationProfile profile = config.isAdaptiveProfiles()
                    ? RemediationProfile.classify(state.getVulnerability())
                    : RemediationProfile.DEEP_AUDIT;
            updates.put("remediationProfile", profile.name());
            updates.put("targetStages", profile.getTargetStageNames());
            logger.info("Initialized remediation profile {} with {} target stages for run {}",
                    profile.name(), profile.getTargetStages().size(), state.getRunId());
        }

        return updates;
    }

    private Map<String, Object> executeParallelAnalyticalStages(
            MultiAgentState state,
            Map<AgentStage, CompiledGraph<RemediationState>> stageGraphs) {
        List<AgentStage> pendingStages = supervisorNode.resolvePendingAnalyticalStages(state);
        if (pendingStages.isEmpty()) {
            return Map.of(
                    "lastStage", SupervisorNode.PARALLEL_ANALYTICAL_NODE,
                    "lastStageSuccess", true);
        }

        logger.info("Executing {} analytical stages concurrently via virtual threads for run {}: {}",
                pendingStages.size(), state.getRunId(),
                pendingStages.stream().map(AgentStage::name).collect(Collectors.joining(", ")));

        List<StageOutcome> outcomes = new ArrayList<>(pendingStages.size());
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<StageOutcome>> futures = pendingStages.stream()
                    .map(stage -> CompletableFuture.supplyAsync(() -> {
                        String subThreadId = String.format("%s:%s:%s", state.getThreadId(), state.getRunId(), stage.name());
                        try {
                            memoryService.initConversation(subThreadId, state.getRunId(),
                                    buildParallelWorkerSeedPrompt(state));
                            return invokeWorkerStage(stage, stageGraphs.get(stage), state, subThreadId, true);
                        } catch (Exception e) {
                            logger.warn("Parallel analytical stage {} failed for run {}: {}",
                                    stage.name(), state.getRunId(), e.getMessage());
                            StageMilestone fallback = new StageMilestone(
                                    stage, false, "Stage failed during parallel execution: " + e.getMessage(), List.of());
                            return new StageOutcome(stage, new RemediationState(state.data()),
                                    "Stage failed: " + e.getMessage(), fallback);
                        } finally {
                            try {
                                if (!subThreadId.equals(state.getThreadId())) {
                                    memoryService.forgetHistory(subThreadId);
                                }
                            } catch (Exception cleanupEx) {
                                logger.debug("Could not clean up parallel sub-thread {}: {}",
                                        subThreadId, cleanupEx.getMessage());
                            }
                        }
                    }, executor))
                    .toList();

            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            for (CompletableFuture<StageOutcome> future : futures) {
                outcomes.add(future.join());
            }
        }

        Map<String, String> agentOutputs = new HashMap<>(state.getAgentOutputs());
        List<StageMilestone> milestones = new ArrayList<>(state.getMilestones());
        Map<String, Integer> stageRetries = new HashMap<>(state.getStageRetries());
        boolean allSucceeded = true;

        StringBuilder mergedSummary = new StringBuilder("Parallel analytical review completed:\n");
        for (StageOutcome outcome : outcomes) {
            String stageName = outcome.stage().name();
            agentOutputs.put(stageName, outcome.finalResponse());
            milestones.add(outcome.milestone());
            if (!outcome.milestone().success()) {
                allSucceeded = false;
                stageRetries.put(stageName, stageRetries.getOrDefault(stageName, 0) + 1);
            }
            mergedSummary.append("- ").append(stageName).append(": ").append(outcome.milestone().summary()).append("\n");
        }

        memoryService.addUserMessage(state.getThreadId(), state.getRunId(), mergedSummary.toString());

        Map<String, Object> updates = new HashMap<>();
        updates.put("agentOutputs", agentOutputs);
        updates.put("milestones", milestones);
        updates.put("stageRetries", stageRetries);
        updates.put("lastStage", SupervisorNode.PARALLEL_ANALYTICAL_NODE);
        updates.put("lastStageSuccess", allSucceeded);
        return updates;
    }

    private StageOutcome invokeWorkerStage(
            AgentStage stage,
            CompiledGraph<RemediationState> stageGraph,
            MultiAgentState state,
            String memoryThreadId,
            boolean isolatedMemoryThread) throws Exception {
        String runId = state.getRunId();
        Skill skill = skillManager.getSkill(stage.getSkillName());
        String skillInstructions = skill != null ? skill.getInstructions()
                : "Fallback default instructions for this stage.";
        String instructions = String.format("You are now the %s agent. %s", stage.getStageName(),
                skillInstructions);

        memoryService.addUserMessage(memoryThreadId, runId, instructions);

        Map<String, Object> subStateMap = new HashMap<>(state.data());
        if (isolatedMemoryThread) {
            subStateMap.put("threadId", memoryThreadId);
        }
        subStateMap.put("allowedTools", stage.getAllowedTools());
        subStateMap.put("maxIterations", config.getMaxIterations());
        subStateMap.put("iteration", 0);
        subStateMap.put("consecutiveEmptyResponses", 0);
        subStateMap.put("consecutiveSameToolCalls", 0);
        subStateMap.put("hitMaxIterations", false);
        subStateMap.put("finalResponse", null);
        subStateMap.put("rootCauseNudgeCount", 0);

        String subCheckpointThreadId = String.format("%s:%s:%s", state.getThreadId(), runId, stage.name());
        RunnableConfig subConfig = RunnableConfig.builder()
                .threadId(subCheckpointThreadId)
                .build();

        RemediationState result = stageGraph
                .invoke(GraphInput.args(subStateMap), subConfig)
                .orElse(new RemediationState(subStateMap));

        String finalResponse = result.getFinalResponse() != null
                ? result.getFinalResponse()
                : "Completed without specific message.";
        StageMilestone milestone = extractMilestone(stage, result);
        return new StageOutcome(stage, result, finalResponse, milestone);
    }

    private StageMilestone extractMilestone(AgentStage stage, RemediationState result) {
        Object msObj = result.data().get("currentMilestone");
        if (msObj instanceof StageMilestone sm) {
            return sm;
        }
        if (msObj instanceof Map<?, ?> map) {
            return OBJECT_MAPPER.convertValue(map, StageMilestone.class);
        }
        return workerFactory.createMilestone(stage, result);
    }

    private String buildParallelWorkerSeedPrompt(MultiAgentState state) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are an analytical read-only security review agent operating in parallel.\n");
        sb.append("Repository path: ").append(state.getRepoPath()).append("\n");
        Vulnerability vuln = state.getVulnerability();
        if (vuln != null) {
            sb.append("Vulnerability ID: ").append(vuln.getId()).append("\n")
                    .append("File Path: ").append(vuln.getFilePath()).append("\n")
                    .append("Line Number: ").append(vuln.getLineNumber()).append("\n")
                    .append("Severity: ").append(vuln.getSeverity()).append("\n")
                    .append("Type: ").append(vuln.getVulnType()).append("\n")
                    .append("Description: ").append(vuln.getDescription()).append("\n")
                    .append("Code Snippet:\n").append(vuln.getCodeSnippet()).append("\n");
        }
        if (state.getRemediationPlan() != null && !state.getRemediationPlan().isBlank()) {
            sb.append("\nRemediation Plan:\n").append(state.getRemediationPlan()).append("\n");
        }
        return sb.toString();
    }

    private record StageOutcome(
            AgentStage stage,
            RemediationState result,
            String finalResponse,
            StageMilestone milestone) {
    }
}
