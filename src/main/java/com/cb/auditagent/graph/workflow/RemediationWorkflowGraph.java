package com.cb.auditagent.graph.workflow;

import org.bsc.langgraph4j.StateGraph;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.CompileConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.cb.auditagent.config.AgentConfig;
import com.cb.auditagent.graph.DatabaseCheckpointSaver;
import com.cb.auditagent.graph.MultiAgentRemediationGraph;
import com.cb.auditagent.graph.RemediationGraph;
import com.cb.auditagent.service.ConversationMemoryService;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.bsc.langgraph4j.StateGraph.END;
import static org.bsc.langgraph4j.StateGraph.START;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

@Component
public class RemediationWorkflowGraph {
    private static final Logger logger = LoggerFactory.getLogger(RemediationWorkflowGraph.class);

    private final ValidateAccessNode validateAccessNode;
    private final CloneWorkspaceNode cloneWorkspaceNode;
    private final VerifierNode verifierNode;
    private final ApprovalReadyNode approvalReadyNode;
    private final RejectNode rejectNode;
    private final PublicationNode publicationNode;
    private final RemediationGraph remediationGraph;
    private final MultiAgentRemediationGraph multiAgentRemediationGraph;
    private final DatabaseCheckpointSaver checkpointSaver;
    private final AgentConfig agentConfig;
    private final ConversationMemoryService memoryService;

    private final CompiledGraph<WorkflowState> graph;

    public RemediationWorkflowGraph(
            ValidateAccessNode validateAccessNode,
            CloneWorkspaceNode cloneWorkspaceNode,
            ApprovalReadyNode approvalReadyNode,
            RejectNode rejectNode,
            PublicationNode publicationNode,
            RemediationGraph remediationGraph,
            MultiAgentRemediationGraph multiAgentRemediationGraph,
            DatabaseCheckpointSaver checkpointSaver,
            AgentConfig agentConfig) throws Exception {
        this(validateAccessNode, cloneWorkspaceNode, null, approvalReadyNode, rejectNode, publicationNode,
                remediationGraph, multiAgentRemediationGraph, checkpointSaver, agentConfig, null);
    }

