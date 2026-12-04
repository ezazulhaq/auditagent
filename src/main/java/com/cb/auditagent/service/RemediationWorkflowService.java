package com.cb.auditagent.service;

import com.cb.auditagent.domain.*;
import com.cb.auditagent.dto.queue.RemediationTaskPayload;
import com.cb.auditagent.graph.workflow.RemediationWorkflowGraph;
import com.cb.auditagent.service.queue.TaskProducerService;
import com.cb.auditagent.service.realtime.EventBroadcastService;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@Service
public class RemediationWorkflowService {
    private static final Logger logger = LoggerFactory.getLogger(RemediationWorkflowService.class);
    private static final int MAX_DIFF_CHARS = 200_000;

    private final DatabaseService database;
    private final SourceControlProvider sourceControl;
    private final PullRequestProvider pullRequests;
    private final GitHubApiClient github;
    private final GitHubAuthService auth;
    private final LlmService llm;
    private final ObjectMapper objectMapper;
    private final MemoryRedactor redactor;
    private final RemediationWorkflowGraph workflowGraph;
    private final RepositoryAccessService repositoryAccess;
    private final ReporterService reporter;
    private final com.cb.auditagent.config.AgentConfig agentConfig;
    private final TaskProducerService taskProducerService;
    private final EventBroadcastService eventBroadcastService;
    private final PatchBundleService patchBundleService;

    public RemediationWorkflowService(
            DatabaseService database,
            SourceControlProvider sourceControl,
            PullRequestProvider pullRequests,
            GitHubApiClient github,
            GitHubAuthService auth,
            LlmService llm,
            ObjectMapper objectMapper,
            MemoryRedactor redactor,
            RemediationWorkflowGraph workflowGraph,
            RepositoryAccessService repositoryAccess,
            ReporterService reporter) {
        this(database, sourceControl, pullRequests, github, auth, llm, objectMapper, redactor,
                workflowGraph, repositoryAccess, reporter, new com.cb.auditagent.config.AgentConfig(), null, null, null);
    }

    public RemediationWorkflowService(
            DatabaseService database,
            SourceControlProvider sourceControl,
            PullRequestProvider pullRequests,
            GitHubApiClient github,
            GitHubAuthService auth,
            LlmService llm,
            ObjectMapper objectMapper,
            MemoryRedactor redactor,
            RemediationWorkflowGraph workflowGraph,
            RepositoryAccessService repositoryAccess,
            ReporterService reporter,
            com.cb.auditagent.config.AgentConfig agentConfig) {
        this(database, sourceControl, pullRequests, github, auth, llm, objectMapper, redactor,
                workflowGraph, repositoryAccess, reporter, agentConfig, null, null, null);
    }

