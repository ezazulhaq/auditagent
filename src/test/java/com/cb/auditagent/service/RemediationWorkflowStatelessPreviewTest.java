package com.cb.auditagent.service;

import com.cb.auditagent.config.AgentConfig;
import com.cb.auditagent.config.MemoryConfig;
import com.cb.auditagent.domain.*;
import com.cb.auditagent.graph.DatabaseCheckpointSaver;
import com.cb.auditagent.graph.MultiAgentRemediationGraph;
import com.cb.auditagent.graph.RemediationGraph;
import com.cb.auditagent.graph.workflow.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RemediationWorkflowStatelessPreviewTest {

    @TempDir
    Path tempDir;

    private DatabaseService database;
    private SourceControlProvider sourceControl;
    private PullRequestProvider pullRequests;
    private GitHubApiClient github;
    private GitHubAuthService auth;
    private LlmService llm;
    private ObjectMapper objectMapper;
    private MemoryRedactor redactor;
    private RemediationWorkflowGraph workflowGraph;
    private RepositoryAccessService repositoryAccess;
    private ReporterService reporter;
    private AgentConfig agentConfig;
    private PatchBundleService patchBundleService;
    private RemediationWorkflowService service;

    private final AuthenticatedUser user = new AuthenticatedUser("github:42", 42, "dev-user", "Dev User", "", "csrf");
    private final ManagedRepository repository = new ManagedRepository(
            100L, 10L, "owner", "repo", "owner/repo",
            "https://github.com/owner/repo.git", "main", true, "WRITE");

    @BeforeEach
    void setUp() throws Exception {
        database = mock(DatabaseService.class);
        sourceControl = mock(SourceControlProvider.class);
        pullRequests = mock(PullRequestProvider.class);
        github = mock(GitHubApiClient.class);
        auth = mock(GitHubAuthService.class);
        llm = mock(LlmService.class);
        objectMapper = new ObjectMapper();
        redactor = new MemoryRedactor(new MemoryConfig());
        repositoryAccess = mock(RepositoryAccessService.class);
        reporter = mock(ReporterService.class);
        patchBundleService = mock(PatchBundleService.class);
        agentConfig = new AgentConfig();
        agentConfig.setStatelessWorkspaces(true);

        workflowGraph = new RemediationWorkflowGraph(
                mock(ValidateAccessNode.class),
                mock(CloneWorkspaceNode.class),
                mock(ApprovalReadyNode.class),
                mock(RejectNode.class),
                mock(PublicationNode.class),
                mock(RemediationGraph.class),
                mock(MultiAgentRemediationGraph.class),
                mock(DatabaseCheckpointSaver.class),
                agentConfig);

        when(repositoryAccess.requireRepository(100L)).thenReturn(repository);

        service = new RemediationWorkflowService(
                database, sourceControl, pullRequests, github, auth, llm, objectMapper,
                redactor, workflowGraph, repositoryAccess, reporter, agentConfig,
                null, null, patchBundleService);
    }

    @Test
    @DisplayName("approvalPreview reconstructs preview from PatchBundle when local stateless workspace was deleted")
    void approvalPreview_fallsBackToPatchBundleWhenWorkspaceMissing() {
        String runId = "run-4d153b930be6";
        String vulnId = "VULN-4D153B930BE6";
        Path deletedWorkspace = tempDir.resolve("deleted-run-workspace");

        AgentRunRecord run = new AgentRunRecord(
                runId, "thread-1", vulnId, "fp-1", deletedWorkspace.toString(),
                AgentPhase.AWAITING_APPROVAL, AgentRunStatus.AWAITING_APPROVAL,
                3, 0, 15, true, true, true, true, null,
                "Parameterized SQL query.", null, null, LocalDateTime.now());
        RunPublicationRecord publication = new RunPublicationRecord(
                runId, user.userId(), 100L, 10L, "github:100:main",
                "main", "base-sha-123", deletedWorkspace.toString(), "auditagent/fix-" + vulnId,
                "stored-approval-digest", null, null, null, "NOT_STARTED",
                null, null, null, null);
        PatchBundle bundle = new PatchBundle(
                runId, vulnId, 100L, "main", "base-sha-123", "auditagent/fix-" + vulnId,
                "diff --git a/src/Dao.java b/src/Dao.java\n+PreparedStatement ps;",
                List.of("src/Dao.java"),
                Map.of("src/Dao.java", "hash-after-1"),
                Map.of("src/Dao.java", "class Dao {}"),
                "Bundle summary",
                Instant.now().toString());

        when(database.getRunPublication(runId)).thenReturn(Optional.of(publication));
        when(database.getAgentRun(runId)).thenReturn(Optional.of(run));
        when(database.getVerificationEvidence(runId)).thenReturn(Map.of("BUILD", "PASS", "RESCAN", "PASS"));
        when(patchBundleService.getPatchBundle(runId)).thenReturn(Optional.of(bundle));

        ApprovalPreview preview = service.approvalPreview(user, runId);

        assertNotNull(preview);
        assertEquals(runId, preview.runId());
        assertEquals(vulnId, preview.vulnerabilityId());
        assertEquals("owner/repo", preview.repository());
        assertEquals(List.of("src/Dao.java"), preview.changedFiles());
        assertTrue(preview.diff().contains("PreparedStatement ps"));
        assertEquals("stored-approval-digest", preview.approvalDigest());
        assertEquals("Parameterized SQL query.", preview.summary());
        assertEquals(Map.of("BUILD", "PASS", "RESCAN", "PASS"), preview.verification());
        verifyNoInteractions(sourceControl);
    }

    @Test
    @DisplayName("approvalPreview throws clear IllegalStateException when both workspace and patch bundle are missing")
    void approvalPreview_throwsWhenBothWorkspaceAndBundleMissing() {
        String runId = "run-missing";
        Path deletedWorkspace = tempDir.resolve("missing-workspace");

        AgentRunRecord run = new AgentRunRecord(
                runId, "thread-1", "VULN-1", "fp-1", deletedWorkspace.toString(),
                AgentPhase.AWAITING_APPROVAL, AgentRunStatus.AWAITING_APPROVAL,
                2, 0, 15, true, true, true, true, null,
                "Fixed", null, null, LocalDateTime.now());
        RunPublicationRecord publication = new RunPublicationRecord(
                runId, user.userId(), 100L, 10L, "github:100:main",
                "main", "base-sha-123", deletedWorkspace.toString(), "auditagent/fix-VULN-1",
                "digest", null, null, null, "NOT_STARTED",
                null, null, null, null);

        when(database.getRunPublication(runId)).thenReturn(Optional.of(publication));
        when(database.getAgentRun(runId)).thenReturn(Optional.of(run));
        when(patchBundleService.getPatchBundle(runId)).thenReturn(Optional.empty());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.approvalPreview(user, runId));

        assertTrue(ex.getMessage().contains("no patch bundle was found"));
        verifyNoInteractions(sourceControl);
    }

    @Test
    @DisplayName("retryPublish reconstructs ephemeral workspace from PatchBundle when stateless workspace was deleted")
    void retryPublish_reconstructsEphemeralWorkspaceFromPatchBundle() {
        String runId = "run-retry-1";
        String vulnId = "VULN-RETRY";
        Path deletedWorkspace = tempDir.resolve("deleted-retry-workspace");
        Path ephemeralWorkspace = tempDir.resolve("ephemeral-retry-workspace");

        Map<String, String> hashes = Map.of("src/Dao.java", "hash-after-1");
        Map<String, String> verification = Map.of("BUILD", "PASS");
        String pipeDigest = sha256(vulnId + "|base-sha-123|auditagent/fix-" + vulnId + "|"
                + hashes.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).sorted()
                        .collect(Collectors.joining(","))
                + "|" + verification.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).sorted()
                        .collect(Collectors.joining(",")));

        AgentRunRecord run = new AgentRunRecord(
                runId, "thread-1", vulnId, "fp-1", deletedWorkspace.toString(),
                AgentPhase.PUSHING, AgentRunStatus.PUBLISH_FAILED,
                3, 0, 15, true, true, true, true, null,
                "Fixed SQLi", "PUBLISH_FAILED", "timeout", LocalDateTime.now());
        RunPublicationRecord publication = new RunPublicationRecord(
                runId, user.userId(), 100L, 10L, "github:100:main",
                "main", "base-sha-123", deletedWorkspace.toString(), "auditagent/fix-" + vulnId,
                pipeDigest, user.login(), LocalDateTime.now(ZoneOffset.UTC),
                "stale-commit-sha", "FAILED", null, null, null, "timeout");
        Vulnerability vulnerability = new Vulnerability(
                vulnId, "src/Dao.java", 10, "unsafe", Severity.HIGH, "SQLi", "Unsafe", "java");
        PatchBundle bundle = new PatchBundle(
                runId, vulnId, 100L, "main", "base-sha-123", "auditagent/fix-" + vulnId,
                "diff --git a/src/Dao.java b/src/Dao.java", List.of("src/Dao.java"),
                hashes, Map.of("src/Dao.java", "class Dao {}"), "Fixed SQLi", Instant.now().toString());

        when(database.getRunPublication(runId)).thenReturn(Optional.of(publication));
        when(database.getAgentRun(runId)).thenReturn(Optional.of(run));
        when(database.getVulnerabilityById(vulnId)).thenReturn(Optional.of(vulnerability));
        when(database.getVerificationEvidence(runId)).thenReturn(verification);
        when(auth.accessToken(user.userId())).thenReturn("user-token");
        when(sourceControl.userCanPush("user-token", repository)).thenReturn(true);
        when(github.installationToken(10L)).thenReturn("inst-token");
        when(github.installationCanPublish(10L)).thenReturn(true);
        when(github.installationHasWorkflowPermission(10L)).thenReturn(true);
        when(sourceControl.branchHead(repository, "main", "inst-token")).thenReturn("base-sha-123");
        when(patchBundleService.getPatchBundle(runId)).thenReturn(Optional.of(bundle));
        when(sourceControl.cloneAtCommit(eq(repository), eq("main"), eq("base-sha-123"), eq("inst-token"), anyString()))
                .thenReturn(ephemeralWorkspace);
        when(sourceControl.changedFiles(ephemeralWorkspace)).thenReturn(List.of("src/Dao.java"));
        when(sourceControl.changedFileHashes(ephemeralWorkspace)).thenReturn(hashes);
        when(pullRequests.publish(eq(repository), eq(ephemeralWorkspace), eq("main"),
                eq("auditagent/fix-" + vulnId), eq("inst-token"), eq(user.login()),
                eq(runId), eq(vulnerability), anyString(), any()))
                .thenReturn(new PublishResult("auditagent/fix-" + vulnId, "new-commit", 99,
                        "https://github.com/owner/repo/pull/99"));

        List<String> events = service.retryPublish(user, runId).collectList().block();

        assertNotNull(events);
        assertTrue(events.stream().anyMatch(e -> e.contains("\"type\":\"pr_created\"") && e.contains("\"pullRequestNumber\":99")));
        verify(patchBundleService).applyBundleToWorkspace(ephemeralWorkspace, bundle);
        verify(sourceControl).cleanupWorkspace(ephemeralWorkspace);
    }

    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
