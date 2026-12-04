# Backend guide

## Application entry and framework

`AuditagentApplication` starts Spring Boot. The backend uses Java 21, Spring Boot 4.0.6, WebFlux, validation, Actuator, LangChain4j 1.22.0, PostgreSQL JDBC driver, JGit 7.6, and aligned AWS SDK modules. Spring AI is fully deprecated and removed.

## Controllers

### `AuthController`

- Returns authentication/configuration state and the CSRF token.
- Starts OAuth and creates the ten-minute browser-state cookie.
- Completes OAuth, creates the session cookie, expires the state cookie, and redirects to the frontend.
- Logs out by deleting the session and expiring the cookie.

### `GitHubRepositoryController`

- Lists repositories from the user's installations and upserts their server-side metadata.
- Loads branches only after retrieving stored repository metadata and revalidating user read access.
- Serves tracked GitHub issues (`GET /api/github/repositories/{repositoryId}/issues`) for the authenticated user, validating access, actively synchronizing tagged issues from GitHub REST API on demand, and returning persisted issue triage status.

### `AuditController`

- `/scan`: requires repository ID and nonblank branch; local paths are explicitly disabled. Coordinates scanning via `ScanOrchestratorService.enqueueAndStreamScan`, checking cache snapshots and dispatching background tasks to `auditagent.scan.queue` with real-time SSE progress streamed over RabbitMQ fanout `auditagent.events`.
- `/analyze`: requires repository ID and branch and starts managed remediation.
- `/reports`: restores the latest repository/branch report.
- `/skills`: lists dynamically discovered local skills.
- `/chat`: requires thread ownership and repository access, then loads findings from PostgreSQL.

### `ProjectUploadController`

- `POST /api/scan/upload`: accepts `multipart/form-data` with `file` (ZIP archive, max 50MB) and optional `projectName`. Authenticates the caller, validates CSRF, streams SSE progress events from `ProjectUploadService`, and returns the completed scan with assigned `uploadId`.
- `GET /api/reports/upload`: restores the latest scan report for an uploaded project owned by the authenticated caller.
- `GET /api/reports/upload/export`: exports the authorized uploaded project report as on-demand PDF or Markdown.

### `MemoryController`

- Creates/restores the stable user/repository/branch thread.
- Returns user-visible general messages, active recoverable run, publication, active finding, and FTS health.
- Reconciles an open PR with GitHub during restore.
- Forgets a thread after discarding unpublished recoverable work.
- Forgets repository memory by report key.
- Resumes or discards runs.

### `RunPublicationController`

- Builds the PR preview and autonomously proceeds to creation.
- Accepts the only structured decisions.
- Retries an approved publication failure.

### `GitHubWebhookController`

- Validates `X-Hub-Signature-256` with HMAC-SHA256.
- Deduplicates `X-GitHub-Delivery`.
- Routes `pull_request` events to `PullRequestLifecycleService` (processing `closed` actions with merge/close status).
- Routes `issues` and `issue_comment` events to `IssueLifecycleService` (processing `opened`, `reopened`, `labeled`, `created`, and `closed` actions).
- Ignores unsupported event types after recording delivery.
- Releases the delivery claim if processing fails, allowing GitHub to retry.

### `ObservabilityController`

- Provides endpoints for tracking AI utilization.

- Backed by user-bound queries in `DatabaseService`.

### `DocRouter` and `DocHandler`

- Exposes `GET /api/docs` and `GET /api/docs/{filename}` via WebFlux functional routing.
- Reads `.md` files from the configured `doc/` directory (`auditagent.docs.dir`, default `doc`) in sorted order and falls back to packaged `classpath*:doc/*.md` resources when running from a JAR or container without a working-directory `doc/` folder.
- Rejects directory-traversal characters and non-Markdown filenames with `403` and returns `text/plain; charset=UTF-8` content.

### `UserLlmConfigController`

- `GET /api/user/llm-config`: Retrieves the current user's saved LLM provider, base URL, primary model, supervisor model, and masked API key (`sk-or-••••••••3a8f`).
- `POST /api/user/llm-config`: Validates and saves or updates the authenticated user's LLM credentials, encrypting the API key using AES-GCM via `TokenCipher` and evicting any cached model instances for that user.
- `POST /api/user/llm-config/test`: Tests live API connectivity to the configured provider and model using an ephemeral ping prompt before saving.

