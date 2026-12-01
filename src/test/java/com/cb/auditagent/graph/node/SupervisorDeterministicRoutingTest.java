package com.cb.auditagent.graph.node;

import com.cb.auditagent.client.jev.JevClient;
import com.cb.auditagent.config.AgentConfig;
import com.cb.auditagent.config.JevProperties;
import com.cb.auditagent.graph.agent.AgentStage;
import com.cb.auditagent.graph.state.MultiAgentState;
import com.cb.auditagent.service.ConversationMemoryService;
import com.cb.auditagent.service.LlmService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SupervisorDeterministicRoutingTest {

    private ChatModel mockChatModel;
    private JevClient mockJevClient;
    private AgentConfig agentConfig;
    private SupervisorNode supervisorNode;

    @BeforeEach
    void setUp() {
        mockChatModel = Mockito.mock(ChatModel.class);
        ConversationMemoryService mockMemoryService = Mockito.mock(ConversationMemoryService.class);
        LlmService mockLlmService = Mockito.mock(LlmService.class);
        mockJevClient = Mockito.mock(JevClient.class);
        when(mockJevClient.isEnabled()).thenReturn(true);

        agentConfig = new AgentConfig();
        agentConfig.setMaxSupervisorHops(25);
        agentConfig.setMaxStageRetries(3);
        agentConfig.setDeterministicTransitions(true);

        JevProperties jevProperties = new JevProperties();
        jevProperties.setEnabled(true);
        jevProperties.getSupervisor().setEnabled(true);

        supervisorNode = new SupervisorNode(
                mockChatModel,
                mockMemoryService,
                agentConfig,
                mockLlmService,
                null,
                mockJevClient,
                jevProperties
        );
    }

    @Test
    void rootCauseWithPatchAppliedTransitionsDeterministicallyToPostFix() throws Exception {
        Map<String, Object> data = new HashMap<>();
        data.put("runId", "run-det-1");
        data.put("threadId", "thread-det-1");
        data.put("planGenerated", true);
        data.put("lastStage", AgentStage.ROOT_CAUSE.name());
        data.put("patchApplied", true);
        data.put("hops", 2);

        Map<String, Object> updates = supervisorNode.apply(new MultiAgentState(data));

        assertEquals("POST_FIX", updates.get("nextAgent"));
        assertEquals(3, updates.get("hops"));
        verifyNoInteractions(mockChatModel);
        verify(mockJevClient, never()).execute(any(), any(), any(), any());
    }

    @Test
    void postFixVerifiedWithoutTestsTransitionsDeterministicallyToComplete() throws Exception {
        Map<String, Object> data = new HashMap<>();
        data.put("runId", "run-det-2");
        data.put("threadId", "thread-det-2");
        data.put("planGenerated", true);
        data.put("lastStage", AgentStage.POST_FIX.name());
        data.put("patchApplied", true);
        data.put("compilePassed", true);
        data.put("rescanPassed", true);
        data.put("testsAttempted", false);
        data.put("testsPassed", false);
        data.put("hops", 3);

        Map<String, Object> updates = supervisorNode.apply(new MultiAgentState(data));

        assertEquals("COMPLETE", updates.get("nextAgent"));
        verifyNoInteractions(mockChatModel);
        verify(mockJevClient, never()).execute(any(), any(), any(), any());
    }

    @Test
    void postFixVerifiedWithTestsTransitionsDeterministicallyToComplete() throws Exception {
        Map<String, Object> data = new HashMap<>();
        data.put("runId", "run-det-3");
        data.put("threadId", "thread-det-3");
        data.put("planGenerated", true);
        data.put("lastStage", AgentStage.POST_FIX.name());
        data.put("patchApplied", true);
        data.put("compilePassed", true);
        data.put("rescanPassed", true);
        data.put("testsAttempted", true);
        data.put("testsPassed", true);
        data.put("hops", 3);

        Map<String, Object> updates = supervisorNode.apply(new MultiAgentState(data));

        assertEquals("COMPLETE", updates.get("nextAgent"));
        verifyNoInteractions(mockChatModel);
        verify(mockJevClient, never()).execute(any(), any(), any(), any());
    }

    @Test
    void postFixFailedWithRetryBudgetTransitionsDeterministicallyToRootCause() throws Exception {
        Map<String, Object> data = new HashMap<>();
        data.put("runId", "run-det-4");
        data.put("threadId", "thread-det-4");
        data.put("planGenerated", true);
        data.put("lastStage", AgentStage.POST_FIX.name());
        data.put("patchApplied", true);
        data.put("compilePassed", false);
        data.put("rescanPassed", false);
        data.put("stageRetries", Map.of("ROOT_CAUSE", 1));
        data.put("hops", 3);

        Map<String, Object> updates = supervisorNode.apply(new MultiAgentState(data));

        assertEquals("ROOT_CAUSE", updates.get("nextAgent"));
        verifyNoInteractions(mockChatModel);
        verify(mockJevClient, never()).execute(any(), any(), any(), any());
    }

    @Test
    void postFixFailedWithExhaustedRetryBudgetRoutesToFail() throws Exception {
        Map<String, Object> data = new HashMap<>();
        data.put("runId", "run-det-5");
        data.put("threadId", "thread-det-5");
        data.put("planGenerated", true);
        data.put("lastStage", AgentStage.POST_FIX.name());
        data.put("patchApplied", true);
        data.put("compilePassed", false);
        data.put("rescanPassed", false);
        data.put("stageRetries", Map.of("ROOT_CAUSE", 3));
        data.put("hops", 5);

        Map<String, Object> updates = supervisorNode.apply(new MultiAgentState(data));

        assertEquals("FAIL", updates.get("nextAgent"));
        verifyNoInteractions(mockChatModel);
        verify(mockJevClient, never()).execute(any(), any(), any(), any());
    }

    @Test
    void disablingDeterministicTransitionsFallsBackToModelRouting() throws Exception {
        agentConfig.setDeterministicTransitions(false);
        when(mockJevClient.execute(any(), any(), any(), any())).thenReturn(null);
        when(mockChatModel.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder()
                .aiMessage(AiMessage.from("{\"nextAgent\": \"POST_FIX\", \"reasoning\": \"Model selected\"}"))
                .build());

        Map<String, Object> data = new HashMap<>();
        data.put("runId", "run-det-6");
        data.put("threadId", "thread-det-6");
        data.put("planGenerated", true);
        data.put("lastStage", AgentStage.ROOT_CAUSE.name());
        data.put("patchApplied", true);
        data.put("hops", 2);

        Map<String, Object> updates = supervisorNode.apply(new MultiAgentState(data));

        assertEquals("POST_FIX", updates.get("nextAgent"));
        verify(mockChatModel, times(1)).chat(any(ChatRequest.class));
    }
}
