package com.cb.auditagent.graph.workflow;

import com.cb.auditagent.config.AgentConfig;
import com.cb.auditagent.domain.AgentRunRecord;
import com.cb.auditagent.domain.RunPublicationRecord;
import com.cb.auditagent.domain.VerifierVerdict;
import com.cb.auditagent.domain.Vulnerability;
import com.cb.auditagent.graph.workflow.VerifierPromptBuilder.VerifierTestResults;
import com.cb.auditagent.service.DatabaseService;
import com.cb.auditagent.service.LlmService;
import com.cb.auditagent.service.SourceControlProvider;
import com.cb.auditagent.service.UserLlmClientFactory;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.bsc.langgraph4j.action.NodeAction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Independent fresh-context patch verifier executed between {@code agent_loop} and {@code approval_ready}.
 *
 * <p>Evaluates the finding, unified diff, and deterministic build/rescan/test results without any
 * remediation-agent reasoning or conversation history. Fails open with {@code UNAVAILABLE} on
 * verifier errors/timeouts, and bypasses empty diffs so {@link ApprovalReadyNode} continues to own
 * false-positive ({@code IGNORED}) and {@code NO_CHANGES_GENERATED} ({@code PATCH_FAILED}) handling.</p>
 */
@Component
public class VerifierNode implements NodeAction<WorkflowState> {
    private static final Logger logger = LoggerFactory.getLogger(VerifierNode.class);

    private final DatabaseService database;
    private final SourceControlProvider sourceControl;
    private final UserLlmClientFactory userLlmClientFactory;
    private final AgentConfig agentConfig;
    private final ObjectMapper objectMapper;
    private final VerifierPromptBuilder promptBuilder;
    private final LlmService llmService;

    @Autowired
    public VerifierNode(
            DatabaseService database,
            SourceControlProvider sourceControl,
            UserLlmClientFactory userLlmClientFactory,
            AgentConfig agentConfig,
            ObjectMapper objectMapper,
            @Autowired(required = false) LlmService llmService) {
        this.database = database;
        this.sourceControl = sourceControl;
        this.userLlmClientFactory = userLlmClientFactory;
        this.agentConfig = agentConfig != null ? agentConfig : new AgentConfig();
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.promptBuilder = new VerifierPromptBuilder(this.objectMapper);
        this.llmService = llmService;
    }