### `ApiExceptionHandler`

- `SecurityException` → 403.
- `IllegalArgumentException` → 400.
- `IllegalStateException` → 409.
- `UserLlmConfigurationException` → 422 Unprocessable Entity (code: `LLM_KEY_REQUIRED`).
- Messages are secret-redacted and capped at 500 characters.
- Filter-level unauthenticated requests return 401 directly.

## Configuration components

### `ApiSecurityFilter`

Runs near highest precedence. It authenticates protected `/api/**` requests and attaches `AuthenticatedUser` to exchange attributes. Non-GET/HEAD requests require the session's CSRF token.

### `CorsConfig`

Allows configured frontend origin, credentials, `GET`, `POST`, `DELETE`, `OPTIONS`, `Content-Type`, and `X-CSRF-Token`.

### `GitHubAppConfig`

Holds GitHub credentials, endpoints, workspace root, API version, cookie behavior, and session duration. "Configured" requires App ID, client ID/secret, private key, webhook secret, and token-encryption key.

### `AgentConfig`, `ScannerConfig`, and `MemoryConfig`

Typed and validated settings for model/tool limits, Semgrep timeout and heartbeat, backup path, retention, context budget, retrieval, and content caps.

### `LlmProperties`

Binds `auditagent.llm` properties, controlling `user-keys-required` (default: `true`), execution `mode` (`user` vs `system`), provider (`openrouter` or `openai-compatible`), and fallback system-level OpenAI credentials (`openai.base-url`, `openai.api-key`, `openai.model-name`).

### `LangChainModelConfig`

Builds the tool-calling OpenAI-compatible model with configured model name, base URL, temperature, and output tokens. Uses standard OpenAI API key configuration.

### `Jackson2Config`

Provides a Jackson 2 mapper needed by current integrations when Spring Boot 4's default JSON generation differs.

## Core services

### `RepositoryAccessService`

Centralizes access control logic. It verifies whether an authenticated user has the necessary permissions (e.g., `READ` or `WRITE` access) to perform actions on a specific repository.

### `ScanOrchestratorService`

Coordinates the repository scanning workflow via `enqueueAndStreamScan`. It handles commit cache checks, background task dispatching to RabbitMQ (`auditagent.scan.queue`), scan execution via `ScannerService`, finding triage via `FindingTriageService`, generating reports via `ReporterService`, persisting snapshots, and streaming progress and complete events over `EventBroadcastService`. The terminal `complete` event packages the full report contract (`html_report`, `findings`, `metadata`, `report_available`, `repositoryId`) so both cached hits and background scan executions hydrate the frontend findings view and HTML report immediately.

### `FindingTriageService`

Provides bounded finding triage against LLM endpoints during scan execution. Enforces configurable `Semaphore` concurrency (`auditagent.jev.triage.concurrency: 8`) and exponential backoff retry on HTTP 429 rate limit errors (500ms, 1500ms, 3500ms + jitter). When retries are exhausted, findings are gracefully retained as `UNVERIFIED` without failing the scan.

### `EventBroadcastService`

Bridges lifecycle events across pods using the RabbitMQ `auditagent.events` Fanout exchange. Emits enriched payloads containing `jobId`, `runId`, and `type`, persists events in PostgreSQL `job_event_log`, and matches incoming events to local ephemeral queue listeners (`EventIngressListener`) on web pods, streaming directly into Reactor SSE Flux sinks. Manages both job-scoped sinks (`listenEvents`) and repository-scoped sinks (`listenRepositoryEvents(repositoryId, branch)`), dispatching real-time notifications such as `pr_lifecycle` events to all connected clients on `GET /api/repositories/{repositoryId}/events` with automated 15-second keepalive heartbeats and disconnect cleanup.

### `ProjectUploadService` and `ZipArchiveExtractor`

Coordinates manual project upload scanning. `ZipArchiveExtractor` checks magic ZIP bytes, enforces ZipSlip directory traversal guards, limits uncompressed payload to 250MB and 10,000 files, and skips build/dependency folders (`node_modules`, `.git`, `vendor`, `target`, `dist`). `ProjectUploadService` executes the Semgrep scan in an isolated temporary directory, persists the report (`upload:<uploadId>`) and findings in DuckDB/PostgreSQL, associates `UploadedProject` with the authenticated user ID, and guarantees immediate cleanup of all temporary files in a `finally` block. It also handles authorized report retrieval and on-demand PDF/Markdown report export.

