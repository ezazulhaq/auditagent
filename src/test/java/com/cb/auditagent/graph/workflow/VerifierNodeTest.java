package com.cb.auditagent.graph.workflow;

import com.cb.auditagent.config.AgentConfig;
import com.cb.auditagent.domain.AgentPhase;
import com.cb.auditagent.domain.AgentRunRecord;
import com.cb.auditagent.domain.AgentRunStatus;
import com.cb.auditagent.domain.AuthenticatedUser;
import com.cb.auditagent.domain.RunPublicationRecord;
import com.cb.auditagent.domain.Severity;
import com.cb.auditagent.domain.VerifierVerdict;
import com.cb.auditagent.domain.Vulnerability;
import com.cb.auditagent.graph.DatabaseCheckpointSaver;
import com.cb.auditagent.graph.MultiAgentRemediationGraph;
import com.cb.auditagent.graph.RemediationGraph;
import com.cb.auditagent.graph.node.InitNode;
import com.cb.auditagent.graph.state.MultiAgentState;
import com.cb.auditagent.service.ConversationMemoryService;
import com.cb.auditagent.service.DatabaseService;
import com.cb.auditagent.service.SkillManagerService;
import com.cb.auditagent.service.SourceControlProvider;
import com.cb.auditagent.service.UserLlmClientFactory;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphInput;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.checkpoint.MemorySaver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VerifierNodeTest {

    private DatabaseService database;
    private SourceControlProvider sourceControl;
    private UserLlmClientFactory userLlmClientFactory;
    private ChatModel verifierModel;
    private AgentConfig agentConfig;
    private ObjectMapper objectMapper;
    private VerifierNode verifierNode;

    private Vulnerability finding;
    private AgentRunRecord runRecord;
    private RunPublicationRecord publicationRecord;

    @BeforeEach
    void setUp() {
        database = mock(DatabaseService.class);
        sourceControl = mock(SourceControlProvider.class);
        userLlmClientFactory = mock(UserLlmClientFactory.class);
        verifierModel = mock(ChatModel.class);
        agentConfig = new AgentConfig();
        agentConfig.setVerifierEnabled(true);
        agentConfig.setVerifierMaxRetries(1);
        agentConfig.setVerifierMaxDiffChars(60000);
        agentConfig.setLlmCallTimeoutSeconds(10);
        objectMapper = new ObjectMapper();

        verifierNode = new VerifierNode(database, sourceControl, userLlmClientFactory, agentConfig, objectMapper, null);

        finding = new Vulnerability("VULN-1", "src/App.java", 42,
                "String q = \"SELECT * FROM users WHERE id=\" + id;",
                Severity.HIGH, "SQL_INJECTION", "Unsanitized SQL concatenation", "java");

        runRecord = new AgentRunRecord("run-1", "thread-1", "VULN-1", "fp-1", "/tmp/ws",
                AgentPhase.VERIFYING, AgentRunStatus.ACTIVE, 3, 0, 15,
                true, true, true, true, null, "AGENT_REASONING_SECRET", null, null, LocalDateTime.now());

        publicationRecord = new RunPublicationRecord("run-1", "user-1", 100L, 10L, "report-1",
                "main", "abc123", "/tmp/ws", "auditagent/fix-vuln-1",
                null, null, null, null, null, null, null, null, null);

        when(database.getAgentRun("run-1")).thenReturn(Optional.of(runRecord));
        when(database.getRunPublication("run-1")).thenReturn(Optional.of(publicationRecord));
        when(sourceControl.changedFiles(Path.of("/tmp/ws"))).thenReturn(List.of("src/App.java"));
        when(sourceControl.workspaceDiff(Path.of("/tmp/ws"))).thenReturn(
                "diff --git a/src/App.java b/src/App.java\n-SELECT * FROM users WHERE id=\" + id\n+PreparedStatement ps = conn.prepareStatement(\"SELECT * FROM users WHERE id = ?\");");
        when(database.getVerificationEvidence("run-1")).thenReturn(Map.of(
                "BUILD", "mvn compile succeeded",
                "RESCAN", "0 findings",
                "INDEPENDENT_VERIFIER", "OLD_VERDICT_DO_NOT_LEAK",
                "AGENT_NOTES", "UNALLOWED_REASONING_DO_NOT_LEAK"));
        when(userLlmClientFactory.getVerifierModel("user-1")).thenReturn(verifierModel);
        when(userLlmClientFactory.getVerifierModelName("user-1")).thenReturn("verifier-model");
    }

    @Test
    void passesValidPatchAndPersistsStructuredVerdict() throws Exception {
        when(verifierModel.chat(any(ChatRequest.class))).thenReturn(
                ChatResponse.builder()
                        .aiMessage(AiMessage.from("{\"verdict\":\"PASS\",\"reasons\":[\"Parameterized query eliminates SQLi\",\"Minimal diff\"]}"))
                        .build());

        Map<String, Object> result = verifierNode.apply(baseState(0));

        assertEquals(VerifierVerdict.PASS, result.get("verifierVerdict"));
        assertEquals(false, result.get("verifierShouldRetry"));
        assertEquals(0, result.get("verifierRetryCount"));
        assertEquals(List.of("Parameterized query eliminates SQLi", "Minimal diff"), result.get("verifierReasons"));

        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(database).addVerificationResult(eq("run-1"), eq(VerifierVerdict.VERIFICATION_KIND),
                eq(VerifierVerdict.PASS), jsonCaptor.capture(), isNull());
        VerifierVerdict persisted = objectMapper.readValue(jsonCaptor.getValue(), VerifierVerdict.class);
        assertEquals(VerifierVerdict.PASS, persisted.verdict());
        assertEquals(1, persisted.attempt());
        assertEquals(2, persisted.maxAttempts());
        assertEquals("verifier-model", persisted.modelName());
    }

    @Test
    void failsPatchAndSignalsRetryWhenBudgetRemains() throws Exception {
        when(verifierModel.chat(any(ChatRequest.class))).thenReturn(
                ChatResponse.builder()
                        .aiMessage(AiMessage.from("```json\n{\"verdict\":\"FAIL\",\"reasons\":[\"Still interpolates ORDER BY\"]}\n```"))
                        .build());

        Map<String, Object> result = verifierNode.apply(baseState(0));

        assertEquals(VerifierVerdict.FAIL, result.get("verifierVerdict"));
        assertEquals(true, result.get("verifierShouldRetry"));
        assertEquals(1, result.get("verifierRetryCount"));
        assertEquals(List.of("Still interpolates ORDER BY"), result.get("verifierReasons"));
        verify(database).addVerificationResult(eq("run-1"), eq(VerifierVerdict.VERIFICATION_KIND),
                eq(VerifierVerdict.FAIL), anyString(), isNull());
    }

    @Test
    void exhaustsRetriesAndProceedsWithoutRetrying() throws Exception {
        when(verifierModel.chat(any(ChatRequest.class))).thenReturn(
                ChatResponse.builder()
                        .aiMessage(AiMessage.from("{\"verdict\":\"FAIL\",\"reasons\":[\"Weakened input validation\"]}"))
                        .build());

        Map<String, Object> result = verifierNode.apply(baseState(1));

        assertEquals(VerifierVerdict.FAIL, result.get("verifierVerdict"));
        assertEquals(false, result.get("verifierShouldRetry"));
        assertEquals(1, result.get("verifierRetryCount"));
        assertTrue(String.valueOf(result.get("workflowMessage")).contains("exhausting retries"));
    }

    @Test
    void failsOpenAsUnavailableWhenModelThrowsOrReturnsMalformedOutput() throws Exception {
        when(verifierModel.chat(any(ChatRequest.class))).thenThrow(new RuntimeException("provider timeout"));

        Map<String, Object> errorResult = verifierNode.apply(baseState(0));
        assertEquals(VerifierVerdict.UNAVAILABLE, errorResult.get("verifierVerdict"));
        assertEquals(false, errorResult.get("verifierShouldRetry"));
        assertTrue(errorResult.get("verifierReasons").toString().contains("provider timeout"));

        when(verifierModel.chat(any(ChatRequest.class))).thenReturn(
                ChatResponse.builder().aiMessage(AiMessage.from("not json at all")).build());

        Map<String, Object> malformedResult = verifierNode.apply(baseState(0));
        assertEquals(VerifierVerdict.UNAVAILABLE, malformedResult.get("verifierVerdict"));
        assertEquals(false, malformedResult.get("verifierShouldRetry"));
    }

    @Test
    void bypassesEmptyDiffAndDisabledVerifier() throws Exception {
        when(sourceControl.changedFiles(Path.of("/tmp/ws"))).thenReturn(List.of());

        Map<String, Object> emptyResult = verifierNode.apply(baseState(0));
        assertEquals(VerifierVerdict.SKIPPED, emptyResult.get("verifierVerdict"));
        assertEquals(false, emptyResult.get("verifierShouldRetry"));
        verifyNoInteractions(verifierModel);
        verify(database, never()).addVerificationResult(any(), any(), any(), any(), any());

        agentConfig.setVerifierEnabled(false);
        when(sourceControl.changedFiles(Path.of("/tmp/ws"))).thenReturn(List.of("src/App.java"));
        Map<String, Object> disabledResult = verifierNode.apply(baseState(0));
        assertEquals(VerifierVerdict.SKIPPED, disabledResult.get("verifierVerdict"));
        verifyNoInteractions(verifierModel);
    }

    @Test
    void flagsDiffTruncationInPromptAndVerdictReasons() throws Exception {
        agentConfig.setVerifierMaxDiffChars(1000);
        String largeDiff = "+" + "a".repeat(1500);
        when(sourceControl.workspaceDiff(Path.of("/tmp/ws"))).thenReturn(largeDiff);
        when(verifierModel.chat(any(ChatRequest.class))).thenReturn(
                ChatResponse.builder()
                        .aiMessage(AiMessage.from("{\"verdict\":\"PASS\",\"reasons\":[\"Visible hunk looks safe\"]}"))
                        .build());

        Map<String, Object> result = verifierNode.apply(baseState(0));

        ArgumentCaptor<ChatRequest> reqCaptor = ArgumentCaptor.forClass(ChatRequest.class);
        verify(verifierModel).chat(reqCaptor.capture());
        String userPrompt = ((UserMessage) reqCaptor.getValue().messages().get(1)).singleText();
        assertTrue(userPrompt.contains("truncated"));

        @SuppressWarnings("unchecked")
        List<String> reasons = (List<String>) result.get("verifierReasons");
        assertTrue(reasons.stream().anyMatch(r -> r.toLowerCase().contains("truncated")));
    }

    @Test
    void enforcesStrictPromptInputIsolation() throws Exception {
        when(verifierModel.chat(any(ChatRequest.class))).thenReturn(
                ChatResponse.builder()
                        .aiMessage(AiMessage.from("{\"verdict\":\"PASS\",\"reasons\":[\"Clean fix\"]}"))
                        .build());

        WorkflowState state = baseState(0);
        Map<String, Object> dirtyData = new HashMap<>(state.data());
        dirtyData.put("finalResponse", "SECRET_FINAL_RESPONSE_REASONING");
        dirtyData.put("finalSummary", "SECRET_FINAL_SUMMARY_REASONING");
        dirtyData.put("supervisorReasoning", "SECRET_SUPERVISOR_REASONING");
        dirtyData.put("agentOutputs", Map.of("ROOT_CAUSE_ANALYSIS", "SECRET_STAGE_REASONING"));
        dirtyData.put("trajectory", List.of(Map.of("thought", "SECRET_TRAJECTORY_THOUGHT")));

        verifierNode.apply(new WorkflowState(dirtyData));

        ArgumentCaptor<ChatRequest> reqCaptor = ArgumentCaptor.forClass(ChatRequest.class);
        verify(verifierModel).chat(reqCaptor.capture());
        String userPrompt = ((UserMessage) reqCaptor.getValue().messages().get(1)).singleText();

        assertTrue(userPrompt.contains("VULN-1"));
        assertTrue(userPrompt.contains("PreparedStatement"));
        assertTrue(userPrompt.contains("mvn compile succeeded"));
        assertTrue(userPrompt.contains("0 findings"));
        assertFalse(userPrompt.contains("AGENT_REASONING_SECRET"));
        assertFalse(userPrompt.contains("SECRET_FINAL_RESPONSE_REASONING"));
        assertFalse(userPrompt.contains("SECRET_FINAL_SUMMARY_REASONING"));
        assertFalse(userPrompt.contains("SECRET_SUPERVISOR_REASONING"));
        assertFalse(userPrompt.contains("SECRET_STAGE_REASONING"));
        assertFalse(userPrompt.contains("SECRET_TRAJECTORY_THOUGHT"));
        assertFalse(userPrompt.contains("OLD_VERDICT_DO_NOT_LEAK"));
        assertFalse(userPrompt.contains("UNALLOWED_REASONING_DO_NOT_LEAK"));
    }

    @Test
    void graphRoutesFailBackToAgentLoopWithAttemptScopedCheckpointAndPreservesInterrupt() throws Exception {
        @SuppressWarnings("unchecked")
        CompiledGraph<MultiAgentState> mockInner = mock(CompiledGraph.class);
        MultiAgentRemediationGraph multiAgent = mock(MultiAgentRemediationGraph.class);
        when(multiAgent.getGraph()).thenReturn(mockInner);
        when(mockInner.invoke(any(GraphInput.class), any(RunnableConfig.class))).thenAnswer(inv -> {
            return Optional.of(new MultiAgentState(Map.of(
                    "finalResponse", "attempt-done",
                    "compilePassed", true,
                    "rescanPassed", true)));
        });

        ValidateAccessNode validateAccess = mock(ValidateAccessNode.class);
        when(validateAccess.apply(any())).thenReturn(Map.of("workflowMessage", "ok"));
        CloneWorkspaceNode cloneWorkspace = mock(CloneWorkspaceNode.class);
        when(cloneWorkspace.apply(any())).thenReturn(Map.of(
                "runId", "run-1",
                "vulnerability", finding,
                "repoPath", "/tmp/ws"));
        ApprovalReadyNode approvalReady = mock(ApprovalReadyNode.class);
        when(approvalReady.apply(any())).thenReturn(Map.of("workflowMessage", "ready"));
        ConversationMemoryService memoryService = mock(ConversationMemoryService.class);

        AtomicInteger verifyCalls = new AtomicInteger();
        when(verifierModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            if (verifyCalls.incrementAndGet() == 1) {
                return ChatResponse.builder()
                        .aiMessage(AiMessage.from("{\"verdict\":\"FAIL\",\"reasons\":[\"Missing null guard\"]}"))
                        .build();
            }
            return ChatResponse.builder()
                    .aiMessage(AiMessage.from("{\"verdict\":\"PASS\",\"reasons\":[\"Fixed null guard\"]}"))
                    .build();
        });

        DatabaseCheckpointSaver saver = mock(DatabaseCheckpointSaver.class);
        MemorySaver mem = new MemorySaver();
        when(saver.get(any())).thenAnswer(inv -> mem.get(inv.getArgument(0)));
        when(saver.list(any())).thenAnswer(inv -> mem.list(inv.getArgument(0)));
        when(saver.put(any(), any())).thenAnswer(inv -> mem.put(inv.getArgument(0), inv.getArgument(1)));
        when(saver.release(any())).thenAnswer(inv -> mem.release(inv.getArgument(0)));

        RemediationWorkflowGraph workflowGraph = new RemediationWorkflowGraph(
                validateAccess, cloneWorkspace, verifierNode, approvalReady,
                mock(RejectNode.class), mock(PublicationNode.class),
                mock(RemediationGraph.class), multiAgent, saver, agentConfig, memoryService);

        RunnableConfig outerConfig = RunnableConfig.builder().threadId("thread-1-VULN-1").build();
        Map<String, Object> init = Map.of(
                "authenticatedUser", new AuthenticatedUser("user-1", 1L, "octo", "Octo", "", "csrf"),
                "threadId", "thread-1",
                "repositoryId", 100L,
                "branch", "main",
                "vulnerabilityId", "VULN-1");

        WorkflowState paused = null;
        String lastNode = null;
        for (var nodeOutput : workflowGraph.getGraph().stream(GraphInput.args(init), outerConfig)) {
            lastNode = nodeOutput.node();
            paused = nodeOutput.state();
        }
        assertNotNull(paused);
        assertEquals("approval_ready", lastNode);

        ArgumentCaptor<RunnableConfig> cfgCaptor = ArgumentCaptor.forClass(RunnableConfig.class);
        verify(mockInner, times(2)).invoke(any(GraphInput.class), cfgCaptor.capture());
        assertEquals("thread-1:run-1", cfgCaptor.getAllValues().get(0).threadId().orElse(""));
        assertEquals("thread-1:run-1:attempt-1", cfgCaptor.getAllValues().get(1).threadId().orElse(""));
        verify(memoryService).forgetHistory("thread-1:run-1:attempt-1");
        verify(approvalReady, times(1)).apply(any());
        assertEquals("thread-1", paused.getThreadId());
        assertEquals(VerifierVerdict.PASS, paused.getVerifierVerdict());
        assertEquals(1, paused.getVerifierRetryCount());

        // Ensure interruptBefore("process_decision") paused properly with persisted checkpoint.
        verify(mockInner, times(2)).invoke(any(GraphInput.class), any(RunnableConfig.class));
        assertTrue(mem.get(outerConfig).isPresent());
    }

    @Test
    void initNodeInjectsVerifierFeedbackOnRetryAttempt() throws Exception {
        ConversationMemoryService memoryService = mock(ConversationMemoryService.class);
        SkillManagerService skillManager = mock(SkillManagerService.class);
        when(skillManager.getSkill(anyString())).thenReturn(null);
        InitNode initNode = new InitNode(agentConfig, memoryService, null, skillManager, database);

        Map<String, Object> data = new HashMap<>(baseState(1).data());
        data.put("verifierReasons", List.of("Query still vulnerable to second-order SQLi"));
        initNode.apply(new com.cb.auditagent.graph.RemediationState(data));

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(memoryService).addUserMessage(eq("thread-1"), eq("run-1"), promptCaptor.capture());
        assertTrue(promptCaptor.getValue().contains("Independent Verifier Feedback (Retry Attempt 1)"));
        assertTrue(promptCaptor.getValue().contains("Query still vulnerable to second-order SQLi"));
    }

    private WorkflowState baseState(int retryCount) {
        Map<String, Object> data = new HashMap<>();
        data.put("authenticatedUser", new AuthenticatedUser("user-1", 1L, "octo", "Octo", "", "csrf"));
        data.put("userId", "user-1");
        data.put("threadId", "thread-1");
        data.put("runId", "run-1");
        data.put("vulnerability", finding);
        data.put("repoPath", "/tmp/ws");
        data.put("compilePassed", true);
        data.put("rescanPassed", true);
        data.put("testsPassed", true);
        data.put("testsAttempted", true);
        data.put("verifierRetryCount", retryCount);
        return new WorkflowState(data);
    }
}