    @Override
    public Map<String, Object> apply(WorkflowState state) throws Exception {
        if (!agentConfig.isVerifierEnabled()) {
            return skippedResult(state.getVerifierRetryCount());
        }

        String runId = state.getRunId();
        AgentRunRecord run = database.getAgentRun(runId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown managed run"));
        RunPublicationRecord publication = database.getRunPublication(runId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown managed run"));

        Path workspace = Path.of(publication.workspacePath());
        List<String> files = sourceControl.changedFiles(workspace);

        // Bypass empty diffs so ApprovalReadyNode preserves false-positive (IGNORED)
        // and NO_CHANGES_GENERATED (PATCH_FAILED) classification unchanged.
        if (files == null || files.isEmpty()) {
            logger.info("Skipping independent verifier for run {} because no files were changed", runId);
            return skippedResult(state.getVerifierRetryCount());
        }

        int currentRetryCount = state.getVerifierRetryCount();
        int maxRetries = Math.max(0, agentConfig.getVerifierMaxRetries());
        int attemptNumber = currentRetryCount + 1;
        int maxAttempts = maxRetries + 1;

        String rawDiff = sourceControl.workspaceDiff(workspace);
        int maxDiffChars = Math.max(1000, agentConfig.getVerifierMaxDiffChars());
        boolean diffTruncated = rawDiff != null && rawDiff.length() > maxDiffChars;
        String diffForPrompt = diffTruncated
                ? rawDiff.substring(0, maxDiffChars) + "\n... [diff truncated at " + maxDiffChars + " chars]"
                : (rawDiff != null ? rawDiff : "");

        Vulnerability finding = state.getVulnerability();
        if (finding == null) {
            finding = database.getVulnerabilityById(run.vulnerabilityId(), publication.reportKey())
                    .or(() -> database.getVulnerabilityById(run.vulnerabilityId()))
                    .orElse(null);
        }

        // Strict input isolation: only deterministic flags and allowlisted tool outputs.
        Map<String, String> allEvidence = database.getVerificationEvidence(runId);
        VerifierTestResults testResults = new VerifierTestResults(
                state.isCompilePassed() || run.compilePassed(),
                state.isRescanPassed() || run.rescanPassed(),
                state.isTestsPassed() || run.testsPassed(),
                state.isTestsAttempted(),
                allEvidence);

        String userId = state.getUserId();
        String modelName = null;
        VerifierVerdict verdict;
        try {
            ChatModel verifierModel = userLlmClientFactory.getVerifierModel(userId);
            modelName = userLlmClientFactory.getVerifierModelName(userId);

            ChatRequest request = ChatRequest.builder()
                    .messages(
                            SystemMessage.from(promptBuilder.buildSystemPrompt()),
                            UserMessage.from(promptBuilder.buildUserPrompt(
                                    finding, diffForPrompt, diffTruncated, testResults)))
                    .build();

            long timeoutSeconds = Math.max(1, agentConfig.getLlmCallTimeoutSeconds());
            ChatResponse response = CompletableFuture.supplyAsync(() -> verifierModel.chat(request))
                    .get(timeoutSeconds, TimeUnit.SECONDS);

            if (llmService != null && response != null && response.tokenUsage() != null) {
                TokenUsage usage = response.tokenUsage();
                llmService.recordTokens(
                        modelName != null ? modelName : "verifier",
                        usage.totalTokenCount(),
                        state.getThreadId(),
                        runId,
                        run.vulnerabilityId());
            }

            String responseText = response != null && response.aiMessage() != null
                    ? response.aiMessage().text()
                    : null;
            verdict = promptBuilder.parseVerdict(responseText, attemptNumber, maxAttempts, diffTruncated, modelName);
        } catch (Exception e) {
            logger.warn("Independent verifier unavailable for run {} (attempt {}/{}): {}",
                    runId, attemptNumber, maxAttempts, e.getMessage());
            verdict = promptBuilder.unavailable(
                    "Verifier unavailable: " + safeErrorMessage(e),
                    attemptNumber,
                    maxAttempts,
                    diffTruncated,
                    modelName);
        }

        persistVerdict(runId, verdict);

        boolean shouldRetry = verdict.isFail() && currentRetryCount < maxRetries;
        int nextRetryCount = shouldRetry ? currentRetryCount + 1 : currentRetryCount;

        logger.info("Independent verifier verdict for run {} (attempt {}/{}): {} (shouldRetry={})",
                runId, attemptNumber, maxAttempts, verdict.verdict(), shouldRetry);

        Map<String, Object> updates = new HashMap<>();
        updates.put("verifierVerdict", verdict.verdict());
        updates.put("verifierReasons", verdict.reasons());
        updates.put("verifierRetryCount", nextRetryCount);
        updates.put("verifierShouldRetry", shouldRetry);
        updates.put("workflowMessage", buildWorkflowMessage(verdict, shouldRetry));
        return updates;
    }

    private void persistVerdict(String runId, VerifierVerdict verdict) {
        try {
            String json = objectMapper.writeValueAsString(verdict);
            database.addVerificationResult(runId, VerifierVerdict.VERIFICATION_KIND, verdict.verdict(), json, null);
        } catch (Exception e) {
            logger.warn("Failed to persist verifier verdict for run {}: {}", runId, e.getMessage());
        }
    }

    private Map<String, Object> skippedResult(int retryCount) {
        Map<String, Object> updates = new HashMap<>();
        updates.put("verifierVerdict", VerifierVerdict.SKIPPED);
        updates.put("verifierReasons", List.of());
        updates.put("verifierRetryCount", retryCount);
        updates.put("verifierShouldRetry", false);
        return updates;
    }

    private String buildWorkflowMessage(VerifierVerdict verdict, boolean shouldRetry) {
        if (verdict.isPass()) {
            return "Independent verifier passed the patch.";
        }
        if (verdict.isFail() && shouldRetry) {
            return "Independent verifier rejected the patch; retrying remediation with verifier feedback.";
        }
        if (verdict.isFail()) {
            return "Independent verifier rejected the patch after exhausting retries; proceeding to human approval with FAIL verdict.";
        }
        return "Independent verifier was unavailable; proceeding to human approval.";
    }

    private String safeErrorMessage(Exception e) {
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return msg.length() > 300 ? msg.substring(0, 300) + "..." : msg;
    }
}