### `RemediationWorkflowService`

Orchestrates the AI remediation lifecycle for individual vulnerabilities and multi-vulnerability batches (`analyzeBatch`). It executes the multi-agent Star Topology graph via LangGraph4j, manages stateful transitions (cloning, fixing, verifying) up to `AWAITING_APPROVAL`, reconstructs approval previews (`approvalPreview`) and retry publications (`retryPublish`) from `PatchBundleService` when stateless workspaces have been cleaned up, handles manual resume/discard actions, and processes autonomous publication. In batch mode, it bounds concurrency using a semaphore configured by `AgentConfig.getBatchConcurrency()` on virtual threads, keeps an active worker registry for instant cancellation, isolates failures so one errored finding does not abort the batch, and serializes SSE emissions across concurrent worker threads so batch progress, `approval_ready`, and `analysis_complete` events are never dropped.

### `PullRequestLifecycleService`

Processes GitHub pull request events via webhooks or manual reconciliation. It updates vulnerability states and handles positive memory creation and metrics tracking when PRs are merged or closed. When a pull request status transitions (merged or closed), it broadcasts a real-time `pr_lifecycle` event through `EventBroadcastService` across the cluster to update all active frontend clients reactively without polling.

### `IssueLifecycleService`

Handles asynchronous GitHub App issue and issue comment webhook events. It evaluates trigger criteria (labels such as `auditagent-fix`, `security`, `auditagent` or body/title/comment mentions of `@auditagent` or vulnerability IDs), resolves matching findings via two-tier extraction (explicit `VULN-ID` or LLM semantic triage against the latest scan findings of the default branch), executes autonomous remediation on an isolated issue thread (`issue-<repoId>-<issueNumber>`), creates PRs linking `Fixes #<issueNumber>`, persists tracked issue lifecycle states into `tracked_issues` (`ANALYZING`, `AWAITING_APPROVAL`, `PR_OPEN`, `FIXED`, `UNMATCHED`, `FAILED`, `DISCARDED`), and posts verification summaries and status updates back to the GitHub issue. When an issue is closed manually without PR merge, it discards active remediation runs for that issue thread and updates the tracked issue record.

### `UserLlmConfigService`

Manages user-provided LLM credentials stored in the `user_llm_configs` table. It ensures:
- API keys are encrypted at rest using AES-GCM via `TokenCipher`.
- API keys are masked (`sk-or-••••••••3a8f`) when transmitted to the frontend.
- When updating credentials, users can keep their existing key or supply a new one.
- Validates live connectivity against the target model and provider via ephemeral test prompt before saving.
- Automatically evicts cached models in `UserLlmClientFactory` upon configuration updates.

### `UserLlmClientFactory`

Provides dynamically instantiated and cached `ChatModel` and `StreamingChatModel` (LangChain4j) clients per authenticated user:
- Constructs provider-specific configurations (including OpenRouter headers and OpenAI-compatible base URLs).
- Dynamically resolves either user-scoped models (when configured or required) or system-level fallback models.
- Caches models using an unified cache keyed by `userId:type:model:hash(apiKey,baseUrl)`.
- Injected into `SupervisorNode`, `ModelCallNode`, `ChatConversationService`, and `LlmService` to resolve active user models on demand.

### `ChatConversationService`

Standardized exclusively on LangChain4j and implements `@Primary` `ChatService`:
- Handles conversational assistance with active vulnerability context and command tags (`[TRIGGER_SCAN]`, `[TRIGGER_FIX:VULN-ID]`).
- Supports synchronous generation (`chat`) and real-time Server-Sent Events token streaming (`chatStream`) via `StreamingChatModel` (with graceful fallback to `ChatModel`).
- Performs two-tier GitHub issue finding matching (Tier 1 regex, Tier 2 LangChain4j semantic matching).
- Automatically redacts and persists conversation turns via `ConversationMemoryService`.

### `RemediationToolRegistry`

Centralized registry for agent tool definitions and execution dispatching:
- Builds standard LangChain4j `ToolSpecification` schemas with parameters and requirements.
- Dispatches tool invocations to `AgentToolService` and `DatabaseService` with parameter validation and error serialization.
- Classifies mutating vs non-mutating tools and success return statuses.
- Generates reproducible SHA-256 idempotency keys for tool steps.