    public RemediationWorkflowService(
            DatabaseService database,
            SourceControlProvider sourceControl,
            PullRequestProvider pullRequests,
            GitHubApiClient github,
            GitHubAuthService auth,
            LlmService llm,
            ObjectMapper objectMapper,
            MemoryRedactor redactor,
            RemediationWorkflowGraph workflowGraph,
            RepositoryAccessService repositoryAccess,
            ReporterService reporter,
            com.cb.auditagent.config.AgentConfig agentConfig,
            TaskProducerService taskProducerService,
            EventBroadcastService eventBroadcastService) {
        this(database, sourceControl, pullRequests, github, auth, llm, objectMapper, redactor,
                workflowGraph, repositoryAccess, reporter, agentConfig, taskProducerService, eventBroadcastService, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RemediationWorkflowService(
            DatabaseService database,
            SourceControlProvider sourceControl,
            PullRequestProvider pullRequests,
            GitHubApiClient github,
            GitHubAuthService auth,
            LlmService llm,
            ObjectMapper objectMapper,
            MemoryRedactor redactor,
            RemediationWorkflowGraph workflowGraph,
            RepositoryAccessService repositoryAccess,
            ReporterService reporter,
            com.cb.auditagent.config.AgentConfig agentConfig,
            @org.springframework.beans.factory.annotation.Autowired(required = false) TaskProducerService taskProducerService,
            @org.springframework.beans.factory.annotation.Autowired(required = false) EventBroadcastService eventBroadcastService,
            @org.springframework.beans.factory.annotation.Autowired(required = false) PatchBundleService patchBundleService) {
        this.database = database;
        this.sourceControl = sourceControl;
        this.pullRequests = pullRequests;
        this.github = github;
        this.auth = auth;
        this.llm = llm;
        this.objectMapper = objectMapper;
        this.redactor = redactor;
        this.workflowGraph = workflowGraph;
        this.repositoryAccess = repositoryAccess;
        this.reporter = reporter;
        this.agentConfig = agentConfig;
        this.taskProducerService = taskProducerService;
        this.eventBroadcastService = eventBroadcastService;
        this.patchBundleService = patchBundleService;
    }

    public Flux<String> analyze(AuthenticatedUser user, String threadId, long repositoryId,
            String branch, String vulnerabilityId) {
        return analyze(user, threadId, repositoryId, branch, vulnerabilityId, null);
    }

    public Flux<String> analyze(AuthenticatedUser user, String threadId, long repositoryId,
            String branch, String vulnerabilityId, Integer issueNumber) {
        if (taskProducerService != null && eventBroadcastService != null) {
            return enqueueAndStreamAnalysis(user, threadId, repositoryId, branch, vulnerabilityId, issueNumber);
        }
        return analyzeDirect(user, threadId, repositoryId, branch, vulnerabilityId, issueNumber);
    }

    public Flux<String> enqueueAndStreamAnalysis(AuthenticatedUser user, String threadId, long repositoryId,
            String branch, String vulnerabilityId, Integer issueNumber) {
        requireThreadOwner(threadId, user);
        ManagedRepository repository = repositoryAccess.requireRepositoryAccess(user, repositoryId);
        database.findLatestScanSnapshot(repositoryId, branch)
                .orElseThrow(() -> new IllegalStateException("Run a scan for this repository branch first"));

        String jobId = "remed-" + UUID.randomUUID();
        Flux<String> stream = eventBroadcastService.listenEvents(jobId);

        RemediationTaskPayload payload = new RemediationTaskPayload(
                jobId, user.userId(), threadId, repositoryId, branch, vulnerabilityId, issueNumber,
                java.time.Instant.now()
        );

        eventBroadcastService.broadcastEvent(jobId, null, "queued", Map.of(
                "type", "queued",
                "jobId", jobId,
                "vulnId", vulnerabilityId,
                "vulnerabilityId", vulnerabilityId,
                "repository", repository.fullName(),
                "branch", branch,
                "message", "Remediation task queued."
        ));

        if (taskProducerService != null) {
            try {
                taskProducerService.enqueueRemediation(payload, 10);
            } catch (Exception e) {
                logger.warn("Failed to enqueue remediation to RabbitMQ for job [{}], falling back to local virtual thread: {}",
                        jobId, e.getMessage());
                Thread.startVirtualThread(() -> executeRemediationTask(payload));
            }
        } else {
            logger.warn("TaskProducerService not available; executing remediation task [{}] locally", jobId);
            Thread.startVirtualThread(() -> executeRemediationTask(payload));
        }

        return stream;
    }

    public Flux<String> analyzeDirect(AuthenticatedUser user, String threadId, long repositoryId,
            String branch, String vulnerabilityId, Integer issueNumber) {
        requireThreadOwner(threadId, user);
        Sinks.Many<String> sink = Sinks.many().unicast().onBackpressureBuffer();
        Thread.startVirtualThread(() -> {
            java.util.Timer keepAliveTimer = new java.util.Timer(true);
            keepAliveTimer.scheduleAtFixedRate(new java.util.TimerTask() {
                @Override
                public void run() {
                    try {
                        emit(sink, Map.of("type", "keepalive"));
                    } catch (Exception ignore) {
                    }
                }
            }, 15000, 15000);
            try {
                ManagedRepository repository = repositoryAccess.requireRepositoryAccess(user, repositoryId);
                ScanSnapshot snapshot = database.findLatestScanSnapshot(repositoryId, branch)
                        .orElseThrow(() -> new IllegalStateException("Run a scan for this repository branch first"));

                String workflowId = threadId + "-" + vulnerabilityId;
                database.deleteGraphCheckpoints(workflowId);
                java.util.Map<String, Object> state = new java.util.HashMap<>();
                state.put("authenticatedUser", user);
                state.put("threadId", threadId);
                state.put("repositoryId", repositoryId);
                state.put("branch", branch);
                state.put("vulnerabilityId", vulnerabilityId);
                if (issueNumber != null && issueNumber > 0) {
                    state.put("issueNumber", issueNumber);
                }

                var config = org.bsc.langgraph4j.RunnableConfig.builder().threadId(workflowId).build();
                var stream = workflowGraph.getGraph().stream(org.bsc.langgraph4j.GraphInput.args(state), config);

                for (var node : stream) {
                    String nodeName = node.node();
                    com.cb.auditagent.graph.workflow.WorkflowState s = node.state();

                    emit(sink, Map.of("type", "graph_step", "node", nodeName,
                            "status", "completed"));

                    if ("clone_workspace".equals(nodeName)) {
                        emit(sink, Map.of("type", "workspace_prepared", "runId", s.getRunId(),
                                "repository", repository.fullName(), "branch", branch, "baseSha", snapshot.baseSha()));
                    } else if ("approval_ready".equals(nodeName)) {
                        emit(sink, Map.of("type", "approval_ready", "runId", s.getRunId(), "preview",
                                s.getApprovalPreview()));
                        emit(sink, Map.of("type", "analysis_complete", "runId", s.getRunId(),
                                "requires_approval", true, "preview", s.getApprovalPreview(),
                                "message", s.getWorkflowMessage() != null ? s.getWorkflowMessage()
                                        : "Remediation verified. Awaiting human approval."));
                    } else if ("publish".equals(nodeName)) {
                        emit(sink, Map.of("type", "publish_progress", "runId", s.getRunId(), "phase",
                                "TRACKING_PR",
                                "message",
                                s.getWorkflowMessage() != null ? s.getWorkflowMessage() : "Pull request created."));
                        if (s.getPullRequestNumber() != null && s.getPullRequestUrl() != null) {
                            emit(sink, Map.of("type", "pr_created", "runId", s.getRunId(),
                                    "pullRequestNumber", s.getPullRequestNumber(), "pullRequestUrl",
                                    s.getPullRequestUrl()));
                            recordNotification(user.userId(), "success",
                                    "Pull request #" + s.getPullRequestNumber() + " created for " + vulnerabilityId + ".");
                        }
                        emit(sink, Map.of("type", "complete", "runId", s.getRunId(),
                                "runStatus", "PUBLISHED", "message",
                                s.getWorkflowMessage() != null ? s.getWorkflowMessage() : "Pull request created."));
                    }
                }
                sink.tryEmitComplete();
            } catch (Exception e) {
                LlmErrorClassifier.ClassifiedError classified = LlmErrorClassifier.classify(e);
                logger.error("Managed remediation failed [{}]: {}", classified.errorCode(), classified.userMessage());
                recordNotification(user.userId(), "error",
                        "Remediation failed for " + vulnerabilityId + ": " + classified.userMessage());
                emit(sink, Map.of(
                        "type", "error",
                        "errorCode", classified.errorCode(),
                        "requiresLlmConfig", classified.requiresLlmConfig(),
                        "message", classified.userMessage()));
                sink.tryEmitComplete();
            } finally {
                keepAliveTimer.cancel();
            }
        });
        return sink.asFlux();
    }

    public String enqueueRemediationJob(AuthenticatedUser user, String threadId, long repositoryId,
            String branch, String vulnerabilityId, Integer issueNumber, int priority) {
        requireThreadOwner(threadId, user);
        ManagedRepository repository = repositoryAccess.requireRepositoryAccess(user, repositoryId);
        database.findLatestScanSnapshot(repositoryId, branch)
                .orElseThrow(() -> new IllegalStateException("Run a scan for this repository branch first"));

        String jobId = "remed-" + UUID.randomUUID();
        RemediationTaskPayload payload = new RemediationTaskPayload(
                jobId, user.userId(), threadId, repositoryId, branch, vulnerabilityId, issueNumber,
                java.time.Instant.now()
        );

        if (eventBroadcastService != null) {
            eventBroadcastService.broadcastEvent(jobId, null, "queued", Map.of(
                    "type", "queued",
                    "jobId", jobId,
                    "repository", repository.fullName(),
                    "branch", branch,
                    "vulnerabilityId", vulnerabilityId,
                    "message", "Remediation task queued."
            ));
        }

        if (taskProducerService != null) {
            try {
                taskProducerService.enqueueRemediation(payload, priority);
            } catch (Exception e) {
                logger.warn("Failed to enqueue remediation to RabbitMQ for job [{}], falling back to local virtual thread: {}",
                        jobId, e.getMessage());
                Thread.startVirtualThread(() -> executeRemediationTask(payload));
            }
        } else {
            logger.warn("TaskProducerService not available; executing remediation task [{}] locally", jobId);
            Thread.startVirtualThread(() -> executeRemediationTask(payload));
        }
        return jobId;
    }

    public void executeRemediationTask(RemediationTaskPayload task) {
        String activeRunId = null;
        try {
            Optional<ManagedRepository> repoOpt = database.getManagedRepository(task.repositoryId());
            if (repoOpt.isEmpty()) {
                throw new IllegalStateException("Repository not found: " + task.repositoryId());
            }
            ManagedRepository repository = repoOpt.get();
            ScanSnapshot snapshot = database.findLatestScanSnapshot(task.repositoryId(), task.branch())
                    .orElseThrow(() -> new IllegalStateException("Run a scan for this repository branch first"));

            String workflowId = task.threadId() + "-" + task.vulnerabilityId();
            database.deleteGraphCheckpoints(workflowId);

            java.util.Map<String, Object> state = new java.util.HashMap<>();
            AuthenticatedUser user = database.findUserById(task.userId())
                    .orElseGet(() -> new AuthenticatedUser(task.userId(), 0L, task.userId(), task.userId(), null, null));
            state.put("authenticatedUser", user);
            state.put("threadId", task.threadId());
            state.put("repositoryId", task.repositoryId());
            state.put("branch", task.branch());
            state.put("vulnerabilityId", task.vulnerabilityId());
            if (task.issueNumber() != null && task.issueNumber() > 0) {
                state.put("issueNumber", task.issueNumber());
            }

            var config = org.bsc.langgraph4j.RunnableConfig.builder().threadId(workflowId).build();
            var stream = workflowGraph.getGraph().stream(org.bsc.langgraph4j.GraphInput.args(state), config);

            for (var node : stream) {
                String nodeName = node.node();
                com.cb.auditagent.graph.workflow.WorkflowState s = node.state();
                if (s.getRunId() != null && !s.getRunId().isBlank()) {
                    activeRunId = s.getRunId();
                }

                if (eventBroadcastService != null) {
                    eventBroadcastService.broadcastEvent(task.jobId(), s.getRunId(), "graph_step", Map.of(
                            "type", "graph_step",
                            "vulnId", task.vulnerabilityId(),
                            "node", nodeName,
                            "status", "completed"
                    ));

                    if ("clone_workspace".equals(nodeName)) {
                        eventBroadcastService.broadcastEvent(task.jobId(), s.getRunId(), "workspace_prepared", Map.of(
                                "type", "workspace_prepared",
                                "vulnId", task.vulnerabilityId(),
                                "runId", s.getRunId() != null ? s.getRunId() : "",
                                "repository", repository.fullName(),
                                "branch", task.branch(),
                                "baseSha", snapshot.baseSha() != null ? snapshot.baseSha() : ""
                        ));
                    } else if ("approval_ready".equals(nodeName)) {
                        Object preview = s.getApprovalPreview() != null ? s.getApprovalPreview() : Map.of();
                        eventBroadcastService.broadcastEvent(task.jobId(), s.getRunId(), "approval_ready", Map.of(
                                "type", "approval_ready",
                                "vulnId", task.vulnerabilityId(),
                                "runId", s.getRunId() != null ? s.getRunId() : "",
                                "preview", preview
                        ));
                        eventBroadcastService.broadcastEvent(task.jobId(), s.getRunId(), "analysis_complete", Map.of(
                                "type", "analysis_complete",
                                "vulnId", task.vulnerabilityId(),
                                "runId", s.getRunId() != null ? s.getRunId() : "",
                                "requires_approval", true,
                                "preview", preview,
                                "message", s.getWorkflowMessage() != null ? s.getWorkflowMessage()
                                        : "Remediation verified. Awaiting human approval."
                        ));
                    } else if ("publish".equals(nodeName)) {
                        eventBroadcastService.broadcastEvent(task.jobId(), s.getRunId(), "publish_progress", Map.of(
                                "type", "publish_progress",
                                "vulnId", task.vulnerabilityId(),
                                "runId", s.getRunId() != null ? s.getRunId() : "",
                                "phase", "TRACKING_PR",
                                "message", s.getWorkflowMessage() != null ? s.getWorkflowMessage() : "Pull request created."
                        ));
                        if (s.getPullRequestNumber() != null && s.getPullRequestUrl() != null) {
                            recordNotification(task.userId(), "success",
                                    "Pull request #" + s.getPullRequestNumber() + " created for " + task.vulnerabilityId() + ".");
                            eventBroadcastService.broadcastEvent(task.jobId(), s.getRunId(), "pr_created", Map.of(
                                    "type", "pr_created",
                                    "vulnId", task.vulnerabilityId(),
                                    "runId", s.getRunId() != null ? s.getRunId() : "",
                                    "pullRequestNumber", s.getPullRequestNumber(),
                                    "pullRequestUrl", s.getPullRequestUrl()
                            ));
                        }
                        eventBroadcastService.broadcastEvent(task.jobId(), s.getRunId(), "complete", Map.of(
                                "type", "complete",
                                "vulnId", task.vulnerabilityId(),
                                "runId", s.getRunId() != null ? s.getRunId() : "",
                                "runStatus", "PUBLISHED",
                                "message", s.getWorkflowMessage() != null ? s.getWorkflowMessage() : "Pull request created."
                        ));
                    }
                }
            }
        } catch (Exception e) {
            LlmErrorClassifier.ClassifiedError classified = LlmErrorClassifier.classify(e);
            logger.error("Remediation task execution failed for job {}: [{}] {}", task.jobId(),
                    classified.errorCode(), classified.userMessage());
            recordNotification(task.userId(), "error",
                    "Remediation failed for " + task.vulnerabilityId() + ": " + classified.userMessage());
            if (eventBroadcastService != null) {
                eventBroadcastService.broadcastEvent(task.jobId(), activeRunId, "error", Map.of(
                        "type", "error",
                        "vulnId", task.vulnerabilityId(),
                        "errorCode", classified.errorCode(),
                        "requiresLlmConfig", classified.requiresLlmConfig(),
                        "message", classified.userMessage()
                ));
            }
            throw new RuntimeException("Remediation execution failed", e);
        } finally {
            if (eventBroadcastService != null) {
                eventBroadcastService.completeStream(task.jobId());
            }
        }
    }

    public Flux<String> analyzeBatch(AuthenticatedUser user, String threadId, long repositoryId,
            String branch, List<String> vulnerabilityIds) {
        requireThreadOwner(threadId, user);
        ManagedRepository repository = repositoryAccess.requireRepositoryAccess(user, repositoryId);
        ScanSnapshot snapshot = database.findLatestScanSnapshot(repositoryId, branch)
                .orElseThrow(() -> new IllegalStateException("Run a scan for this repository branch first"));

        List<String> distinctVulnIds = vulnerabilityIds == null ? List.of()
                : vulnerabilityIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        if (distinctVulnIds.isEmpty()) {
            throw new IllegalArgumentException("vulnIds must not be empty");
        }

        Sinks.Many<String> sink = Sinks.many().unicast().onBackpressureBuffer();
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.Set<Thread> activeWorkerThreads = java.util.concurrent.ConcurrentHashMap.newKeySet();

        Thread.startVirtualThread(() -> {
            java.util.Timer keepAliveTimer = new java.util.Timer(true);
            keepAliveTimer.scheduleAtFixedRate(new java.util.TimerTask() {
                @Override
                public void run() {
                    try {
                        emit(sink, Map.of("type", "keepalive"));
                    } catch (Exception ignore) {
                    }
                }
            }, 15000, 15000);

            try {
                int total = distinctVulnIds.size();
                int concurrency = Math.max(1, agentConfig != null ? agentConfig.getBatchConcurrency() : 2);
                java.util.concurrent.Semaphore semaphore = new java.util.concurrent.Semaphore(concurrency);
                java.util.concurrent.atomic.AtomicInteger completedCount = new java.util.concurrent.atomic.AtomicInteger(0);
                java.util.concurrent.atomic.AtomicInteger failedCount = new java.util.concurrent.atomic.AtomicInteger(0);
                java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(total);

                emit(sink, Map.of(
                        "type", "batch_start",
                        "total", total,
                        "vulnIds", distinctVulnIds));

                for (String vulnId : distinctVulnIds) {
                    if (cancelled.get()) {
                        latch.countDown();
                        continue;
                    }
                    try {
                        semaphore.acquire();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        latch.countDown();
                        break;
                    }

                    if (cancelled.get()) {
                        semaphore.release();
                        latch.countDown();
                        continue;
                    }

                    Thread.startVirtualThread(() -> {
                        Thread current = Thread.currentThread();
                        activeWorkerThreads.add(current);
                        try {
                            if (cancelled.get()) {
                                return;
                            }
                            processSingleRemediationInBatch(user, threadId, repository, snapshot, vulnId, sink, cancelled);
                            completedCount.incrementAndGet();
                        } catch (Exception e) {
                            failedCount.incrementAndGet();
                            LlmErrorClassifier.ClassifiedError classified = LlmErrorClassifier.classify(e);
                            logger.error("Remediation failed for vuln {}: {}", vulnId, classified.userMessage());
                            recordNotification(user.userId(), "error",
                                    "Remediation failed for " + vulnId + ": " + classified.userMessage());
                            try {
                                database.getVulnerabilityById(vulnId).ifPresent(v -> {
                                    if (v.getStatus() == VulnerabilityStatus.ANALYZING) {
                                        v.setStatus(VulnerabilityStatus.DETECTED);
                                        database.updateVulnerabilityStatus(v.getId(), v.getStatus(), null);
                                    }
                                });
                            } catch (Exception ignored) {
                            }
                            Map<String, Object> errEvent = new HashMap<>();
                            errEvent.put("type", "status");
                            errEvent.put("vulnId", vulnId);
                            errEvent.put("status", "FAILED");
                            errEvent.put("errorCode", classified.errorCode());
                            errEvent.put("requiresLlmConfig", classified.requiresLlmConfig());
                            errEvent.put("message", "Remediation failed for " + vulnId + ": " + classified.userMessage());
                            emit(sink, errEvent);
                        } finally {
                            activeWorkerThreads.remove(current);
                            semaphore.release();
                            Map<String, Object> progressEvent = new HashMap<>();
                            progressEvent.put("type", "batch_progress");
                            progressEvent.put("vulnId", vulnId);
                            progressEvent.put("completed", completedCount.get());
                            progressEvent.put("failed", failedCount.get());
                            progressEvent.put("total", total);
                            emit(sink, progressEvent);
                            latch.countDown();
                        }
                    });
                }

                try {
                    latch.await();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }

                Map<String, Object> completeEvent = new HashMap<>();
                completeEvent.put("type", "batch_complete");
                completeEvent.put("total", total);
                completeEvent.put("completed", completedCount.get());
                completeEvent.put("failed", failedCount.get());
                completeEvent.put("cancelled", cancelled.get());
                String batchMsg = String.format("Batch completed: %d succeeded, %d failed of %d total.",
                        completedCount.get(), failedCount.get(), total);
                completeEvent.put("message", batchMsg);
                recordNotification(user.userId(), failedCount.get() > 0 ? "warning" : "success", batchMsg);
                emit(sink, completeEvent);
                keepAliveTimer.cancel();
                synchronized (sink) {
                    sink.tryEmitComplete();
                }
            } catch (Exception e) {
                LlmErrorClassifier.ClassifiedError classified = LlmErrorClassifier.classify(e);
                logger.error("Batch remediation failed: {}", classified.userMessage());
                recordNotification(user.userId(), "error", "Batch remediation failed: " + classified.userMessage());
                emit(sink, Map.of(
                        "type", "error",
                        "errorCode", classified.errorCode(),
                        "requiresLlmConfig", classified.requiresLlmConfig(),
                        "message", "Batch remediation failed: " + classified.userMessage()));
                keepAliveTimer.cancel();
                synchronized (sink) {
                    sink.tryEmitComplete();
                }
            } finally {
                keepAliveTimer.cancel();
            }
        });

        return sink.asFlux().doOnCancel(() -> {
            cancelled.set(true);
            for (Thread t : activeWorkerThreads) {
                try {
                    t.interrupt();
                } catch (Exception ignore) {
                }
            }
        });
    }

    private void processSingleRemediationInBatch(AuthenticatedUser user, String threadId,
            ManagedRepository repository, ScanSnapshot snapshot, String vulnerabilityId,
            Sinks.Many<String> sink, java.util.concurrent.atomic.AtomicBoolean cancelled) throws Exception {
        String workflowId = threadId + "-" + vulnerabilityId;
        database.deleteGraphCheckpoints(workflowId);
        Map<String, Object> state = new HashMap<>();
        state.put("authenticatedUser", user);
        state.put("threadId", threadId);
        state.put("repositoryId", repository.repositoryId());
        state.put("branch", snapshot.branch());
        state.put("vulnerabilityId", vulnerabilityId);

        var config = org.bsc.langgraph4j.RunnableConfig.builder().threadId(workflowId).build();
        var stream = workflowGraph.getGraph().stream(org.bsc.langgraph4j.GraphInput.args(state), config);

        for (var node : stream) {
            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                logger.info("Batch cancelled, stopping processing for vuln {}", vulnerabilityId);
                break;
            }
            String nodeName = node.node();
            com.cb.auditagent.graph.workflow.WorkflowState s = node.state();

            Map<String, Object> stepEvent = new HashMap<>();
            stepEvent.put("type", "graph_step");
            stepEvent.put("vulnId", vulnerabilityId);
            stepEvent.put("runId", s.getRunId() != null ? s.getRunId() : "");
            stepEvent.put("node", nodeName);
            stepEvent.put("status", "completed");
            emit(sink, stepEvent);

            if ("clone_workspace".equals(nodeName)) {
                Map<String, Object> prepEvent = new HashMap<>();
                prepEvent.put("type", "workspace_prepared");
                prepEvent.put("vulnId", vulnerabilityId);
                prepEvent.put("runId", s.getRunId() != null ? s.getRunId() : "");
                prepEvent.put("repository", repository.fullName());
                prepEvent.put("branch", snapshot.branch());
                prepEvent.put("baseSha", snapshot.baseSha());
                emit(sink, prepEvent);
            } else if ("approval_ready".equals(nodeName)) {
                if (s.getApprovalPreview() != null) {
                    Map<String, Object> approvalEvent = new HashMap<>();
                    approvalEvent.put("type", "approval_ready");
                    approvalEvent.put("vulnId", vulnerabilityId);
                    approvalEvent.put("runId", s.getRunId() != null ? s.getRunId() : "");
                    approvalEvent.put("preview", s.getApprovalPreview());
                    emit(sink, approvalEvent);
                }
                Map<String, Object> completeEvent = new HashMap<>();
                completeEvent.put("type", "analysis_complete");
                completeEvent.put("vulnId", vulnerabilityId);
                completeEvent.put("runId", s.getRunId() != null ? s.getRunId() : "");
                completeEvent.put("requires_approval", true);
                completeEvent.put("preview", s.getApprovalPreview() != null ? s.getApprovalPreview() : Map.of());
                completeEvent.put("message", s.getWorkflowMessage() != null ? s.getWorkflowMessage()
                        : "Remediation verified. Awaiting human approval.");
                emit(sink, completeEvent);
            } else if ("publish".equals(nodeName)) {
                Map<String, Object> pubProgress = new HashMap<>();
                pubProgress.put("type", "publish_progress");
                pubProgress.put("vulnId", vulnerabilityId);
                pubProgress.put("runId", s.getRunId() != null ? s.getRunId() : "");
                pubProgress.put("phase", "TRACKING_PR");
                pubProgress.put("message", s.getWorkflowMessage() != null ? s.getWorkflowMessage() : "Pull request created.");
                emit(sink, pubProgress);

                if (s.getPullRequestNumber() != null && s.getPullRequestUrl() != null) {
                    Map<String, Object> prEvent = new HashMap<>();
                    prEvent.put("type", "pr_created");
                    prEvent.put("vulnId", vulnerabilityId);
                    prEvent.put("runId", s.getRunId());
                    prEvent.put("pullRequestNumber", s.getPullRequestNumber());
                    prEvent.put("pullRequestUrl", s.getPullRequestUrl());
                    recordNotification(user.userId(), "success",
                            "Pull request #" + s.getPullRequestNumber() + " created for " + vulnerabilityId + ".");
                    emit(sink, prEvent);
                }

                Map<String, Object> doneEvent = new HashMap<>();
                doneEvent.put("type", "complete");
                doneEvent.put("vulnId", vulnerabilityId);
                doneEvent.put("runId", s.getRunId() != null ? s.getRunId() : "");
                doneEvent.put("runStatus", "PUBLISHED");
                doneEvent.put("message", s.getWorkflowMessage() != null ? s.getWorkflowMessage() : "Pull request created.");
                emit(sink, doneEvent);
            }
        }
    }

    public ApprovalPreview approvalPreview(AuthenticatedUser user, String runId) {
        return buildApprovalPreview(user, runId, false);
    }

    public Map<String, Object> findActiveRunForVulnerability(AuthenticatedUser user, String vulnId) {
        if (vulnId == null || vulnId.isBlank()) {
            return Map.of();
        }
        Optional<AgentRunRecord> runOpt = database.findActiveRunForVulnerability(vulnId);
        if (runOpt.isEmpty()) {
            return Map.of();
        }
        AgentRunRecord run = runOpt.get();
        Optional<RunPublicationRecord> pubOpt = database.getRunPublication(run.runId());
        if (pubOpt.isPresent()) {
            RunPublicationRecord pub = pubOpt.get();
            if (user != null && !"github-bot".equals(user.userId())) {
                repositoryAccess.requireRepositoryAccess(user, pub.repositoryId());
            }
        } else if (run.repoPath() != null && run.repoPath().startsWith("github:")) {
            String[] parts = run.repoPath().split(":");
            if (parts.length >= 2 && !"general".equalsIgnoreCase(parts[1])) {
                try {
                    long repoId = Long.parseLong(parts[1]);
                    if (user != null && !"github-bot".equals(user.userId())) {
                        repositoryAccess.requireRepositoryAccess(user, repoId);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("run", run);
        result.put("publication", pubOpt.orElse(null));
        return result;
    }

    public Flux<String> decide(AuthenticatedUser user, String runId, String vulnerabilityId,
            String decision, String suppliedDigest, String reason) {
        Sinks.Many<String> sink = Sinks.many().unicast().onBackpressureBuffer();
        Thread.startVirtualThread(() -> {
            try {
                AgentRunRecord run = requireOwnedRun(user, runId);
                if (!run.vulnerabilityId().equalsIgnoreCase(vulnerabilityId))
                    throw new SecurityException("Run and vulnerability do not match");

                String workflowId = run.threadId() + "-" + run.vulnerabilityId();
                var config = org.bsc.langgraph4j.RunnableConfig.builder().threadId(workflowId).build();

                java.util.Map<String, Object> update = new java.util.HashMap<>();
                update.put("decision", decision);

                workflowGraph.getGraph().updateState(config, update);
                var stream = workflowGraph.getGraph().stream(org.bsc.langgraph4j.GraphInput.resume(), config);

                for (var node : stream) {
                    String nodeName = node.node();
                    com.cb.auditagent.graph.workflow.WorkflowState s = node.state();
                    if ("reject".equals(nodeName)) {
                        database.saveRejectedRepositoryMemory(runId, reason);
                        emit(sink, Map.of("type", "complete", "runId", runId,
                                "runStatus", "REJECTED", "message",
                                s.getWorkflowMessage() != null ? s.getWorkflowMessage()
                                        : "Fix rejected. No branch or pull request was created."));
                    } else if ("publish".equals(nodeName)) {
                        emit(sink, Map.of("type", "publish_progress", "runId", runId, "phase", "TRACKING_PR",
                                "message",
                                s.getWorkflowMessage() != null ? s.getWorkflowMessage() : "Pull request created."));
                        if (s.getPullRequestNumber() != null && s.getPullRequestUrl() != null) {
                            emit(sink, Map.of("type", "pr_created", "runId", runId,
                                    "runStatus", "PR_OPEN",
                                    "pullRequestNumber", s.getPullRequestNumber(),
                                    "pullRequestUrl", s.getPullRequestUrl(),
                                    "message",
                                    "Pull request created. The finding will be marked FIXED only after merge."));
                        }
                        emit(sink, Map.of("type", "complete", "runId", runId,
                                "runStatus", "PUBLISHED", "message",
                                s.getWorkflowMessage() != null ? s.getWorkflowMessage() : "Pull request created."));
                    }
                }
                sink.tryEmitComplete();
            } catch (Exception e) {
                database.getAgentRun(runId).ifPresent(r -> {
                    database.updateAgentRun(runId, AgentPhase.FAILED, AgentRunStatus.PUBLISH_FAILED,
                            r.iteration(), r.retryCount(), r.patchApplied(), r.compilePassed(),
                            r.rescanPassed(), r.testsPassed(), r.checkpointJson(), r.finalSummary(),
                            "PUBLISH_FAILED", safeMessage(e));
                });
                database.getRunPublication(runId).ifPresent(p -> {
                    RunPublicationRecord failedPub = new RunPublicationRecord(
                            p.runId(), p.userId(), p.repositoryId(),
                            p.installationId(), p.reportKey(), p.baseBranch(),
                            p.baseSha(), p.workspacePath(), p.branchName(),
                            p.approvalDigest(), user.login(),
                            p.approvedAt() != null ? p.approvedAt() : LocalDateTime.now(ZoneOffset.UTC),
                            p.commitSha(), "FAILED", null, null, null, safeMessage(e));
                    database.saveRunPublication(failedPub);
                });
                emit(sink, Map.of("type", "publish_failed", "runId", runId, "runStatus", "PUBLISH_FAILED",
                        "message", safeMessage(e)));
                sink.tryEmitComplete();
            }
        });
        return sink.asFlux();
    }

    public Flux<String> retryPublish(AuthenticatedUser user, String runId) {
        Sinks.Many<String> sink = Sinks.many().unicast().onBackpressureBuffer();
        Thread.startVirtualThread(() -> {
            try {
                AgentRunRecord run = requireOwnedRun(user, runId);
                if (run.status() != AgentRunStatus.PUBLISH_FAILED && run.status() != AgentRunStatus.INTERRUPTED)
                    throw new IllegalStateException("Run has no recoverable publication failure");
                RunPublicationRecord publication = requirePublication(runId);
                if (publication.approvedAt() == null)
                    throw new SecurityException("Run was never approved");
                publish(user, run, publication, sink, false);
            } catch (Exception e) {
                String status = safeRunStatus(runId);
                emit(sink, Map.of("type", "publish_failed", "runId", runId, "runStatus", status,
                        "message", safeMessage(e)));
            } finally {
                sink.tryEmitComplete();
            }
        });
        return sink.asFlux();
    }

    public Flux<String> resume(AuthenticatedUser user, String threadId, String runId) {
        requireThreadOwner(threadId, user);
        Sinks.Many<String> sink = Sinks.many().unicast().onBackpressureBuffer();
        Thread.startVirtualThread(() -> {
            try {
                AgentRunRecord run = requireOwnedRun(user, runId);
                if (!run.threadId().equals(threadId))
                    throw new SecurityException("Run belongs to another conversation");
                if (run.status() != AgentRunStatus.INTERRUPTED) {
                    throw new IllegalStateException("Only an interrupted remediation can be resumed");
                }
                RunPublicationRecord publication = requirePublication(runId);
                if (publication.approvedAt() != null) {
                    throw new IllegalStateException("This interrupted run was already approved; use Retry publishing");
                }
                Path workspace = Path.of(publication.workspacePath());
                Map<String, String> hashes = sourceControl.changedFileHashes(workspace);
                for (RunChangeRecord change : database.getRunChanges(runId)) {
                    if (!"APPLIED".equals(change.state()))
                        continue;
                    String actual = hashes.get(change.filePath().replace('\\', '/'));
                    if (actual == null || !change.afterHash().equalsIgnoreCase(actual)) {
                        conflictRun(run, "FILE_HASH_CONFLICT",
                                "Workspace changed after checkpoint: " + change.filePath());
                        throw new IllegalStateException("Resume blocked because the isolated workspace changed");
                    }
                }
                Vulnerability vulnerability = database
                        .getVulnerabilityById(run.vulnerabilityId(), publication.reportKey())
                        .orElseThrow(() -> new IllegalStateException("Run finding no longer exists"));
                LlmService.AgentResult result = llm.runAgentLoop(runId, threadId, vulnerability,
                        workspace.toString(), publication.reportKey(), true, run.iteration(), event -> {
                            event.put("runId", runId);
                            emit(sink, event);
                        });
                vulnerability.setProposedFix(result.getFinalResponse());
                vulnerability.setStatus(result.isVerified()
                        ? VulnerabilityStatus.AWAITING_APPROVAL
                        : VulnerabilityStatus.PATCH_FAILED);
                database.updateVulnerabilityStatus(vulnerability.getId(), vulnerability.getStatus(),
                        vulnerability.getProposedFix());
                refreshReport(publication.reportKey(), repositoryAccess.requireRepository(publication.repositoryId()));
                if (result.isVerified()) {
                    ApprovalPreview preview = buildApprovalPreview(user, runId, true);
                    emit(sink, Map.of("type", "approval_ready", "runId", runId, "preview", preview));
                    emit(sink, Map.of("type", "analysis_complete", "runId", runId,
                            "requires_approval", true, "preview", preview,
                            "message", "Resumed remediation is verified and ready for structured review."));
                } else {
                    safeCleanup(workspace);
                    emit(sink, Map.of("type", "analysis_complete", "runId", runId,
                            "requires_approval", false, "message", result.getFinalResponse()));
                }
            } catch (Exception e) {
                emit(sink, Map.of("type", "status", "runId", runId, "message", "Resume failed: " + safeMessage(e)));
            } finally {
                sink.tryEmitComplete();
            }
        });
        return sink.asFlux();
    }

    public Map<String, Object> discard(AuthenticatedUser user, String runId) {
        AgentRunRecord run = requireOwnedRun(user, runId);
        RunPublicationRecord publication = requirePublication(runId);
        if (publication.approvedAt() != null || publication.pullRequestNumber() != null
                || "PUSHED".equals(publication.pushStatus())) {
            throw new IllegalStateException(
                    "A remote branch or pull request already exists; use Retry publishing or manage it on GitHub");
        }
        safeCleanup(Path.of(publication.workspacePath()));
        database.updateAgentRun(runId, AgentPhase.DISCARDED, AgentRunStatus.DISCARDED,
                run.iteration(), run.retryCount(), run.patchApplied(), run.compilePassed(), run.rescanPassed(),
                run.testsPassed(), run.checkpointJson(), run.finalSummary(), null, null);
        database.getVulnerabilityById(run.vulnerabilityId()).ifPresent(vulnerability -> {
            vulnerability.setStatus(VulnerabilityStatus.DETECTED);
            database.updateVulnerabilityStatus(vulnerability.getId(), vulnerability.getStatus(),
                    vulnerability.getProposedFix());
        });
        database.saveRunPublication(copyPublication(publication, publication.approvalDigest(), publication.approvedBy(),
                publication.approvedAt(), publication.commitSha(), "DISCARDED", null, null, "DISCARDED", null));
        refreshReport(publication.reportKey(), repositoryAccess.requireRepository(publication.repositoryId()));
        return Map.of("runId", runId, "status", "DISCARDED", "rolledBack", true);
    }

    private void publish(AuthenticatedUser user, AgentRunRecord run, RunPublicationRecord publication,
            Sinks.Many<String> sink, boolean firstAttempt) {
        ManagedRepository repository = repositoryAccess.requireRepository(publication.repositoryId());
        if (user == null || !"github-bot".equals(user.userId())) {
            String userToken = auth.accessToken(user.userId());
            if (!sourceControl.userCanPush(userToken, repository))
                throw new SecurityException("GitHub write permission is required at approval time");
        }
        String installationToken = github.installationToken(publication.installationId());
        if (!github.installationCanPublish(publication.installationId())) {
            throw new SecurityException("GitHub App requires Contents and Pull requests write permissions");
        }
        if (firstAttempt || !"PUSHED".equals(publication.pushStatus())) {
            String currentBase = sourceControl.branchHead(repository, publication.baseBranch(), installationToken);
            if (!publication.baseSha().equalsIgnoreCase(currentBase)) {
                conflictRun(run, "STALE_BASE", "Base branch advanced from the scanned commit");
                throw new IllegalStateException("Base branch changed after scanning; run a fresh scan");
            }
            if (firstAttempt) {
                publication = copyPublication(publication, publication.approvalDigest(), user.login(),
                        LocalDateTime.now(ZoneOffset.UTC), publication.commitSha(), "APPROVED", null, null, null, null);
                database.saveRunPublication(publication);
            }
        }
        Path workspace = Path.of(publication.workspacePath());
        Path ephemeralWorkspace = null;
        boolean reconstructedFromBundle = false;
        try {
            if (!Files.isDirectory(workspace.resolve(".git"))) {
                if (patchBundleService != null) {
                    Optional<PatchBundle> bundleOpt = patchBundleService.getPatchBundle(run.runId());
                    if (bundleOpt.isPresent()) {
                        String ephemeralKey = "pub-" + run.runId() + "-" + UUID.randomUUID().toString().substring(0, 8);
                        logger.info("Stateless retry reconstruction: cloning workspace at baseSha [{}] with key [{}]",
                                publication.baseSha(), ephemeralKey);
                        ephemeralWorkspace = sourceControl.cloneAtCommit(
                                repository,
                                publication.baseBranch(),
                                publication.baseSha(),
                                installationToken,
                                ephemeralKey);
                        patchBundleService.applyBundleToWorkspace(ephemeralWorkspace, bundleOpt.get());
                        workspace = ephemeralWorkspace;
                        reconstructedFromBundle = true;
                    } else if (!Files.isDirectory(workspace)) {
                        throw new IllegalStateException("Workspace directory does not exist (" + workspace
                                + ") and no remote patch bundle found for run " + run.runId());
                    }
                } else if (!Files.isDirectory(workspace)) {
                    throw new IllegalStateException("Workspace directory does not exist: " + workspace);
                }
            }

            List<String> pendingFiles = sourceControl.changedFiles(workspace);
            boolean touchesWorkflows = pendingFiles.stream()
                    .anyMatch(f -> f.replace('\\', '/').startsWith(".github/workflows/"));
            if (touchesWorkflows && !github.installationHasWorkflowPermission(publication.installationId())) {
                throw new SecurityException("Remediation touches GitHub Actions workflow files (.github/workflows/), which requires the GitHub App to have 'Workflows: Read and write' permission. Please grant 'Workflows: Read and write' permission in your GitHub App settings (Developer settings -> GitHub Apps -> Permissions & events -> Repository permissions -> Workflows) and accept the updated permissions for this repository.");
            }
            if (!reconstructedFromBundle && publication.commitSha() != null) {
                if (!publication.commitSha().equalsIgnoreCase(sourceControl.workspaceHead(workspace))
                        || !pendingFiles.isEmpty()) {
                    conflictRun(run, "WORKSPACE_CHANGED", "The approved publication workspace changed");
                    throw new IllegalStateException("Publication workspace changed after approval");
                }
            } else if (!pendingFiles.isEmpty()) {
                Map<String, String> currentHashes = sourceControl.changedFileHashes(workspace);
                Map<String, String> verification = database.getVerificationEvidence(run.runId());
                String currentDigest = approvalDigest(run, publication, currentHashes, verification);
                String legacyPipeDigest = pipeApprovalDigest(run, publication, currentHashes, verification);
                if (!currentDigest.equals(publication.approvalDigest())
                        && !legacyPipeDigest.equals(publication.approvalDigest())) {
                    conflictRun(run, "APPROVAL_STALE", "The approved file hashes changed before publication");
                    throw new IllegalStateException("Approved files changed before publication");
                }
            }
            database.updateAgentRun(run.runId(), AgentPhase.COMMITTING, AgentRunStatus.PUBLISHING,
                    run.iteration(), run.retryCount(), run.patchApplied(), run.compilePassed(), run.rescanPassed(),
                    run.testsPassed(), run.checkpointJson(), run.finalSummary(), null, null);
            emit(sink, Map.of("type", "publish_progress", "runId", run.runId(), "phase", "COMMITTING",
                    "message", "Creating the approved bot commit..."));
            AtomicReference<RunPublicationRecord> checkpointed = new AtomicReference<>(publication);
            try {
                Vulnerability vulnerability = database.getVulnerabilityById(run.vulnerabilityId())
                        .orElseThrow(() -> new IllegalStateException("Run finding no longer exists"));
                String summary = prSummary(run.runId(), vulnerability);
                PublishResult result = pullRequests.publish(repository, workspace,
                        publication.baseBranch(), publication.branchName(), installationToken, user.login(),
                        run.runId(), vulnerability, summary, checkpoint -> {
                            RunPublicationRecord current = checkpointed.get();
                            String pushStatus = "PUSHED".equals(checkpoint.phase()) ? "PUSHED" : current.pushStatus();
                            RunPublicationRecord saved = copyPublication(current, current.approvalDigest(),
                                    current.approvedBy(), current.approvedAt(), checkpoint.commitSha(), pushStatus,
                                    current.pullRequestNumber(), current.pullRequestUrl(), current.pullRequestState(),
                                    null);
                            database.saveRunPublication(saved);
                            checkpointed.set(saved);
                            AgentPhase phase = "COMMITTED".equals(checkpoint.phase()) ? AgentPhase.PUSHING
                                    : "PUSHED".equals(checkpoint.phase()) ? AgentPhase.CREATING_PR : AgentPhase.TRACKING_PR;
                            database.updateAgentRun(run.runId(), phase, AgentRunStatus.PUBLISHING,
                                    run.iteration(), run.retryCount(), run.patchApplied(), run.compilePassed(),
                                    run.rescanPassed(), run.testsPassed(), run.checkpointJson(), run.finalSummary(), null,
                                    null);
                            emit(sink, Map.of("type", "publish_progress", "runId", run.runId(), "phase", phase.name(),
                                    "message",
                                    "COMMITTED".equals(checkpoint.phase())
                                            ? "Approved commit created; pushing bot branch..."
                                            : "PUSHED".equals(checkpoint.phase())
                                                    ? "Bot branch pushed; creating pull request..."
                                                    : "Pull request created; finalizing durable state..."));
                        });
                publication = checkpointed.get();
                RunPublicationRecord completed = copyPublication(publication, publication.approvalDigest(),
                        publication.approvedBy(), publication.approvedAt(), result.commitSha(), "PUSHED",
                        result.pullRequestNumber(), result.pullRequestUrl(), "OPEN", null);
                database.saveRunPublication(completed);
                database.updateAgentRun(run.runId(), AgentPhase.TRACKING_PR, AgentRunStatus.PR_OPEN,
                        run.iteration(), run.retryCount(), run.patchApplied(), run.compilePassed(), run.rescanPassed(),
                        run.testsPassed(), run.checkpointJson(), run.finalSummary(), null, null);
                vulnerability.setStatus(VulnerabilityStatus.PR_OPEN);
                database.updateVulnerabilityStatus(vulnerability.getId(), vulnerability.getStatus(),
                        vulnerability.getProposedFix());
                refreshReport(publication.reportKey(), repository);
                safeCleanup(Path.of(publication.workspacePath()));
                emit(sink, Map.of("type", "pr_created", "runId", run.runId(), "runStatus", "PR_OPEN",
                        "branchName", result.branchName(), "commitSha", result.commitSha(),
                        "pullRequestNumber", result.pullRequestNumber(), "pullRequestUrl", result.pullRequestUrl(),
                        "message", "Pull request created. The finding will be marked FIXED only after merge."));
            } catch (Exception e) {
                publication = checkpointed.get();
                String failedStatus = "PUSHED".equals(publication.pushStatus()) ? "PUSHED" : "FAILED";
                RunPublicationRecord failed = copyPublication(publication, publication.approvalDigest(),
                        publication.approvedBy(), publication.approvedAt(), publication.commitSha(), failedStatus,
                        publication.pullRequestNumber(), publication.pullRequestUrl(), publication.pullRequestState(),
                        safeMessage(e));
                database.saveRunPublication(failed);
                AgentPhase failedPhase = "PUSHED".equals(failedStatus) ? AgentPhase.CREATING_PR
                        : publication.commitSha() == null ? AgentPhase.COMMITTING : AgentPhase.PUSHING;
                database.updateAgentRun(run.runId(), failedPhase, AgentRunStatus.PUBLISH_FAILED,
                        run.iteration(), run.retryCount(), run.patchApplied(), run.compilePassed(), run.rescanPassed(),
                        run.testsPassed(), run.checkpointJson(), run.finalSummary(), "PUBLISH_FAILED", safeMessage(e));
                throw e;
            }
        } finally {
            if (ephemeralWorkspace != null) {
                safeCleanup(ephemeralWorkspace);
            }
        }
    }

    private ApprovalPreview buildApprovalPreview(AuthenticatedUser user, String runId, boolean persist) {
        AgentRunRecord run = requireOwnedRun(user, runId);
        if (run.status() != AgentRunStatus.AWAITING_APPROVAL)
            throw new IllegalStateException("Run is not awaiting approval");
        RunPublicationRecord publication = requirePublication(runId);
        ManagedRepository repository = repositoryAccess.requireRepository(publication.repositoryId());
        Path workspace = Path.of(publication.workspacePath());
        Map<String, String> verification = database.getVerificationEvidence(runId);

        List<String> files;
        String diff;
        Map<String, String> hashes;
        String summary = Optional.ofNullable(run.finalSummary())
                .filter(s -> !s.isBlank())
                .orElse("Verified security remediation");

        Optional<PatchBundle> bundleOpt = Optional.empty();
        boolean useLocalWorkspace = Files.isDirectory(workspace)
                && (Files.isDirectory(workspace.resolve(".git")) || patchBundleService == null);
        if (!useLocalWorkspace && patchBundleService != null) {
            bundleOpt = patchBundleService.getPatchBundle(runId);
            if (bundleOpt.isEmpty() && Files.isDirectory(workspace)) {
                useLocalWorkspace = true;
            }
        }

        if (useLocalWorkspace) {
            files = sourceControl.changedFiles(workspace);
            if (files.isEmpty()) {
                failZeroDiff(run);
            }
            diff = sourceControl.workspaceDiff(workspace);
            hashes = sourceControl.changedFileHashes(workspace);
        } else if (bundleOpt.isPresent()) {
            PatchBundle bundle = bundleOpt.get();
            files = bundle.changedFiles() != null ? bundle.changedFiles() : List.of();
            if (files.isEmpty()) {
                failZeroDiff(run);
            }
            diff = bundle.unifiedDiff() != null ? bundle.unifiedDiff() : "";
            hashes = bundle.fileHashes() != null ? bundle.fileHashes() : Map.of();
            if (run.finalSummary() == null || run.finalSummary().isBlank()) {
                summary = Optional.ofNullable(bundle.summary())
                        .filter(s -> !s.isBlank())
                        .orElse("Verified security remediation");
            }
        } else {
            throw new IllegalStateException(patchBundleService != null
                    ? "Remediation workspace is no longer available and no patch bundle was found for run " + runId
                    : "Remediation workspace is no longer available for run " + runId);
        }

        if (diff.length() > MAX_DIFF_CHARS)
            diff = diff.substring(0, MAX_DIFF_CHARS) + "\n... [diff truncated]";
        String digest = (!persist && publication.approvalDigest() != null && !publication.approvalDigest().isBlank())
                ? publication.approvalDigest()
                : approvalDigest(run, publication, hashes, verification);
        if (persist)
            database.saveRunPublication(copyPublication(publication, digest, null, null,
                    null, publication.pushStatus(), null, null, null, null));
        return new ApprovalPreview(runId, run.vulnerabilityId(), repository.fullName(), publication.baseBranch(),
                publication.baseSha(), publication.branchName(), files, diff, verification,
                summary, digest);
    }

    private void failZeroDiff(AgentRunRecord run) {
        database.updateAgentRun(run.runId(), AgentPhase.FAILED, AgentRunStatus.FAILED,
                run.iteration(), run.retryCount(), run.patchApplied(), run.compilePassed(), run.rescanPassed(),
                run.testsPassed(), run.checkpointJson(), run.finalSummary(), "ZERO_DIFF",
                "Verified run has no changed files to approve.");
        throw new IllegalStateException("Verified run has no changed files to approve. Run marked as FAILED.");
    }

    private String pipeApprovalDigest(AgentRunRecord run, RunPublicationRecord pub, Map<String, String> hashes,
            Map<String, String> verify) {
        String data = run.vulnerabilityId() + "|" + pub.baseSha() + "|" + pub.branchName() + "|"
                + hashes.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).sorted()
                        .collect(Collectors.joining(","))
                + "|" + verify.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).sorted()
                        .collect(Collectors.joining(","));
        return sha256(data);
    }

    private AgentRunRecord requireOwnedRun(AuthenticatedUser user, String runId) {
        RunPublicationRecord publication = requirePublication(runId);
        if (user != null && "github-bot".equals(user.userId())) {
            return database.getAgentRun(runId).orElseThrow(() -> new IllegalArgumentException("Unknown run"));
        }
        if (!publication.userId().equals(user.userId()))
            throw new SecurityException("Only the run owner may approve it");
        return database.getAgentRun(runId).orElseThrow(() -> new IllegalArgumentException("Unknown run"));
    }

    private RunPublicationRecord requirePublication(String runId) {
        return database.getRunPublication(runId).orElseThrow(() -> new IllegalArgumentException("Unknown managed run"));
    }

    private void requireThreadOwner(String threadId, AuthenticatedUser user) {
        if (threadId == null) {
            throw new SecurityException("Thread ID is required");
        }
        if (user != null && "github-bot".equals(user.userId())) {
            return;
        }
        if (!database.memoryThreadBelongsTo(threadId, user.userId()))
            throw new SecurityException("Conversation does not belong to the authenticated user");
    }

    private String approvalDigest(AgentRunRecord run, RunPublicationRecord publication,
            Map<String, String> hashes, Map<String, String> verification) {
        try {
            Map<String, Object> canonical = new LinkedHashMap<>();
            canonical.put("runId", run.runId());
            canonical.put("vulnerabilityId", run.vulnerabilityId());
            canonical.put("repositoryId", publication.repositoryId());
            canonical.put("baseBranch", publication.baseBranch());
            canonical.put("baseSha", publication.baseSha());
            canonical.put("branchName", publication.branchName());
            canonical.put("files", new TreeMap<>(hashes));
            canonical.put("verification", new TreeMap<>(verification));
            return sha256(objectMapper.writeValueAsString(canonical));
        } catch (Exception e) {
            throw new IllegalStateException("Could not bind approval preview", e);
        }
    }

    private String prSummary(String runId, Vulnerability vulnerability) {
        StringBuilder summary = new StringBuilder(Optional.ofNullable(vulnerability.getProposedFix())
                .orElse("Verified remediation for " + vulnerability.getVulnType()));
        Map<String, String> evidence = database.getVerificationEvidence(runId);
        if (!evidence.isEmpty()) {
            summary.append("\n\n## Verification\n");
            evidence.forEach(
                    (kind, result) -> summary.append("- ").append(kind).append(": ").append(result).append("\n"));
        }
        return redactor.redactAndCap(summary.toString(), 12_000);
    }

    private void refreshReport(String reportKey, ManagedRepository repository) {
        database.getReport(reportKey).ifPresent(report -> {
            List<Vulnerability> findings = new ArrayList<>(report.getFindings());
            for (int i = 0; i < findings.size(); i++) {
                int index = i;
                database.getVulnerabilityById(findings.get(i).getId(), reportKey)
                        .ifPresent(v -> findings.set(index, v));
            }
            String markdown = reporter.generateMarkdown(findings, report.getMetadata(), repository.fullName());
            String html = reporter.generateHtml(findings, report.getMetadata(), repository.fullName());
            database.saveReport(reportKey, markdown, html, findings, report.getMetadata());
        });
    }

    private RunPublicationRecord copyPublication(RunPublicationRecord p, String digest, String approvedBy,
            LocalDateTime approvedAt, String commitSha, String pushStatus,
            Integer prNumber, String prUrl, String prState, String error) {
        return new RunPublicationRecord(p.runId(), p.userId(), p.repositoryId(), p.installationId(), p.reportKey(),
                p.baseBranch(), p.baseSha(), p.workspacePath(), p.branchName(), digest, approvedBy, approvedAt,
                commitSha, pushStatus, prNumber, prUrl, prState, error);
    }

    private void conflictRun(AgentRunRecord run, String code, String detail) {
        database.updateAgentRun(run.runId(), AgentPhase.CONFLICTED, AgentRunStatus.CONFLICTED, run.iteration(),
                run.retryCount(),
                run.patchApplied(), run.compilePassed(), run.rescanPassed(), run.testsPassed(), run.checkpointJson(),
                run.finalSummary(), code, detail);
    }

    private void emit(Sinks.Many<String> sink, Map<String, ?> event) {
        String payload;
        try {
            payload = objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            payload = "{\"type\":\"status\",\"message\":\"Event serialization failed\"}";
        }
        synchronized (sink) {
            sink.tryEmitNext(payload);
        }
    }

    private void safeCleanup(Path path) {
        try {
            sourceControl.cleanupWorkspace(path);
        } catch (Exception e) {
            logger.warn("Managed workspace cleanup failed: {}", safeMessage(e));
        }
    }

    private String safeMessage(Throwable e) {
        LlmErrorClassifier.ClassifiedError classified = LlmErrorClassifier.classify(e);
        return redactor.redactAndCap(classified.userMessage(), 500);
    }

    private String safeRunStatus(String runId) {
        try {
            return database.getAgentRun(runId).map(value -> value.status().name()).orElse("PUBLISH_FAILED");
        } catch (Exception ignored) {
            return "PUBLISH_FAILED";
        }
    }

    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Scheduled(fixedRate = 3_600_000, initialDelay = 300_000)
    public void cleanupStaleWorkspaces() {
        try {
            List<RunPublicationRecord> stale = database.findStaleWorkspaces(
                    List.of("FAILED", "INTERRUPTED", "PR_MERGED", "PR_CLOSED", "REJECTED", "DISCARDED"),
                    LocalDateTime.now(ZoneOffset.UTC).minusHours(1));
            int cleaned = 0;
            for (RunPublicationRecord pub : stale) {
                try {
                    sourceControl.cleanupWorkspace(Path.of(pub.workspacePath()));
                    cleaned++;
                } catch (Exception e) {
                    logger.debug("Workspace already cleaned or inaccessible: {}", pub.workspacePath());
                }
            }
            if (cleaned > 0)
                logger.info("Cleaned {} stale workspaces", cleaned);
        } catch (Exception e) {
            logger.warn("Stale workspace cleanup failed: {}", safeMessage(e));
        }
    }

    private void recordNotification(String userId, String type, String message) {
        if (database == null || userId == null || userId.isBlank() || message == null || message.isBlank()) {
            return;
        }
        try {
            database.saveNotification(new Notification(userId, type, message));
        } catch (Exception ex) {
            logger.warn("Could not persist notification for user {}: {}", userId, ex.getMessage());
        }
    }
}
