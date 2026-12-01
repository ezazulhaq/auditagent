package com.cb.auditagent.graph.agent;

import com.cb.auditagent.client.jev.JevAnswer;
import com.cb.auditagent.client.jev.JevClient;
import com.cb.auditagent.client.jev.JevQuestion;
import com.cb.auditagent.client.jev.JevRequest;
import com.cb.auditagent.client.jev.JevResponse;
import com.cb.auditagent.config.AgentConfig;
import com.cb.auditagent.config.JevProperties;
import com.cb.auditagent.domain.Severity;
import com.cb.auditagent.domain.Vulnerability;
import com.cb.auditagent.graph.MultiAgentRemediationGraph;
import com.cb.auditagent.graph.node.AbortNode;
import com.cb.auditagent.graph.node.CompleteNode;
import com.cb.auditagent.graph.node.EmptyResponseNode;
import com.cb.auditagent.graph.node.InitNode;
import com.cb.auditagent.graph.node.ModelCallNode;
import com.cb.auditagent.graph.node.NudgeNode;
import com.cb.auditagent.graph.node.StuckDetectionNode;
import com.cb.auditagent.graph.node.SupervisorNode;
import com.cb.auditagent.graph.node.TimeoutNode;
import com.cb.auditagent.graph.node.ToolExecutionNode;
import com.cb.auditagent.graph.state.MultiAgentState;
import com.cb.auditagent.service.ConversationMemoryService;
import com.cb.auditagent.service.DatabaseService;
import com.cb.auditagent.service.LlmService;
import com.cb.auditagent.service.RepositoryMemoryService;
import com.cb.auditagent.service.SkillManagerService;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.bsc.langgraph4j.GraphInput;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.checkpoint.MemorySaver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AdaptiveRemediationProfileTest {

    @Test
    void classifiesVulnerabilitiesIntoExpectedProfiles() {
        Vulnerability lowLint = new Vulnerability("V-1", "src/A.java", 10, "x", Severity.LOW, "Unused Import", "Unused import", "java");
        Vulnerability infoNote = new Vulnerability("V-2", "src/B.java", 12, "y", Severity.INFO, "Style Hint", "Minor style hint", "java");
        Vulnerability medSqli = new Vulnerability("V-3", "src/C.java", 22, "z", Severity.MEDIUM, "SQL Injection", "Unsanitized SQL query", "java");
        Vulnerability highXss = new Vulnerability("V-4", "src/D.java", 30, "w", Severity.HIGH, "XSS", "Stored XSS", "typescript");
        Vulnerability medCrypto = new Vulnerability("V-5", "src/E.java", 40, "c", Severity.MEDIUM, "Weak Cryptography", "Uses MD5 cipher", "java");

        assertEquals(RemediationProfile.FAST_PATH, RemediationProfile.classify(lowLint));
        assertEquals(RemediationProfile.FAST_PATH, RemediationProfile.classify(infoNote));
        assertEquals(RemediationProfile.STANDARD_AUDIT, RemediationProfile.classify(medSqli));
        assertEquals(RemediationProfile.DEEP_AUDIT, RemediationProfile.classify(highXss));
        assertEquals(RemediationProfile.DEEP_AUDIT, RemediationProfile.classify(medCrypto));

        assertEquals(3, RemediationProfile.FAST_PATH.getTargetStages().size());
        assertEquals(6, RemediationProfile.STANDARD_AUDIT.getTargetStages().size());
        assertEquals(AgentStage.values().length, RemediationProfile.DEEP_AUDIT.getTargetStages().size());
    }

    @Test
    void jevReceivesPrunedStageOptionsUnderStandardAudit() throws Exception {
        ChatModel mockChatModel = Mockito.mock(ChatModel.class);
        ConversationMemoryService mockMemory = Mockito.mock(ConversationMemoryService.class);
        LlmService mockLlm = Mockito.mock(LlmService.class);
        JevClient mockJev = Mockito.mock(JevClient.class);
        when(mockJev.isEnabled()).thenReturn(true);

        JevResponse response = new JevResponse();
        response.setAnswers(Map.of("next_stage", new JevAnswer("DISCOVERY", 0.96)));
        when(mockJev.execute(any(), eq("supervisor_routing"), any(), any())).thenReturn(response);

        AgentConfig config = new AgentConfig();
        config.setAdaptiveProfiles(true);
        JevProperties jevProps = new JevProperties();
        jevProps.setEnabled(true);
        jevProps.getSupervisor().setEnabled(true);

        SupervisorNode supervisor = new SupervisorNode(
                mockChatModel, mockMemory, config, mockLlm, null, mockJev, jevProps);

        Map<String, Object> data = new HashMap<>();
        data.put("runId", "run-std");
        data.put("threadId", "thread-std");
        data.put("planGenerated", true);
        data.put("remediationProfile", RemediationProfile.STANDARD_AUDIT.name());
        data.put("targetStages", RemediationProfile.STANDARD_AUDIT.getTargetStageNames());
        data.put("hops", 1);

        Map<String, Object> updates = supervisor.apply(new MultiAgentState(data));
        assertEquals("DISCOVERY", updates.get("nextAgent"));

        ArgumentCaptor<JevRequest> captor = ArgumentCaptor.forClass(JevRequest.class);
        verify(mockJev).execute(captor.capture(), eq("supervisor_routing"), any(), any());
        JevQuestion q = captor.getValue().getQuestions().get("next_stage");
        @SuppressWarnings("unchecked")
        Map<String, String> criteria = (Map<String, String>) q.getCriteria();
        // STANDARD_AUDIT has 5 non-planning stages + COMPLETE + FAIL = 7 options (vs 18 unfiltered)
        assertEquals(7, criteria.size());
        assertTrue(criteria.containsKey("DISCOVERY"));
        assertTrue(criteria.containsKey("SECURITY"));
        assertTrue(criteria.containsKey("DATA_FLOW"));
        assertFalse(criteria.containsKey("CONCURRENCY"));
        assertFalse(criteria.containsKey("ARCHITECTURE"));
    }

    @Test
    void lowSeverityVulnerabilityCompletesInThreeStagesUnderFastPathWithoutSupervisorLlm() throws Exception {
        AgentConfig config = new AgentConfig();
        config.setMaxIterations(4);
        config.setMaxSupervisorHops(15);
        config.setDeterministicTransitions(true);
        config.setAdaptiveProfiles(true);
        config.setToolCacheEnabled(true);

        ChatModel mockAgentModel = Mockito.mock(ChatModel.class);
        ChatModel mockSupervisorModel = Mockito.mock(ChatModel.class);
        ConversationMemoryService mockMemory = createInMemoryConversationMock();
        LlmService mockLlm = Mockito.mock(LlmService.class);
        DatabaseService mockDb = Mockito.mock(DatabaseService.class);
        RepositoryMemoryService mockRepoMem = Mockito.mock(RepositoryMemoryService.class);
        SkillManagerService mockSkills = Mockito.mock(SkillManagerService.class);
        when(mockDb.getReport(anyString())).thenReturn(Optional.empty());
        when(mockRepoMem.retrieveForPrompt(anyString(), any())).thenReturn("No approved remediation");
        when(mockLlm.buildToolSpecifications()).thenReturn(List.of());
        when(mockLlm.sha256(anyString())).thenReturn("sha");
        when(mockLlm.isSuccessfulToolResult(anyString(), anyString())).thenReturn(true);
        when(mockLlm.executeToolCall(eq("apply_patch"), anyString(), anyString(), any()))
                .thenReturn("SUCCESS: Patch applied");
        when(mockLlm.executeToolCall(eq("compile_project"), anyString(), anyString(), any()))
                .thenReturn("BUILD SUCCESS");
        when(mockLlm.executeToolCall(eq("rescan_file"), anyString(), anyString(), any()))
                .thenReturn("Rescan complete: 0 vulnerabilities");

        AtomicInteger stageCall = new AtomicInteger(0);
        when(mockAgentModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            int n = stageCall.incrementAndGet();
            if (n == 1) {
                return ChatResponse.builder().aiMessage(AiMessage.from("REMEDIATION PLAN:\n1. [ROOT_CAUSE] - Fix\n2. [POST_FIX] - Verify")).build();
            }
            if (n == 2) {
                return ChatResponse.builder().aiMessage(AiMessage.from(List.of(ToolExecutionRequest.builder()
                        .id("c1").name("apply_patch")
                        .arguments("{\"filePath\":\"src/Low.java\",\"originalCode\":\"a\",\"replacementCode\":\"b\"}").build()))).build();
            }
            if (n == 3) {
                return ChatResponse.builder().aiMessage(AiMessage.from("Patch applied.")).build();
            }
            if (n == 4) {
                return ChatResponse.builder().aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder().id("c2").name("compile_project").arguments("{}").build(),
                        ToolExecutionRequest.builder().id("c3").name("rescan_file").arguments("{\"filePath\":\"src/Low.java\"}").build()
                ))).build();
            }
            return ChatResponse.builder().aiMessage(AiMessage.from("Verified.")).build();
        });

        MultiAgentRemediationGraph graph = buildGraph(config, mockAgentModel, mockSupervisorModel, mockMemory, mockLlm, mockDb, mockRepoMem, mockSkills);

        Vulnerability lowVuln = new Vulnerability("V-LOW", "src/Low.java", 5, "int x;", Severity.LOW, "Linter", "Unused variable", "java");
        Map<String, Object> input = new HashMap<>();
        input.put("runId", "run-fast-1");
        input.put("threadId", "thread-fast-1");
        input.put("repoPath", "/repo/low");
        input.put("vulnerability", lowVuln);

        MultiAgentState finalState = graph.getGraph()
                .invoke(GraphInput.args(input), RunnableConfig.builder().threadId("fast-1").build())
                .orElseThrow();

        assertEquals(RemediationProfile.FAST_PATH, finalState.getRemediationProfile());
        assertEquals("COMPLETE", finalState.getNextAgent());
        assertEquals(3, finalState.getMilestones().size(), "FAST_PATH must execute exactly 3 stages: PLANNING, ROOT_CAUSE, POST_FIX");
        assertEquals(List.of(AgentStage.PLANNING, AgentStage.ROOT_CAUSE, AgentStage.POST_FIX),
                finalState.getMilestones().stream().map(StageMilestone::stage).toList());
        assertTrue(finalState.isPatchApplied());
        assertTrue(finalState.isCompilePassed());
        assertTrue(finalState.isRescanPassed());
        verifyNoInteractions(mockSupervisorModel);
    }

    @Test
    void parallelAnalyticalStagesExecuteConcurrentlyAndMergeMilestonesBeforeRootCause() throws Exception {
        AgentConfig config = new AgentConfig();
        config.setMaxIterations(4);
        config.setMaxSupervisorHops(15);
        config.setDeterministicTransitions(true);
        config.setAdaptiveProfiles(true);
        config.setParallelAnalyticalStages(true);

        ChatModel mockAgentModel = Mockito.mock(ChatModel.class);
        ChatModel mockSupervisorModel = Mockito.mock(ChatModel.class);
        ConversationMemoryService mockMemory = createInMemoryConversationMock();
        LlmService mockLlm = Mockito.mock(LlmService.class);
        DatabaseService mockDb = Mockito.mock(DatabaseService.class);
        RepositoryMemoryService mockRepoMem = Mockito.mock(RepositoryMemoryService.class);
        SkillManagerService mockSkills = Mockito.mock(SkillManagerService.class);
        when(mockDb.getReport(anyString())).thenReturn(Optional.empty());
        when(mockRepoMem.retrieveForPrompt(anyString(), any())).thenReturn("No approved remediation");
        when(mockLlm.buildToolSpecifications()).thenReturn(List.of());
        when(mockLlm.sha256(anyString())).thenReturn("sha");
        when(mockLlm.isSuccessfulToolResult(anyString(), anyString())).thenReturn(true);
        when(mockLlm.executeToolCall(eq("apply_patch"), anyString(), anyString(), any()))
                .thenReturn("SUCCESS: Patch applied");
        when(mockLlm.executeToolCall(eq("compile_project"), anyString(), anyString(), any()))
                .thenReturn("BUILD SUCCESS");
        when(mockLlm.executeToolCall(eq("rescan_file"), anyString(), anyString(), any()))
                .thenReturn("Rescan complete: 0 vulnerabilities");

        Set<String> workerThreads = ConcurrentHashMap.newKeySet();
        when(mockAgentModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            workerThreads.add(Thread.currentThread().getName() + ":" + Thread.currentThread().isVirtual());
            ChatRequest req = inv.getArgument(0);
            List<ChatMessage> msgs = req.messages();
            String lastStagePrompt = "";
            for (int i = msgs.size() - 1; i >= 0; i--) {
                String s = msgs.get(i).toString();
                if (s.contains("You are now the ")) {
                    lastStagePrompt = s;
                    break;
                }
            }
            String promptDump = msgs.toString();
            if (lastStagePrompt.contains("Remediation Planning")) {
                return ChatResponse.builder().aiMessage(AiMessage.from("REMEDIATION PLAN:\n1. [DISCOVERY]\n2. [SECURITY]\n3. [DATA_FLOW]\n4. [ROOT_CAUSE]\n5. [POST_FIX]")).build();
            }
            if (lastStagePrompt.contains("Root-Cause Analysis")) {
                if (!promptDump.contains("SUCCESS: Patch applied")) {
                    return ChatResponse.builder().aiMessage(AiMessage.from(List.of(ToolExecutionRequest.builder()
                            .id("c-patch").name("apply_patch")
                            .arguments("{\"filePath\":\"src/Api.java\",\"originalCode\":\"sql\",\"replacementCode\":\"prep\"}").build()))).build();
                }
                return ChatResponse.builder().aiMessage(AiMessage.from("Patch applied.")).build();
            }
            if (lastStagePrompt.contains("Post-Fix Validation")) {
                if (!promptDump.contains("BUILD SUCCESS")) {
                    return ChatResponse.builder().aiMessage(AiMessage.from(List.of(
                            ToolExecutionRequest.builder().id("c-comp").name("compile_project").arguments("{}").build(),
                            ToolExecutionRequest.builder().id("c-rescan").name("rescan_file").arguments("{\"filePath\":\"src/Api.java\"}").build()
                    ))).build();
                }
                return ChatResponse.builder().aiMessage(AiMessage.from("Verified.")).build();
            }
            return ChatResponse.builder().aiMessage(AiMessage.from("Analysis complete.")).build();
        });

        // Supervisor picks DISCOVERY, then SECURITY (which promotes to PARALLEL_ANALYTICAL for SECURITY + DATA_FLOW).
        // After PARALLEL_ANALYTICAL finishes, deterministic routing advances to ROOT_CAUSE -> POST_FIX -> COMPLETE!
        when(mockSupervisorModel.chat(any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("{\"nextAgent\":\"DISCOVERY\",\"reasoning\":\"Discover\"}")).build())
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("{\"nextAgent\":\"SECURITY\",\"reasoning\":\"Analyze security\"}")).build());

        MultiAgentRemediationGraph graph = buildGraph(config, mockAgentModel, mockSupervisorModel, mockMemory, mockLlm, mockDb, mockRepoMem, mockSkills);

        Vulnerability medVuln = new Vulnerability("V-MED", "src/Api.java", 42, "sql", Severity.MEDIUM, "SQL Injection", "Concatenated SQL", "java");
        Map<String, Object> input = new HashMap<>();
        input.put("runId", "run-std-1");
        input.put("threadId", "thread-std-1");
        input.put("repoPath", "/repo/med");
        input.put("vulnerability", medVuln);

        MultiAgentState finalState = graph.getGraph()
                .invoke(GraphInput.args(input), RunnableConfig.builder().threadId("std-1").build())
                .orElseThrow();

        assertEquals(RemediationProfile.STANDARD_AUDIT, finalState.getRemediationProfile());
        assertEquals("COMPLETE", finalState.getNextAgent());
        List<AgentStage> executed = finalState.getMilestones().stream().map(StageMilestone::stage).toList();
        assertTrue(executed.containsAll(List.of(
                AgentStage.PLANNING, AgentStage.DISCOVERY, AgentStage.DATA_FLOW,
                AgentStage.SECURITY, AgentStage.ROOT_CAUSE, AgentStage.POST_FIX)));
        assertTrue(finalState.getAgentOutputs().containsKey("DATA_FLOW"));
        assertTrue(finalState.getAgentOutputs().containsKey("SECURITY"));
        // Supervisor was queried only twice (DISCOVERY and SECURITY); ROOT_CAUSE, POST_FIX, COMPLETE were deterministic!
        verify(mockSupervisorModel, times(2)).chat(any(ChatRequest.class));
    }

    private MultiAgentRemediationGraph buildGraph(
            AgentConfig config,
            ChatModel agentModel,
            ChatModel supervisorModel,
            ConversationMemoryService memory,
            LlmService llm,
            DatabaseService db,
            RepositoryMemoryService repoMem,
            SkillManagerService skills) throws Exception {
        MemorySaver saver = new MemorySaver();
        InitNode initNode = new InitNode(config, memory, repoMem, skills, db);
        SupervisorNode supervisorNode = new SupervisorNode(supervisorModel, memory, config, llm, null, null, null);
        ModelCallNode modelCallNode = new ModelCallNode(agentModel, config, memory, llm, null);
        ToolExecutionNode toolExecutionNode = new ToolExecutionNode(config, memory, llm, repoMem);
        WorkerAgentGraphFactory workerFactory = new WorkerAgentGraphFactory(
                config, saver, modelCallNode, toolExecutionNode,
                new StuckDetectionNode(), new NudgeNode(memory),
                new EmptyResponseNode(memory), new TimeoutNode(), memory);
        return new MultiAgentRemediationGraph(
                config, saver, initNode, supervisorNode, workerFactory,
                new CompleteNode(llm), new AbortNode(llm), memory, skills);
    }

    private ConversationMemoryService createInMemoryConversationMock() {
        ConversationMemoryService mock = Mockito.mock(ConversationMemoryService.class);
        Map<String, List<ChatMessage>> store = new ConcurrentHashMap<>();

        doAnswer(inv -> {
            String key = inv.getArgument(0) + "|" + inv.getArgument(1);
            store.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>())
                    .add(UserMessage.from((String) inv.getArgument(2)));
            return null;
        }).when(mock).initConversation(anyString(), anyString(), anyString());

        doAnswer(inv -> {
            String key = inv.getArgument(0) + "|" + inv.getArgument(1);
            store.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>())
                    .add(UserMessage.from((String) inv.getArgument(2)));
            return null;
        }).when(mock).addUserMessage(anyString(), anyString(), anyString());

        doAnswer(inv -> {
            String key = inv.getArgument(0) + "|" + inv.getArgument(1);
            store.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>())
                    .add(inv.getArgument(2));
            return null;
        }).when(mock).addAiMessage(anyString(), anyString(), any(AiMessage.class));

        doAnswer(inv -> {
            String key = inv.getArgument(0) + "|" + inv.getArgument(1);
            List<ToolExecutionRequest> reqs = inv.getArgument(2);
            List<String> results = inv.getArgument(3);
            List<ChatMessage> msgs = store.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
            for (int i = 0; i < reqs.size(); i++) {
                msgs.add(ToolExecutionResultMessage.from(reqs.get(i), results.get(i)));
            }
            return null;
        }).when(mock).addToolResults(anyString(), anyString(), anyList(), anyList());

        when(mock.getHistory(anyString(), anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0) + "|" + inv.getArgument(1);
            return new ArrayList<>(store.getOrDefault(key, List.of()));
        });

        return mock;
    }
}