### `MemoryReflectionService`

Distills remediation wisdom into durable pattern memory via LangChain4j:
- Summarizes pull request diffs into abstract positive remediation patterns.
- Distills failed remediation trajectories into negative anti-pattern warnings.
- Redacts proprietary identifiers and persists global patterns in PostgreSQL.

### `LlmTokenAuditService`

Encapsulates token usage auditing and billing metrics:
- Records tokens consumed by model name to Micrometer counter `ai.tokens.consumed`.
- Persists per-run and per-thread token usage records to the database.

### `LlmService`

Coordinates the autonomous multi-turn tool-calling remediation loop:
- Acts as a backward-compatible facade delegating chat, tools, reflections, and token tracking to the decomposed domain services.
- Executes the autonomous ReAct tool-calling loop with sliding memory window, iteration budget awareness, stuck detection, and timeout handling.
- Checkpoints runs and persists verification results and file changes across iterations.

### `AgentToolService`

Implements the nine remediation tools. It owns secure paths, search caps, exact replacement, supported build/test commands, dynamic Semgrep rule selection and target rescans, process and rule timeouts, and file hashes.

### `FilePatchService`

Creates timestamped backups under `.auditagent/backups/<timestamp>/<relative-file>`, finds the newest backup, restores exact or latest backups, and creates simple unified diffs. Its legacy `applyPatch(Vulnerability)` supports exact and line-number replacement, but the current agent uses `AgentToolService.applyPatch()` for unique exact replacement and hash evidence.

### `ScannerService`

Detects languages, chooses rule folders, builds the Semgrep command, validates exit/output, parses JSON, calculates basic metrics, and maps findings. If a language directory or the base rule folder contains no YAML rules, it safely logs a warning and falls back to `--config auto`. Exit codes 0 and 1 are accepted; empty output, malformed JSON, and other exit codes extract detailed diagnostics from `stderr` or Semgrep's JSON `stdout` before throwing a `ScanExecutionException` to fail the scan without persisting invalid state.

### `ManagedProcessRunner`

Runs Semgrep with concurrent stdout/stderr draining so either OS pipe cannot block the other. It preserves complete JSON stdout, retains the final 64 KiB of stderr, emits monotonic liveness heartbeats, enforces the configured deadline, and terminates the root and observed descendant processes after a five-second graceful window. Descendants are also stopped after a normal or non-zero root exit so native RPC workers cannot retain workspace files.

`ManagedProcessEnvironment` supplies the scrubbed environment. HOME, Gradle, and XDG state remain inside the managed clone. Semgrep is the deliberate TEMP/TMP/TMPDIR exception: the runner creates a random `aa-*` directory directly under the real JVM OS-temp root because deeply nested Windows temp paths can make Semgrep's native RPC `socketpair` fail. The directory is unique to one scan, receives owner-only POSIX permissions where supported (and the current user's inherited temp ACL on Windows), is validated before use and deletion, and is cleaned only after descendant termination. Other managed build/test tools keep their temp directories inside the workspace.

### `ReporterService`

Creates a portable enterprise Markdown assessment and delegates management-ready PDF generation to a lazily initialized `PdfReportRenderer`. PDFBox writes the PDF entirely in memory with repository/branch/commit context, an executive summary, severity metrics, scan scope, paginated findings, bounded code previews, and confidentiality/page labels. Its reusable font metadata cache is directed to `auditagent-pdfbox-font-cache` below the JVM temporary directory so a locked-down service home is not required and application startup does not eagerly scan fonts. The full persisted Markdown is used for Markdown exports. Standalone HTML generation and escaping remain for storage and payload compatibility, but the current frontend neither executes nor downloads that HTML.

`ScanOrchestratorService.exportReport()` revalidates repository read access, resolves the latest branch snapshot, and returns a `ReportArtifact`. PDF and Markdown are rendered on demand from persisted findings and metadata so both exports are bound to the authorized repository, branch, and scanned base SHA; the stored Markdown remains the durable scan representation. Unsupported formats fail explicitly, and filenames are normalized and length-bounded safe repository/branch-derived values.

### `DatabaseService` and Domain Data Services

