package com.cb.auditagent.graph.node;

import com.cb.auditagent.config.AgentConfig;
import com.cb.auditagent.domain.Vulnerability;
import com.cb.auditagent.graph.RemediationState;
import com.cb.auditagent.service.ConversationMemoryService;
import com.cb.auditagent.service.LlmService;
import com.cb.auditagent.service.RepositoryMemoryService;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ToolExecutionCacheTest {

    private AgentConfig config;
    private ConversationMemoryService mockMemoryService;
    private LlmService mockLlmService;
    private ToolExecutionNode toolExecutionNode;
    private Vulnerability vuln;

    @BeforeEach
    void setUp() {
        config = new AgentConfig();
        config.setToolCacheEnabled(true);
        config.setMaxToolResultChars(4000);

        mockMemoryService = Mockito.mock(ConversationMemoryService.class);
        mockLlmService = Mockito.mock(LlmService.class);
        RepositoryMemoryService mockRepoMemoryService = Mockito.mock(RepositoryMemoryService.class);

        when(mockLlmService.sha256(anyString())).thenReturn("hash-1");
        when(mockLlmService.isSuccessfulToolResult(anyString(), anyString())).thenReturn(true);

        toolExecutionNode = new ToolExecutionNode(config, mockMemoryService, mockLlmService, mockRepoMemoryService);
        vuln = new Vulnerability();
        vuln.setId("VULN-101");
        vuln.setFilePath("src/App.java");
    }

    private RemediationState buildToolCallState(String toolName, String argsJson, String repoPath, boolean patchApplied) {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("call-" + toolName)
                .name(toolName)
                .arguments(argsJson)
                .build();
        List<ChatMessage> history = List.of(AiMessage.from(List.of(request)));
        when(mockMemoryService.getHistory("thread-1", "run-1")).thenReturn(history);

        Map<String, Object> data = new HashMap<>();
        data.put("threadId", "thread-1");
        data.put("runId", "run-1");
        data.put("iteration", 1);
        data.put("repoPath", repoPath);
        data.put("patchApplied", patchApplied);
        data.put("vulnerability", vuln);
        return new RemediationState(data);
    }

    @Test
    void consecutiveCompileProjectCallsBeforePatchExecuteShellRunnerOnlyOnce() throws Exception {
        when(mockLlmService.executeToolCall(eq("compile_project"), anyString(), eq("/workspace/repo-1"), any()))
                .thenReturn("BUILD SUCCESS in 3s");

        Map<String, Object> first = toolExecutionNode.apply(
                buildToolCallState("compile_project", "{}", "/workspace/repo-1", false));
        Map<String, Object> second = toolExecutionNode.apply(
                buildToolCallState("compile_project", "{}", "/workspace/repo-1", false));

        assertTrue((Boolean) first.get("compilePassed"));
        assertTrue((Boolean) second.get("compilePassed"));
        verify(mockLlmService, times(1)).executeToolCall(eq("compile_project"), anyString(), eq("/workspace/repo-1"), any());
    }

    @Test
    void applyPatchInvalidatesCacheAndReexecutesCompileProject() throws Exception {
        when(mockLlmService.executeToolCall(eq("compile_project"), anyString(), eq("/workspace/repo-2"), any()))
                .thenReturn("BUILD SUCCESS (baseline)")
                .thenReturn("BUILD SUCCESS (post-fix)");
        when(mockLlmService.executeToolCall(eq("apply_patch"), anyString(), eq("/workspace/repo-2"), any()))
                .thenReturn("SUCCESS: Patch applied to src/App.java");

        toolExecutionNode.apply(buildToolCallState("compile_project", "{}", "/workspace/repo-2", false));
        toolExecutionNode.apply(buildToolCallState("compile_project", "{}", "/workspace/repo-2", false));

        Map<String, Object> patchUpdates = toolExecutionNode.apply(
                buildToolCallState("apply_patch", "{\"filePath\":\"src/App.java\"}", "/workspace/repo-2", false));
        assertTrue((Boolean) patchUpdates.get("patchApplied"));
        assertEquals("1", patchUpdates.get("workspaceRevision"));

        Map<String, Object> postPatchCompile = toolExecutionNode.apply(
                buildToolCallState("compile_project", "{}", "/workspace/repo-2", true));
        assertTrue((Boolean) postPatchCompile.get("compilePassed"));

        verify(mockLlmService, times(2)).executeToolCall(eq("compile_project"), anyString(), eq("/workspace/repo-2"), any());
    }

    @Test
    void rollbackFileInvalidatesCache() throws Exception {
        when(mockLlmService.executeToolCall(eq("run_linter"), anyString(), eq("/workspace/repo-3"), any()))
                .thenReturn("LINT SUCCESS");
        when(mockLlmService.executeToolCall(eq("rollback_file"), anyString(), eq("/workspace/repo-3"), any()))
                .thenReturn("SUCCESS: Rolled back src/App.java");

        toolExecutionNode.apply(buildToolCallState("run_linter", "{}", "/workspace/repo-3", false));
        toolExecutionNode.apply(buildToolCallState("rollback_file", "{\"filePath\":\"src/App.java\"}", "/workspace/repo-3", true));
        toolExecutionNode.apply(buildToolCallState("run_linter", "{}", "/workspace/repo-3", false));

        verify(mockLlmService, times(2)).executeToolCall(eq("run_linter"), anyString(), eq("/workspace/repo-3"), any());
    }

    @Test
    void disablingToolCacheExecutesEveryTime() throws Exception {
        config.setToolCacheEnabled(false);
        when(mockLlmService.executeToolCall(eq("run_static_analysis"), anyString(), eq("/workspace/repo-4"), any()))
                .thenReturn("ANALYSIS SUCCESS");

        toolExecutionNode.apply(buildToolCallState("run_static_analysis", "{}", "/workspace/repo-4", false));
        toolExecutionNode.apply(buildToolCallState("run_static_analysis", "{}", "/workspace/repo-4", false));

        verify(mockLlmService, times(2)).executeToolCall(eq("run_static_analysis"), anyString(), eq("/workspace/repo-4"), any());
    }
}