    @Autowired
    public RemediationWorkflowGraph(
            ValidateAccessNode validateAccessNode,
            CloneWorkspaceNode cloneWorkspaceNode,
            VerifierNode verifierNode,
            ApprovalReadyNode approvalReadyNode,
            RejectNode rejectNode,
            PublicationNode publicationNode,
            RemediationGraph remediationGraph,
            MultiAgentRemediationGraph multiAgentRemediationGraph,
            DatabaseCheckpointSaver checkpointSaver,
            AgentConfig agentConfig,
            @Autowired(required = false) ConversationMemoryService memoryService) throws Exception {

        this.validateAccessNode = validateAccessNode;
        this.cloneWorkspaceNode = cloneWorkspaceNode;
        this.verifierNode = verifierNode;
        this.approvalReadyNode = approvalReadyNode;
        this.rejectNode = rejectNode;
        this.publicationNode = publicationNode;
        this.remediationGraph = remediationGraph;
        this.multiAgentRemediationGraph = multiAgentRemediationGraph;
        this.checkpointSaver = checkpointSaver;
        this.agentConfig = agentConfig;
        this.memoryService = memoryService;

        StateGraph<WorkflowState> workflow = new StateGraph<>(WorkflowState::new);

        workflow.addNode("validate_access", node_async(validateAccessNode));
        workflow.addNode("clone_workspace", node_async(cloneWorkspaceNode));

        workflow.addNode("agent_loop", node_async(state -> {
            String originalThreadId = state.getThreadId() != null && !state.getThreadId().isBlank()
                    ? state.getThreadId()
                    : "default";
            String runId = state.getRunId();
            int retryAttempt = state.getVerifierRetryCount();
            String baseScopedThreadId = (runId != null && !runId.isBlank())
                    ? originalThreadId + ":" + runId
                    : originalThreadId + ":" + Optional.ofNullable(state.getVulnerabilityId()).orElse("run");
            // Scope inner checkpoints and retry memory per attempt so re-entry after
            // a verifier FAIL never collides with releaseThread(false) checkpoints
            // or duplicates attempt-0 messages.
            String scopedCheckpointThreadId = retryAttempt > 0
                    ? baseScopedThreadId + ":attempt-" + retryAttempt
                    : baseScopedThreadId;
            String innerMemoryThreadId = retryAttempt > 0
                    ? baseScopedThreadId + ":attempt-" + retryAttempt
                    : originalThreadId;

            Map<String, Object> innerInput = new HashMap<>(state.data());
            innerInput.put("threadId", innerMemoryThreadId);

            var config = org.bsc.langgraph4j.RunnableConfig.builder()
                    .threadId(scopedCheckpointThreadId)
                    .build();
            try {
                Map<String, Object> resultData;
                if (agentConfig.isUseMultiAgent()) {
                    com.cb.auditagent.graph.state.MultiAgentState result = multiAgentRemediationGraph.getGraph()
                            .invoke(org.bsc.langgraph4j.GraphInput.args(innerInput), config)
                            .orElse(new com.cb.auditagent.graph.state.MultiAgentState(innerInput));
                    resultData = result.data();
                } else {
                    com.cb.auditagent.graph.RemediationState result = remediationGraph.getGraph()
                            .invoke(org.bsc.langgraph4j.GraphInput.args(innerInput), config)
                            .orElse(new com.cb.auditagent.graph.RemediationState(innerInput));
                    resultData = result.data();
                }
                Map<String, Object> output = new HashMap<>(resultData);
                // Always preserve outer conversation threadId and retry counter.
                output.put("threadId", originalThreadId);
                output.put("verifierRetryCount", retryAttempt);
                return output;
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                if (retryAttempt > 0 && memoryService != null) {
                    try {
                        memoryService.forgetHistory(innerMemoryThreadId);
                    } catch (Exception cleanupEx) {
                        logger.debug("Could not clean up retry memory thread {}: {}",
                                innerMemoryThreadId, cleanupEx.getMessage());
                    }
                }
            }
        }));

        if (verifierNode != null) {
            workflow.addNode("verify_patch", node_async(verifierNode));
        }
        workflow.addNode("approval_ready", node_async(approvalReadyNode));
        workflow.addNode("process_decision", node_async(state -> state.data()));
        workflow.addNode("reject", node_async(rejectNode));
        workflow.addNode("publish", node_async(publicationNode));

        workflow.addEdge(START, "validate_access");
        workflow.addEdge("validate_access", "clone_workspace");
        workflow.addEdge("clone_workspace", "agent_loop");

        if (verifierNode != null) {
            workflow.addEdge("agent_loop", "verify_patch");
            workflow.addConditionalEdges("verify_patch",
                    org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async(state -> {
                        boolean shouldRetry = state.<Boolean>value("verifierShouldRetry").orElse(false);
                        return shouldRetry ? "retry" : "approval_ready";
                    }),
                    Map.of("retry", "agent_loop", "approval_ready", "approval_ready"));
        } else {
            workflow.addEdge("agent_loop", "approval_ready");
        }

        workflow.addEdge("approval_ready", "process_decision");

        workflow.addConditionalEdges("process_decision",
                org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async(state -> {
                    String decision = ((WorkflowState) state).getDecision();
                    if ("REJECT".equals(decision))
                        return "reject";
                    if ("APPROVE_AND_CREATE_PR".equals(decision))
                        return "publish";
                    return "end";
                }),
                Map.of("reject", "reject", "publish", "publish", "end", END));

        workflow.addEdge("reject", END);
        workflow.addEdge("publish", END);

        // Pause before process_decision so the graph waits for human input
        // before evaluating the conditional edge.
        this.graph = workflow.compile(CompileConfig.builder()
                .checkpointSaver(checkpointSaver)
                .releaseThread(false)
                .interruptBefore("process_decision")
                .build());
    }

    public CompiledGraph<WorkflowState> getGraph() {
        return graph;
    }
}