`DatabaseService` serves as the unified facade for application persistence, delegating domain queries and mutations to four specialized domain data services in `com.cb.auditagent.service.data`:
- **`ConversationDataService`**: Manages the `MemoryThread` aggregate root and associated `MemoryMessage` collections, handling thread existence, message appending with token estimates, filtered message retrieval, and cascade deletion.
- **`RemediationDataService`**: Manages the `AgentRun` aggregate root and dependent entities (`AgentStep`, `VerificationResult`, `RunChange`, `GraphCheckpoint`, `GraphNodeEvent`, `SubagentState`, `RunPublication`, `RepositoryMemory`, `GlobalRemediationPattern`). Encapsulates run creation/updates, checkpoint state, evidence logging, publication records, and PostgreSQL knowledge base FTS sync.
- **`UserDataService`**: Manages the `AppUser` aggregate root, user sessions, GitHub authorizations, OAuth state verifiers, and user notifications. Implements server-side time-window deduplication (60 seconds) in `saveNotification()` to prevent duplicate notifications when both background workers and active frontend SSE listeners report the same outcome.
- **`ScanDataService`**: Manages the `ManagedRepository` aggregate root, scan snapshots, scan history stats, scan reports, vulnerability findings, webhook delivery deduplication, and token usage metrics.
- **`DatabasePreflightCleanup`**: A specialized pre-flight startup bean that executes via `DataSource` before `entityManagerFactory` boots to purge legacy orphaned child records across messages, runs, steps, and checkpoints before PostgreSQL foreign key constraints are applied.

### Background Worker Durable Notifications

Both `RemediationWorkflowService` and `ScanOrchestratorService` directly persist user notifications to `user_notifications` via `DatabaseService.saveNotification()`:
- **Terminal Task Failures**: If a background remediation task fails (e.g., `STALE_BASE` branch desynchronization, LLM API error, compilation error) or a security scan fails (e.g., `SCAN_TIMEOUT`, execution error), the worker persists an `error` notification with the classified error message.
- **Milestone Completions**: When a pull request is created autonomously (`publish` node) or a scan finishes, the worker persists a `success` notification with the PR number or findings count.
- **Browser-Independent Delivery**: Because notifications are written to the database by background workers, notifications are never lost if the user navigates away, closes their browser tab, or experiences network interruptions during asynchronous execution.

### GitHub services

- `GitHubAuthService`: state, PKCE, encrypted OAuth, hashed sessions, CSRF, refresh.
- `GitHubApiClient`: REST calls, App JWT, private-key parsing, permission queries, PR operations.
- `GitHubProvider`: managed paths, exact clone, diff/hash/status, commit/push/PR, cleanup.
- `SourceControlProvider` and `PullRequestProvider`: interfaces that keep orchestration testable.

### Memory services

- `ConversationMemoryService`: durable message conversion, complete-turn grouping, budgeted history.
- `RepositoryMemoryService`: renders matching approved memories into a prompt section.
- `MemoryRedactor`: secret patterns and character caps.
- `SecurityConceptCatalog`: deterministic security categories, aliases, frameworks, and search text.
- `FindingFingerprint`: normalized SHA-256 finding identity.

### Skills

`SkillManagerService` scans `classpath*:skills/**/SKILL.md` (packaged from `src/main/resources/skills/`) using Spring's `ResourcePatternResolver`, parses frontmatter-separated instructions, validates lowercase/digit/hyphen skill names, and rediscovers on lookup/list requests, with configurable patterns and filesystem fallback support.

### Observability

`AopLoggingConfig` applies a CGLIB method interceptor to services and controllers. It logs method identity, argument count, return type, and exception class—not argument values.
Also includes token usage tracking, persisting `token_usage` metrics via PostgreSQL and tracking operations through Micrometer counters (`ai.tokens.consumed`, `findings.resolved`).

## Graph orchestration (LangGraph4j)

