package com.cb.auditagent.graph.node;

import org.springframework.context.annotation.Lazy;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.bsc.langgraph4j.action.NodeAction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.cb.auditagent.client.jev.JevClient;
import com.cb.auditagent.client.jev.JevQuestion;
import com.cb.auditagent.client.jev.JevRequest;
import com.cb.auditagent.client.jev.JevResponse;
import com.cb.auditagent.config.AgentConfig;
import com.cb.auditagent.config.JevProperties;
import com.cb.auditagent.graph.agent.AgentStage;
import com.cb.auditagent.graph.agent.RemediationOutcomeClassifier;
import com.cb.auditagent.graph.agent.RemediationProfile;
import com.cb.auditagent.graph.agent.StageMilestone;
import com.cb.auditagent.graph.agent.SupervisorDecision;
import com.cb.auditagent.graph.state.MultiAgentState;
import com.cb.auditagent.service.ConversationMemoryService;
import com.cb.auditagent.service.LlmService;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class SupervisorNode implements NodeAction<MultiAgentState> {
    private static final Logger logger = LoggerFactory.getLogger(SupervisorNode.class);
    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final int RECENT_MILESTONE_WINDOW = 3;
    private static final int COMPRESSED_MILESTONE_MAX_WORDS = 20;

    public static final String PARALLEL_ANALYTICAL_NODE = "PARALLEL_ANALYTICAL";
    public static final List<AgentStage> PARALLEL_ANALYTICAL_STAGES = List.of(
            AgentStage.CONTROL_FLOW,
            AgentStage.DATA_FLOW,
            AgentStage.SECURITY
    );
    private static final Set<String> ANALYTICAL_STAGE_NAMES = PARALLEL_ANALYTICAL_STAGES.stream()
            .map(AgentStage::name)
            .collect(Collectors.toUnmodifiableSet());

    private final ChatModel chatModel;
    private final ConversationMemoryService memoryService;
    private final AgentConfig config;
    private final LlmService llmService;
    private final com.cb.auditagent.service.UserLlmClientFactory clientFactory;
    private final JevClient jevClient;
    private final JevProperties jevProperties;

    public SupervisorNode(
            ChatModel chatModel,
            ConversationMemoryService memoryService,
            AgentConfig config,
            @Lazy LlmService llmService,
            @org.springframework.beans.factory.annotation.Autowired(required = false) @Lazy com.cb.auditagent.service.UserLlmClientFactory clientFactory) {
        this(chatModel, memoryService, config, llmService, clientFactory, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SupervisorNode(
            ChatModel chatModel,
            ConversationMemoryService memoryService,
            AgentConfig config,
            @Lazy LlmService llmService,
            @org.springframework.beans.factory.annotation.Autowired(required = false) @Lazy com.cb.auditagent.service.UserLlmClientFactory clientFactory,
            @org.springframework.beans.factory.annotation.Autowired(required = false) JevClient jevClient,
            @org.springframework.beans.factory.annotation.Autowired(required = false) JevProperties jevProperties) {
        this.chatModel = chatModel;
        this.memoryService = memoryService;
        this.config = config;
        this.llmService = llmService;
        this.clientFactory = clientFactory;
        this.jevClient = jevClient;
        this.jevProperties = jevProperties;
    }

    @Override
    public Map<String, Object> apply(MultiAgentState state) throws Exception {
        String runId = state.getRunId();
        String threadId = state.getThreadId();
        int hops = state.getHops();

        // Check supervisor hop limit (Phase 4: max-supervisor-hops decoupled from stage retries)
        if (hops >= config.getMaxSupervisorHops()) {
            logger.warn("Supervisor hit max supervisor hops: {} (limit: {})", hops, config.getMaxSupervisorHops());
            return Map.of("nextAgent", "FAIL");
        }

        // Check if any stage has repeatedly failed and exceeded maxStageRetries
        Map<String, Integer> stageRetries = state.getStageRetries();
        boolean stageRetryExceeded = stageRetries.values().stream()
                .anyMatch(retries -> retries >= config.getMaxStageRetries());
        if (stageRetryExceeded) {
            logger.warn("Supervisor hit max stage retries (limit: {}) across stages: {}",
                    config.getMaxStageRetries(), stageRetries);
            return Map.of("nextAgent", "FAIL");
        }

        // Enforce PLANNING as the mandatory first stage
        if (!state.isPlanGenerated()) {
            logger.info("Supervisor: No plan generated yet. Routing to PLANNING stage.");
            memoryService.addUserMessage(threadId, runId,
                    "Supervisor decided to route to: PLANNING (mandatory first stage)");
            Map<String, Object> updates = new HashMap<>();
            updates.put("nextAgent", "PLANNING");
            updates.put("hops", hops + 1);
            updates.put("retries", hops + 1);
            updates.put("supervisorReasoning", "Mandatory first stage");
            return updates;
        }

        // Pillar 2: Deterministic short-circuiting prior to external Jev or ChatModel calls
        SupervisorDecision deterministic = evaluateDeterministicNextStage(state);
        if (deterministic != null) {
            logger.info("Supervisor: Deterministic transition to '{}' (reason: {})",
                    deterministic.nextAgent(), deterministic.reasoning());
            return finalizeRoutingDecision(state, deterministic.nextAgent(), deterministic.reasoning());
        }

        // Fast-path: Route with TypeSafe Jev Model if enabled
        String jevDecision = routeWithJev(state);
        if (jevDecision != null) {
            return finalizeRoutingDecision(state, jevDecision, "Selected via Jev fast-path routing");
        }

        List<AgentStage> availableStages = resolveAvailableStages(state);

        StringBuilder promptBuilder = new StringBuilder();
        promptBuilder.append("You are the Orchestrator Supervisor for an Agentic Code Review & Remediation workflow.\n");
        promptBuilder.append("Your job is to decide which of the specialized agents to invoke next, or if the process is COMPLETE.\n\n");

        // Include the remediation plan for informed routing
        String plan = state.getRemediationPlan();
        if (plan != null && !plan.isBlank()) {
            promptBuilder.append("=== REMEDIATION PLAN (follow this order) ===\n");
            promptBuilder.append(plan).append("\n");
            promptBuilder.append("=== END PLAN ===\n\n");
        }

        promptBuilder.append("Available Agents:\n");
        for (AgentStage stage : availableStages) {
            promptBuilder.append("- ").append(stage.name()).append(": ").append(stage.getStageName()).append("\n");
        }
        promptBuilder.append("- COMPLETE: If all necessary stages are done and the fix is fully verified.\n");
        promptBuilder.append("- FAIL: If the fix cannot be achieved after multiple attempts.\n\n");

        boolean structured = config.isStructuredSupervisor();
        if (structured) {
            promptBuilder.append("Rules:\n");
            promptBuilder.append("1. Follow the REMEDIATION PLAN order when deciding the next agent.\n");
            promptBuilder.append("2. Reply ONLY with a valid JSON object adhering to this schema:\n");
            promptBuilder.append("{\n");
            promptBuilder.append("  \"nextAgent\": \"<AGENT_NAME | COMPLETE | FAIL>\",\n");
            promptBuilder.append("  \"reasoning\": \"<concise explanation for selecting this agent>\"\n");
            promptBuilder.append("}\n");
            promptBuilder.append("3. The \"nextAgent\" value MUST be one of the available agents listed above, \"COMPLETE\", or \"FAIL\".\n");
            promptBuilder.append("4. Do NOT route to PLANNING again; it has already run.\n");
            promptBuilder.append("5. Do NOT route to POST_FIX or COMPLETE while Patch Applied is false (unless a stage explicitly confirmed a false positive, in which case route to COMPLETE). Invoke ROOT_CAUSE to apply the patch first.\n");
            promptBuilder.append("6. Do not include markdown code block formatting or additional commentary outside the JSON object.\n");
        } else {
            promptBuilder.append("Rules:\n");
            promptBuilder.append("1. Follow the REMEDIATION PLAN order when deciding the next agent.\n");
            promptBuilder.append("2. Reply ONLY with the exact name of the next agent (e.g. 'DISCOVERY', 'SECURITY', 'COMPLETE', or 'FAIL').\n");
            promptBuilder.append("3. Do not include any other text, reasoning, or markdown.\n");
            promptBuilder.append("4. Do NOT route to PLANNING again; it has already run.\n");
            promptBuilder.append("5. Do NOT route to POST_FIX or COMPLETE while Patch Applied is false (unless explicitly confirmed false positive); route to ROOT_CAUSE first.\n");
        }

        SystemMessage systemMessage = new SystemMessage(promptBuilder.toString());

        // Build compact execution context using StageMilestones (O(N)) instead of raw transcript dumps
        String contextStr = buildExecutionContext(state);
        UserMessage userMessage = new UserMessage(
                "Current Context of Agent Execution:\n" + contextStr + "\nWhat is the next agent to invoke?");

        ChatRequest.Builder requestBuilder = ChatRequest.builder()
                .messages(systemMessage, userMessage);

        if (structured) {
            requestBuilder.responseFormat(ResponseFormat.JSON);
        }

        ChatRequest request = requestBuilder.build();

        ChatModel activeModel = clientFactory != null ? clientFactory.getSupervisorModel(state.getUserId()) : this.chatModel;
        String modelName = clientFactory != null ? clientFactory.getSupervisorModelName(state.getUserId()) : llmService.getAgentModelName();
        
        ChatResponse response;
        try {
            response = activeModel.chat(request);
        } catch (Exception e) {
            // Graceful fallback without ResponseFormat.JSON if the active model/provider rejects JSON response_format
            if (structured) {
                logger.warn("Supervisor model rejected ResponseFormat.JSON ({}), falling back to unstructured request", e.getMessage());
                ChatRequest fallbackRequest = ChatRequest.builder().messages(systemMessage, userMessage).build();
                response = activeModel.chat(fallbackRequest);
            } else {
                throw e;
            }
        }

        if (response.tokenUsage() != null && response.tokenUsage().totalTokenCount() != null) {
            String vulnId = state.getVulnerability() != null ? state.getVulnerability().getId() : null;
            llmService.recordTokens(modelName, response.tokenUsage().totalTokenCount(),
                    state.getThreadId(), state.getRunId(), vulnId);
        }

        String aiText = response.aiMessage().text() != null ? response.aiMessage().text().trim() : "";

        // Parse structured response with resilient fuzzy normalization
        SupervisorDecision decision = parseSupervisorResponse(aiText);
        SupervisorDecision scoped = enforceTargetStageWhitelist(state, decision, availableStages);
        return finalizeRoutingDecision(state, scoped.nextAgent(), scoped.reasoning());
    }

    private SupervisorDecision enforceTargetStageWhitelist(
            MultiAgentState state,
            SupervisorDecision decision,
            List<AgentStage> availableStages) {
        String candidate = decision.nextAgent();
        if ("COMPLETE".equals(candidate) || "FAIL".equals(candidate) || availableStages.isEmpty()) {
            return decision;
        }
        boolean allowed = availableStages.stream().anyMatch(s -> s.name().equals(candidate));
        if (allowed) {
            return decision;
        }

        Set<String> completed = state.getMilestones().stream()
                .filter(m -> m.stage() != null)
                .map(m -> m.stage().name())
                .collect(Collectors.toSet());

        for (AgentStage stage : availableStages) {
            if (stage == AgentStage.POST_FIX && !state.isPatchApplied()) {
                continue;
            }
            if (!completed.contains(stage.name())) {
                String reason = "Redirected out-of-profile stage " + candidate + " to target stage " + stage.name();
                logger.info("Supervisor: {} (runId={})", reason, state.getRunId());
                return new SupervisorDecision(stage.name(), reason);
            }
        }

        return new SupervisorDecision(AgentStage.ROOT_CAUSE.name(),
                "Redirected out-of-profile stage " + candidate + " to ROOT_CAUSE");
    }

    /**
     * Evaluates mathematically certain transitions prior to invoking Jev or ChatModel.
     *
     * @param state current multi-agent graph state
     * @return a deterministic {@link SupervisorDecision}, or {@code null} if model routing is required
     */
    public SupervisorDecision evaluateDeterministicNextStage(MultiAgentState state) {
        if (!config.isDeterministicTransitions() || state == null) {
            return null;
        }

        String lastStage = state.getLastStage();

        // Rule A: ROOT_CAUSE applied a patch -> proceed immediately to POST_FIX verification
        if ("ROOT_CAUSE".equals(lastStage) && state.isPatchApplied()) {
            return new SupervisorDecision(
                    AgentStage.POST_FIX.name(),
                    "Deterministic short-circuit: patch applied in ROOT_CAUSE, proceeding directly to POST_FIX.");
        }

        // Rule B: POST_FIX passed compile, rescan, and tests (if attempted) -> COMPLETE
        if ("POST_FIX".equals(lastStage)
                && state.isPatchApplied()
                && state.isCompilePassed()
                && state.isRescanPassed()
                && (!state.isTestsAttempted() || state.isTestsPassed())) {
            return new SupervisorDecision(
                    "COMPLETE",
                    "Deterministic short-circuit: POST_FIX compile, rescan, and tests verified.");
        }

        // Rule C: POST_FIX verification failed -> retry ROOT_CAUSE while retry budget remains
        if ("POST_FIX".equals(lastStage)) {
            int rootCauseRetries = state.getStageRetries().getOrDefault(AgentStage.ROOT_CAUSE.name(), 0);
            if (rootCauseRetries < config.getMaxStageRetries()) {
                return new SupervisorDecision(
                        AgentStage.ROOT_CAUSE.name(),
                        "Deterministic short-circuit: POST_FIX verification incomplete/failed, retrying ROOT_CAUSE.");
            }
            return new SupervisorDecision(
                    "FAIL",
                    "Deterministic short-circuit: POST_FIX verification failed and ROOT_CAUSE retry budget exhausted.");
        }

        // Rule D: FAST_PATH profile skips intermediate review stages directly to ROOT_CAUSE
        if (config.isAdaptiveProfiles() && !state.isPatchApplied()) {
            RemediationProfile profile = state.getRemediationProfile();
            if (profile == RemediationProfile.FAST_PATH && (lastStage == null || "PLANNING".equals(lastStage))) {
                if (hasExplicitFalsePositiveConclusion(state)) {
                    return new SupervisorDecision(
                            "COMPLETE",
                            "Deterministic short-circuit: FAST_PATH confirmed false positive.");
                }
                return new SupervisorDecision(
                        AgentStage.ROOT_CAUSE.name(),
                        "Deterministic short-circuit: FAST_PATH profile routing directly to ROOT_CAUSE.");
            }

            // If all pruned pre-patch target stages have completed, advance deterministically to ROOT_CAUSE
            List<String> targetStages = resolveConfiguredTargetStageNames(state);
            if (!targetStages.isEmpty() && targetStages.contains(AgentStage.ROOT_CAUSE.name())
                    && areAllPrePatchReviewStagesCompleted(state, targetStages)) {
                if (hasExplicitFalsePositiveConclusion(state)) {
                    return new SupervisorDecision(
                            "COMPLETE",
                            "Deterministic short-circuit: analytical stages confirmed false positive.");
                }
                return new SupervisorDecision(
                        AgentStage.ROOT_CAUSE.name(),
                        "Deterministic short-circuit: all targeted review stages completed, proceeding to ROOT_CAUSE.");
            }
        }

        return null;
    }

    public List<AgentStage> resolveAvailableStages(MultiAgentState state) {
        List<String> targetStages = config.isAdaptiveProfiles()
                ? resolveConfiguredTargetStageNames(state)
                : Collections.emptyList();

        return Arrays.stream(AgentStage.values())
                .filter(stage -> stage != AgentStage.PLANNING)
                .filter(stage -> targetStages.isEmpty() || targetStages.contains(stage.name()))
                .collect(Collectors.toList());
    }

    private List<String> resolveConfiguredTargetStageNames(MultiAgentState state) {
        if (state == null) {
            return Collections.emptyList();
        }
        List<String> explicit = state.getTargetStages();
        if (explicit != null && !explicit.isEmpty()) {
            return explicit;
        }
        RemediationProfile profile = state.getRemediationProfile();
        return profile != null ? profile.getTargetStageNames() : Collections.emptyList();
    }

    private boolean areAllPrePatchReviewStagesCompleted(MultiAgentState state, List<String> targetStages) {
        Set<String> completedStages = state.getMilestones().stream()
                .filter(m -> m.stage() != null)
                .map(m -> m.stage().name())
                .collect(Collectors.toSet());

        boolean hasPrePatchReviewStages = false;
        for (String stageName : targetStages) {
            if (AgentStage.PLANNING.name().equals(stageName)
                    || AgentStage.ROOT_CAUSE.name().equals(stageName)
                    || AgentStage.POST_FIX.name().equals(stageName)) {
                continue;
            }
            hasPrePatchReviewStages = true;
            if (!completedStages.contains(stageName)) {
                return false;
            }
        }
        return hasPrePatchReviewStages;
    }

    public List<AgentStage> resolvePendingAnalyticalStages(MultiAgentState state) {
        List<String> targetStages = resolveConfiguredTargetStageNames(state);
        if (targetStages.isEmpty()) {
            return Collections.emptyList();
        }

        Set<String> completed = state.getMilestones().stream()
                .filter(m -> m.stage() != null)
                .map(m -> m.stage().name())
                .collect(Collectors.toSet());

        return PARALLEL_ANALYTICAL_STAGES.stream()
                .filter(stage -> targetStages.contains(stage.name()))
                .filter(stage -> !completed.contains(stage.name()))
                .collect(Collectors.toList());
    }

    private boolean shouldGroupAnalyticalStages(MultiAgentState state, String candidateAgent) {
        return config.isParallelAnalyticalStages()
                && ANALYTICAL_STAGE_NAMES.contains(candidateAgent)
                && !state.isPatchApplied()
                && !PARALLEL_ANALYTICAL_NODE.equals(state.getLastStage())
                && resolvePendingAnalyticalStages(state).size() >= 2;
    }

    private Map<String, Object> finalizeRoutingDecision(MultiAgentState state, String candidateAgent, String candidateReasoning) {
        String runId = state.getRunId();
        String threadId = state.getThreadId();
        int hops = state.getHops();
        Map<String, Integer> stageRetries = state.getStageRetries();

        SupervisorDecision guarded = enforcePatchBeforeCompletion(state, candidateAgent, candidateReasoning);
        String nextAgent = guarded.nextAgent();
        String reasoning = guarded.reasoning();

        // Pillar 4: Promote analytical read-only stage selection to concurrent fan-out group
        if (shouldGroupAnalyticalStages(state, nextAgent)) {
            List<AgentStage> pendingAnalytical = resolvePendingAnalyticalStages(state);
            String stageList = pendingAnalytical.stream().map(AgentStage::name).collect(Collectors.joining(", "));
            reasoning = "Parallel analytical fan-out for [" + stageList + "] (triggered via " + nextAgent + ")";
            nextAgent = PARALLEL_ANALYTICAL_NODE;
        }

        // Check if the chosen stage has already exceeded retry limits
        if (stageRetries.getOrDefault(nextAgent, 0) >= config.getMaxStageRetries()) {
            logger.warn("Supervisor selected stage '{}' which has already failed {} times (max: {}). Routing to FAIL.",
                    nextAgent, stageRetries.get(nextAgent), config.getMaxStageRetries());
            nextAgent = "FAIL";
        }

        String logMsg = "Supervisor decided to route to: " + nextAgent +
                (reasoning != null && !reasoning.isBlank() ? " (" + reasoning + ")" : "");
        memoryService.addUserMessage(threadId, runId, logMsg);

        Map<String, Object> updates = new HashMap<>();
        updates.put("nextAgent", nextAgent);
        updates.put("hops", hops + 1);
        updates.put("retries", hops + 1);
        updates.put("supervisorReasoning", reasoning);

        return updates;
    }

    private SupervisorDecision enforcePatchBeforeCompletion(MultiAgentState state, String nextAgent, String reasoning) {
        if ((!"POST_FIX".equals(nextAgent) && !"COMPLETE".equals(nextAgent))
                || state.isPatchApplied()
                || state.getMilestones().isEmpty()
                || hasSuccessfulPatchMilestone(state)) {
            return new SupervisorDecision(nextAgent, reasoning);
        }

        boolean explicitFalsePositive = hasExplicitFalsePositiveConclusion(state);
        if ("COMPLETE".equals(nextAgent) && explicitFalsePositive) {
            return new SupervisorDecision("COMPLETE", reasoning);
        }
        if ("POST_FIX".equals(nextAgent) && explicitFalsePositive) {
            return new SupervisorDecision("COMPLETE",
                    "Redirected from POST_FIX to COMPLETE because an earlier stage confirmed a false positive.");
        }

        String redirectReason = "Redirected from " + nextAgent
                + " to ROOT_CAUSE because no code patch has been applied yet.";
        logger.info("Supervisor: {} (runId={})", redirectReason, state.getRunId());
        return new SupervisorDecision("ROOT_CAUSE", redirectReason);
    }

    private boolean hasSuccessfulPatchMilestone(MultiAgentState state) {
        return state.getMilestones().stream()
                .anyMatch(m -> m.success()
                        && (m.stage() == AgentStage.ROOT_CAUSE || m.stage() == AgentStage.FORMATTING));
    }

    private boolean hasExplicitFalsePositiveConclusion(MultiAgentState state) {
        if (RemediationOutcomeClassifier.hasExplicitFalsePositiveInOutputs(state.getAgentOutputs())) {
            return true;
        }
        return state.getMilestones().stream()
                .anyMatch(m -> RemediationOutcomeClassifier.containsExplicitFalsePositiveAssertion(m.summary()));
    }

    public String buildExecutionContext(MultiAgentState state) {
        StringBuilder sb = new StringBuilder();
        sb.append("Execution State: patchApplied=").append(state.isPatchApplied())
                .append(", compilePassed=").append(state.isCompilePassed())
                .append(", rescanPassed=").append(state.isRescanPassed())
                .append(", testsPassed=").append(state.isTestsPassed()).append("\n");

        List<StageMilestone> milestones = state.getMilestones();
        if (milestones != null && !milestones.isEmpty()) {
            int recentThreshold = Math.max(0, milestones.size() - RECENT_MILESTONE_WINDOW);
            List<String> lines = new ArrayList<>(milestones.size());
            for (int i = 0; i < milestones.size(); i++) {
                StageMilestone m = milestones.get(i);
                String stageName = m.stage() != null ? m.stage().name() : "UNKNOWN";
                String status = m.success() ? "SUCCESS" : "FAILED";
                String files = m.touchedFiles() != null && !m.touchedFiles().isEmpty()
                        ? String.join(", ", m.touchedFiles())
                        : "none";
                if (i < recentThreshold) {
                    String singleLine = m.summary() != null ? m.summary().replaceAll("\\s+", " ").trim() : "";
                    lines.add(String.format("- [Compressed] %s | %s | files=%s | %s",
                            stageName, status, files, truncateTokens(singleLine, COMPRESSED_MILESTONE_MAX_WORDS)));
                } else {
                    lines.add(String.format("- Stage: %s | Status: %s | Modified Files: %s | Summary: %s",
                            stageName, status, files, truncateTokens(m.summary(), 150)));
                }
            }
            sb.append(String.join("\n", lines));
            return sb.toString();
        }

        Map<String, String> outputs = state.getAgentOutputs();
        if (!outputs.isEmpty()) {
            sb.append(outputs.entrySet().stream()
                    .map(e -> e.getKey() + " output: " + e.getValue())
                    .collect(Collectors.joining("\n")));
        }
        return sb.toString();
    }

    public SupervisorDecision parseSupervisorResponse(String rawAiText) {
        if (rawAiText == null || rawAiText.isBlank()) {
            return new SupervisorDecision("FAIL", "Empty AI response");
        }

        String trimmed = rawAiText.trim();

        // 1. Try extracting and parsing JSON
        int firstBrace = trimmed.indexOf('{');
        int lastBrace = trimmed.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            String jsonSub = trimmed.substring(firstBrace, lastBrace + 1);
            try {
                SupervisorDecision decision = objectMapper.readValue(jsonSub, SupervisorDecision.class);
                String normalized = normalizeAgentEnum(decision.nextAgent());
                if (normalized != null) {
                    return new SupervisorDecision(normalized, decision.reasoning());
                }
            } catch (Exception e) {
                logger.debug("Failed to deserialize JSON to SupervisorDecision: {}", e.getMessage());
            }
        }

        // 2. Fall back to fuzzy extraction from text
        String normalized = normalizeAgentEnum(trimmed);
        if (normalized != null) {
            return new SupervisorDecision(normalized, "Extracted from non-JSON response");
        }

        logger.warn("Supervisor returned unparseable agent: '{}'. Defaulting to FAIL", rawAiText);
        return new SupervisorDecision("FAIL", "Unrecognized agent in: " + rawAiText);
    }

    public String normalizeAgentEnum(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return null;
        }

        // Clean surrounding markdown formatting, punctuation, quotes, brackets
        String cleaned = candidate.trim()
                .replaceAll("^[`*\"'#\\[({\\s]+", "")
                .replaceAll("[`*\"'#\\])}\\s.,:;]+$", "")
                .trim();

        // Standardize separators: dashes and spaces to underscores
        String normalized = cleaned.toUpperCase(Locale.ROOT)
                .replace('-', '_')
                .replace(' ', '_');

        if ("COMPLETE".equals(normalized) || "FAIL".equals(normalized)) {
            return normalized;
        }

        for (AgentStage stage : AgentStage.values()) {
            if (stage == AgentStage.PLANNING) {
                continue;
            }
            if (stage.name().equals(normalized)) {
                return stage.name();
            }
        }

        // Check word boundaries for COMPLETE or FAIL in raw text
        Pattern completePattern = Pattern.compile("\\bCOMPLETE\\b", Pattern.CASE_INSENSITIVE);
        if (completePattern.matcher(candidate).find()) {
            return "COMPLETE";
        }

        Pattern failPattern = Pattern.compile("\\bFAIL(?:URE)?\\b", Pattern.CASE_INSENSITIVE);
        if (failPattern.matcher(candidate).find()) {
            return "FAIL";
        }

        // Check word boundaries for individual stages
        for (AgentStage stage : AgentStage.values()) {
            if (stage == AgentStage.PLANNING) {
                continue;
            }
            String regex = "\\b" + stage.name().replace("_", "[_\\-\\s]") + "\\b";
            if (Pattern.compile(regex, Pattern.CASE_INSENSITIVE).matcher(candidate).find()) {
                return stage.name();
            }
        }

        return null;
    }

    private String truncateTokens(String text, int maxTokens) {
        if (text == null) {
            return "";
        }
        String[] words = text.split("\\s+");
        if (words.length <= maxTokens) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxTokens; i++) {
            if (i > 0) sb.append(" ");
            sb.append(words[i]);
        }
        sb.append("... [truncated]");
        return sb.toString();
    }

    private String routeWithJev(MultiAgentState state) {
        if (jevClient == null || !jevClient.isEnabled() || jevProperties == null || !jevProperties.getSupervisor().isEnabled()) {
            return null;
        }

        String userId = state.getUserId();
        if (clientFactory != null && userId != null && !clientFactory.isJevEnabled(userId)) {
            logger.info("Supervisor: Jev is disabled by user {} profile settings. Skipping fast-path routing.", userId);
            return null;
        }

        try {
            StringBuilder stateBuilder = new StringBuilder();
            stateBuilder.append("Workflow Context:\n");
            String plan = state.getRemediationPlan();
            if (plan != null && !plan.isBlank()) {
                stateBuilder.append("=== REMEDIATION PLAN (follow this order) ===\n").append(plan).append("\n=== END PLAN ===\n\n");
            }

            String contextStr = buildExecutionContext(state);
            stateBuilder.append("Current Context of Agent Execution:\n").append(contextStr).append("\n");

            List<String> options = resolveAvailableStages(state).stream()
                    .map(Enum::name)
                    .collect(Collectors.toList());
            options.add("COMPLETE");
            options.add("FAIL");

            Map<String, String> stageCriteria = new LinkedHashMap<>();
            for (String opt : options) {
                if ("POST_FIX".equals(opt)) {
                    stageCriteria.put(opt, "Execute stage POST_FIX (only when Patch Applied is true)");
                } else if ("COMPLETE".equals(opt)) {
                    stageCriteria.put(opt, "Finish workflow (only when Patch Applied is true and verified, or confirmed false positive)");
                } else {
                    stageCriteria.put(opt, "Execute stage " + opt);
                }
            }

            JevQuestion question = JevQuestion.choice(
                    "next_stage",
                    "Based on the remediation plan and execution history, which agent stage must execute next?",
                    stageCriteria
            );

            String modelName = jevProperties.getModelName();
            String apiKey = null;
            String baseUrl = null;
            if (clientFactory != null && userId != null) {
                String userModel = clientFactory.getJevModelName(userId);
                if (userModel != null && !userModel.isBlank()) {
                    modelName = userModel;
                }
                apiKey = clientFactory.getJevApiKey(userId);
                baseUrl = clientFactory.getJevBaseUrl(userId);
            }

            JevRequest request = new JevRequest(
                    modelName,
                    stateBuilder.toString(),
                    List.of(question)
            );

            JevResponse response = jevClient.execute(request, "supervisor_routing", apiKey, baseUrl);
            String selected = response.getAnswerValue("next_stage");
            if (selected != null && options.contains(selected)) {
                if (response.getUsage() != null && response.getUsage().getTotalTokens() != null) {
                    String vulnId = state.getVulnerability() != null ? state.getVulnerability().getId() : null;
                    llmService.recordTokens(jevProperties.getModelName(), response.getUsage().getTotalTokens(),
                            state.getThreadId(), state.getRunId(), vulnId);
                }
                logger.info("Supervisor: Jev selected next stage '{}' (confidence: {})", selected, response.getAnswerConfidence("next_stage"));
                return selected;
            } else {
                logger.warn("Supervisor: Jev returned unmapped stage '{}'", selected);
                return null;
            }
        } catch (Exception e) {
            logger.warn("Supervisor: Jev routing call failed: {}. Falling back to standard ChatModel.", e.getMessage());
            return null;
        }
    }
}