The backend now uses `langgraph4j` to orchestrate agents and workflows:
- `RemediationGraph`: Core agent logic using a `StateGraph` to loop through LLM calls, tool execution, and stuck detection.
- `RemediationWorkflowGraph`: Outer state machine wrapping the remediation graph with `clone_workspace`, `approval_ready` (which now automatically publishes), `publish`, and `reject` nodes.
- `GitHubWebhookController`: Handles asynchronous `pull_request` webhook payloads, identifying merges and instantly updating the grouped vulnerability findings.
- `MultiAgentRemediationGraph`: A 3-agent orchestration graph (Triage, Patch, Verification) with retry edges, subsuming the single-agent `RemediationGraph`.
- `AuditWorkflowGraph`: Unified end-to-end graph orchestrating scan, chat, remediation, and publication workflows into a single timeline.
- `DatabaseCheckpointSaver`: Connects LangGraph4j's state-saving mechanisms natively to PostgreSQL, enabling durable suspend/resume operations. Accurately fulfills `release(config)` and `tag(config)` by providing ordered checkpoints with fallback protection, while compiled graphs utilize `.releaseThread(false)` to prevent premature checkpoint disposal or empty tag exceptions.
- `WorkflowState`, `RemediationState`, & `MultiAgentState`: Custom state objects to hold parameters during graph execution and multi-agent handoffs.

## Domain states

### Finding states

`DETECTED`, `ANALYZING`, `GENERATING_FIX`, `VERIFYING`, `PATCH_FAILED`, `AWAITING_APPROVAL` (transient), `PR_OPEN`, `FIXED`, `IGNORED`.

Not every enum value is currently assigned directly by the managed coordinator; some exist for fine-grained agent/report compatibility.

### Run statuses

`ACTIVE`, `AWAITING_APPROVAL`, `PUBLISHING`, `PUBLISH_FAILED`, `PR_OPEN`, `PR_MERGED`, `PR_CLOSED`, `APPROVED`, `REJECTED`, `FAILED`, `INTERRUPTED`, `CONFLICTED`, `DISCARDED`.

### Run phases

Planning, workspace preparation, context, patching, verifying, approval, committing, pushing, PR creation/tracking, and terminal states. Phase is the operational checkpoint; status is the broader recoverability/lifecycle state.

## Error and cleanup behavior

- Scan failures emit a `status` event and clean the scan workspace.
- Remediation failure persists a failed/conflicted run when possible, updates the finding, cleans the workspace, and emits status.
- Unverified completion cleans the workspace and transitions to a failed state.
- In `ApprovalReadyNode`, if the workspace changed files list is empty, the node distinguishes explicit false-positive assertions from remediation failures/aborts. Only explicit false-positive conclusions transition the finding to `IGNORED`; agent timeouts, loop exhaustion, or failed fix attempts transition the finding to `PATCH_FAILED` and mark the run `FAILED`.
- Approved verification autonomously proceeds through `ApprovalReadyNode`, which serializes and uploads a stateless `PatchBundle` (unified diff, changed file paths, SHA-256 hashes, file contents) via `PatchBundleService` to Supabase Storage (`runs/{runId}/patch-bundle.json`) and audit table `run_changes`. When `auditagent.agent.stateless-workspaces: true` and the patch bundle has been persisted successfully, `ApprovalReadyNode` immediately deletes the local cloned workspace (if persistence fails or `PatchBundleService` is unavailable, the local workspace is retained).
- `RemediationWorkflowService.approvalPreview()` and `PublicationNode` (as well as `RemediationWorkflowService.retryPublish()`) handle missing local workspaces transparently via `PatchBundleService`: `approvalPreview()` reconstructs the diff, changed files, and digest directly from `runs/{runId}/patch-bundle.json`, while `PublicationNode` and `retryPublish()` clone the exact `baseSha` into an ephemeral workspace, restore changes, commit, publish to GitHub, and guarantee ephemeral workspace cleanup in a `finally` block.
- `ContainerizedProcessRunner` implements `ManagedProcessRunner` with `@Primary` injection. When `auditagent.agent.sandbox-enabled: true`, untrusted repository builds (`mvn`, `gradle`, `pytest`, `npm`) execute in an ephemeral Docker container with strict CPU (`2.0`), memory (`2g`), dropped capabilities (`CAP_NET_RAW`, `CAP_SYS_ADMIN`), offline network (`--network=none`), and host secret environment variable stripping.
- Grouped file findings are bulk updated to `PR_OPEN` and then `FIXED` by the webhook processor.
- Successful PR creation cleans the local workspace because remote state is durable.
- Publication failure keeps state required for retry.
- Cleanup failure is logged with a redacted message and does not overwrite primary workflow state.

## Legacy code warning

`OrchestratorService` still exposes local-path methods and `ThreadState` compatibility behavior. Current controllers do not route shared requests through it. Treat it as migration/legacy code; do not use it as a pattern for new authorization-sensitive features.
