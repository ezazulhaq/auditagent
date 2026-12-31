# Feature catalog

This catalog connects each feature to its user/business outcome and main implementation. It is intentionally detailed so future changes can identify affected areas.

## Identity and repository access

| Feature | User or business behavior | Implementation |
|---|---|---|
| GitHub OAuth sign-in | Users authenticate with their real GitHub identity. | `AuthController`, `GitHubAuthService`, `GitHubApiClient` |
| Browser-bound OAuth state | A callback from a different browser cannot complete the flow. | Random state, hashed DB state, encrypted PKCE verifier, HttpOnly `AUDITAGENT_OAUTH_STATE` cookie, constant-time comparison |
| PKCE S256 | Stolen authorization codes cannot be exchanged without the verifier. | 64-byte verifier and SHA-256 URL-safe challenge |
| Expiring token refresh | User access can continue without exposing refresh tokens. | `GitHubAuthService.accessToken()` refreshes one minute before expiry |
| Encrypted credentials | OAuth access and refresh tokens are ciphertext at rest. | AES-GCM with random 12-byte IV in `TokenCipher` |
| Opaque server session | Browser uses a cookie; DB stores only its hash. | `AUDITAGENT_SESSION`, SHA-256 session hash, session expiry and last-seen timestamp |
| Timezone-independent auth lifetime | OAuth state and authenticated sessions keep their configured lifetime on UTC and non-UTC servers. | UTC expiry values plus `CURRENT_TIMESTAMP AT TIME ZONE 'UTC'` comparisons in `DatabaseService` |
| CSRF protection | Authenticated cross-site mutation attempts are rejected. | `ApiSecurityFilter`; `X-CSRF-Token` on all protected non-GET/HEAD requests |
| Strict API allowlist | Only OAuth entry/callback, session discovery, preflight, and GitHub webhook bypass session authentication. | `ApiSecurityFilter` |
| Credentialed origin restriction | Browser API calls are accepted only from configured frontend origin. | `CorsConfig` |
| Installed repository discovery | Users see only repositories exposed by their GitHub App installations. | GitHub `/user/installations` and installation repositories APIs |
| Repository read revalidation | Stored repository metadata is not enough; current user access is rechecked. | `userCanRead()` in branch, scan, report, chat, memory operations |
| Branch discovery | Branches are fetched from GitHub after repository selection. | `GET /api/github/repositories/{id}/branches` |
| Permission separation | User token proves user access; installation token performs bot operations. | `GitHubAuthService`, `GitHubApiClient`, `GitHubProvider` |
| Secure cookie auto-enable | HTTPS callback or frontend URLs force Secure cookies. | `GitHubAppConfig.useSecureCookies()` |
| Logout | Session row and cookie are removed. | `POST /api/auth/logout` |

## User LLM credentials and inference configuration (BYOK)

| Feature | User or business behavior | Implementation |
|---|---|---|
| User-provided LLM credentials (BYOK) | Each authenticated user supplies their own API key and selects their model, preventing centralized key exhaustion and supporting custom LLM endpoints. | `UserLlmConfigService`, `UserLlmConfigController`, `user_llm_configs` |
| Multi-provider OpenAI-compatible presets | Users can choose from curated provider presets (OpenRouter, OpenAI, Groq, DeepSeek, Ollama / LocalAI, or custom OpenAI-compatible endpoints) with pre-filled base URLs and model quick-picks. | `LlmConfigForm.jsx`, `PROVIDER_PRESETS` |
| OpenRouter default provider | OpenRouter is the default provider, giving users access to frontier models (GPT-4o, Claude Sonnet 5.5, Gemini 2.5 Flash, GLM 5.3 Flash, DeepSeek Chat) alongside custom OpenAI-compatible endpoints. | `LlmProperties`, `UserLlmConfig`, `LlmConfigForm.jsx` |
| SystemOne (TypeSafe Jev) decision engine setup | Users can customize their SystemOne decision engine configuration in their profile: toggle Jev on/off, customize model ID (`typesafe/jev-1.14`), inherit primary credentials or override with a custom base URL and API key. | `UserLlmConfig`, `UserLlmConfigRequest`, `UserLlmConfigDto`, `LlmConfigForm.jsx` |
| SystemOne live connection test | Users can test their SystemOne / Jev endpoint and credentials independently with an ephemeral health test before saving. | `POST /api/user/llm-config/test-jev`, `UserLlmConfigService.testJevConfig()`, `TestJevConnectionRequest` |
| Live connection testing | Users can test their API key, endpoint, and model connectivity in real time before persisting credentials. | `POST /api/user/llm-config/test`, `UserLlmConfigService.testConnection()`, LangChain4j ephemeral ping |
| Mandatory onboarding gate | First-time authenticated users without saved LLM credentials are automatically presented with an unclosable onboarding dialog before accessing AI features. | `LlmOnboardingModal.jsx`, `GET /api/auth/session` (`llmConfigured`, `userKeysRequired`), `App.jsx` |
| User Profile & LLM Settings modal | Users can view their masked API key, update credentials, change models, or switch between OpenRouter and OpenAI-compatible providers at any time. | `UserProfileModal.jsx`, `LlmConfigForm.jsx`, `AppHeader.jsx` user dropdown |
| AES-GCM credential encryption | User API keys and optional SystemOne API keys are stored encrypted at rest using AES-GCM authenticated encryption and never returned unmasked to the frontend or written to logs. | `TokenCipher`, `user_llm_configs.api_key_ciphertext`, `user_llm_configs.jev_api_key_ciphertext`, `UserLlmConfigDto` masking |
| User-scoped dynamic client caching | Caches ephemeral `ChatModel` instances per user, automatically evicting and recreating instances upon configuration updates or session termination, and provides user-scoped Jev routing credentials. | `UserLlmClientFactory`, concurrent cache |
| Strict key requirement enforcement | When `auditagent.llm.user-keys-required` is active, chat and multi-agent remediation attempts without configured credentials fail fast with structured 422 error codes and prompt the user to configure keys. | `UserLlmConfigurationException`, `ApiExceptionHandler`, `RemediationWorkflowService`, `LlmService` |
| LLM error classification & recovery | Classifies upstream LLM errors (404 model not found, 401 unauthorized, 402 quota exceeded, 429 rate limit, 400 context window, connection refused), strips Java exception prefixes, extracts clean JSON provider messages, and triggers automatic Profile Settings prompt when user action is required. | `LlmErrorClassifier`, `RemediationWorkflowService`, `LlmService`, `useRemediationController.js` |

## Scanning and findings

| Feature | Behavior | Implementation |
|---|---|---|
| Pinned-commit scan | A report identifies the exact branch commit scanned. | `branchHead()`, `cloneAtCommit()`, `ScanSnapshot` |
| Manual ZIP upload scan | Users can upload a project in `.zip` format (up to 50MB) to scan source code and generate findings without requiring a GitHub repository. | `POST /api/scan/upload`, `ProjectUploadController`, `ProjectUploadService` |
| Safe ZIP extraction sandbox | Enforces ZipSlip prevention, limits uncompressed extraction to 250MB (max 10,000 files), excludes dependency/build folders (`node_modules`, `.git`, `vendor`, `target`, `dist`), and immediately removes temporary files from disk after scanning. | `ZipArchiveExtractor`, `ProjectUploadService` |
| Upload report restore and export | Persists upload reports with key `upload:<uploadId>` in DuckDB/PostgreSQL, scoped to the authenticated user, supporting PDF and Markdown export. | `GET /api/reports/upload`, `GET /api/reports/upload/export`, `UploadedProject` |
| Scan history clearing | Users can delete all scan reports, snapshots, stats, and vulnerabilities for a selected repository branch. | `DELETE /api/reports/history`, `DatabaseService`, `DashboardView` |
| Isolated scan clone | Scanner never operates on a browser-supplied local directory. | unique `scan-<UUID>` workspace |
| Polymorphic Scanner Strategy | Scanners implement `SecurityScanner` and are dynamically resolved by engine name (`semgrep`, etc.) via `ScannerRegistry` (OCP/DIP). | `SecurityScanner`, `ScannerRegistry`, `SemgrepSecurityScanner` |
| Commit-aware cache | Report is reused only if stored base SHA equals current branch SHA and force rescan is false. | `ScanOrchestratorService.scan()` |
| Force rescan | User can bypass an otherwise valid cache. | `ScanRequest.forceRescan`, UI checkbox |
| Language detection | File extensions choose relevant rule directories. | Java/Kotlin, Python, JavaScript/JSX, TypeScript/TSX, HTML/HTM |
| Scan exclusions | Generated, dependency, IDE, lock, static-output, template, and test paths are excluded. | `ScannerService.runSemgrep()` |
| Bundled rules | Local rules are used without Semgrep metrics or version check. | 666 YAML files: HTML 6, Java 125, JavaScript 173, Python 337, TypeScript 25 |
| Fallback rule selection | All rule directories are used when no supported language is detected. | `getRuleConfigs()` |
| Progress streaming | UI receives init, language, rule, scan, parse, and periodic Semgrep liveness updates. | SSE from a virtual thread |
| Deadlock-safe scanner I/O | Semgrep stdout and stderr are drained concurrently; diagnostic stderr retains only its final 64 KiB. | `ManagedProcessRunner` |
| Windows RPC-compatible isolation | Each Semgrep run receives one random, short, private directory directly under the JVM OS-temp root; it is removed after the process tree stops. This avoids native Windows RPC `socketpair` failures caused by deeply nested temp paths. | `ManagedProcessRunner`, `ManagedProcessEnvironment` |
| Scan deadline and cleanup | A scan defaults to a 15-minute deadline; timeout/interruption and non-zero root exits terminate observed Semgrep descendants before workspace cleanup. | `ScannerConfig`, `ManagedProcessRunner` |
| Semgrep exit handling & auto-fallback | Exit 0 and 1 are accepted; rule directories without YAML rules fall back to auto; other exits, empty output, and invalid JSON extract stdout/stderr error diagnostics and fail terminally without persisting empty reports. | `ScannerService.runSemgrep()`, `ScannerService.getRuleConfigs()` |
| Finding parsing | Rule, path, line, snippet, description, severity, language, and fingerprint are mapped. | Semgrep JSON `results` |
| Severity mapping | Semgrep ERROR→HIGH, WARNING→MEDIUM, INFO→LOW; otherwise MEDIUM. | `ScannerService` |
| Context fallback | When Semgrep omits usable lines, four source lines from the finding are read. | `readContextFromFile()` |
| Stable finding identity | Matching rescans reuse ID, status, and proposed fix. | SHA-256 rule/path/code fingerprint and DB upsert |
| Scan metrics | Files, lines, duration, project, scanner, and timestamps are persisted. | `ScanMetadata` |
| Enterprise PDF report | Management-ready title, confidentiality label, repository/commit context, executive summary, severity metrics, scope, paginated finding details, code previews, and page labels are generated in memory from the persisted scan via `PdfReportExporter`. | `ReporterService.generatePdf()`, `PdfReportExporter`, `PdfReportRenderer`, Apache PDFBox |
| Markdown report | Portable full-detail summary and finding evidence are generated for engineering review and download via `MarkdownReportExporter`. | `ReporterService.generateMarkdown()`, `MarkdownReportExporter` |
| Segregated Agent Tools | Constrained model tools decomposed into role interfaces: `WorkspaceInspector`, `WorkspacePatcher`, `WorkspaceBuildVerifier`, and `WorkspaceRescanner` (ISP/SRP). | `AgentToolService`, `WorkspaceInspector`, `WorkspacePatcher`, `WorkspaceBuildVerifier`, `WorkspaceRescanner` |
| Legacy HTML compatibility | Standalone HTML continues to be persisted and returned in legacy payload fields so cached/older consumers are not broken, but the current UI does not render or download it. | `ReporterService.generateHtml()`, `html_report` compatibility field |
| Report restore | Latest repository/branch report loads on selection or reload. | `/api/reports`, frontend restore effect |
| Dual-format report export | Authenticated users can download the latest authorized report as PDF or Markdown with a safe repository/branch filename. | `GET /api/reports/export`, `ReportArtifact`, `auditApi.reportArtifact()` |
| PDF report viewing | The UI fetches the PDF as a protected Blob, embeds it for viewing, offers open/download actions, and revokes temporary object URLs on cleanup. | `ReportView` |
| Pre-flight finding triage (TypeSafe Jev) | Automatically evaluates Semgrep findings immediately post-scan using Jev non-autoregressive decision model (`POST /api/v1/systemone`) to detect false positives, test mocks, and low-confidence detections, safeguarding token expenditure. | `FindingTriageService`, `JevClient`, `Vulnerability.triageActionable`, `ScanOrchestratorService`, `OrchestratorService`, `ProjectUploadService` |
| Likely false positive safeguards | Findings classified as false positives display an amber `Likely FP` badge in the UI and are excluded from bulk remediation select-all by default while preserving manual individual remediation. | `FindingsView.jsx`, `FindingDrawer.jsx`, `VulnerabilityEntity` |

## User interface

| Feature | Behavior | Implementation |
|---|---|---|
| Authentication gate | Unauthenticated users see an enterprise access page with configuration status, protected-access guidance, and the no-write-before-approval promise; on mobile viewports, the sign-in panel appears directly below the compact brand header above the fold ahead of product capabilities. | `LoginPage` |
| Onboarding walkthrough tour | A dynamic onboarding modal guides first-time users through the Dashboard, Findings, Chat, and Remediation workflows. | `OnboardingTour.jsx`, `AppHeader.jsx`, `App.jsx` |
| Repository/branch panel | Selection, permission context, installation guidance, scanner, rescan toggle, wall-clock elapsed time, progress, and errors are grouped. Panel can be collapsed/expanded to maximize workspace area. | `ScanPanel`, `useScanElapsedSeconds`, `App.jsx` state |
| Responsive enterprise layout | Scan rail, workspace tabs, metrics, finding rows, report, full-screen mobile drawer, and bottom-sheet chat adapt from 320px mobile widths through large desktop workspaces, styled with Plus Jakarta Sans and JetBrains Mono typography. | Tailwind classes and `index.css` design primitives |
| Dashboard | Executive metric cards, severity distribution, risk posture, repository context, and scan-execution evidence. | `DashboardView` |
| Dark/light theme toggle | Persistent theme switcher (Sun/Moon) in header supporting Modern Enterprise DevSecOps dark mode and Crisp Studio light mode via semantic CSS tokens (`--surface-*`, `--border-*`, `--text-*`, `--accent-*`). | `useTheme`, `AppHeader`, `index.css` |
| Header version display | Application version sourced directly from `package.json` (e.g., `v2.13.0`) rendered in the user profile menu beside the Sign out action at the rightmost end. | `AppHeader.jsx`, `package.json` |
| Keyboard shortcuts | `Ctrl+K` to search/focus repository, `Ctrl+J` to toggle chat, `Esc` to close drawers/modals, `1/2/3` to switch tabs. Improves power-user navigation. | `useKeyboardShortcuts`, `App.jsx` |
| Scan history timeline | Historical view of finding severities over recent scans for the same repository and branch. | `scan_history_stats`, `DashboardView`, `GET /api/reports/history` |
| Severity-prioritized finding inventory | Stable `HIGH` to `MEDIUM` to `LOW` to `INFO` ordering; multi-term search across finding metadata; count-aware severity and lifecycle-status filters; responsive reset and no-result recovery actions. These view-only controls do not mutate findings or remediation state. | `FindingsView`, `filterFindings()` |
| Bulk action bar on findings | Checkbox selection on findings with bulk "Analyze" action triggering the concurrent batch remediation pipeline, and deferred bulk "Ignore". A floating action bar summarizes selection, renders live batch progress with an inline cancel button during execution, and individual rows show in-place analysis spinners. | `FindingsView`, `App.jsx`, `useRemediationController` |
| Finding drawer | Detailed code, quick-copy finding ID to clipboard, verified PR preview with loading feedback, side-by-side & unified diff viewer, resilient preview retention preventing button state thrashing during background polling, fallback active run association (`GET /api/runs/vulnerability/{vulnId}`) for awaiting approval findings, lifecycle-aware actions, full-screen mobile presentation, initial close focus, and Escape dismissal. | `FindingDrawer`, `DiffViewer`, `CopyButton`, `RemediationDecisionBar` |
| Workspace tabs | Sticky, horizontally scrollable Dashboard, Findings, Audit Report, and Documentation navigation. | `WorkspaceTabs` |
| In-app documentation viewer | Renders project markdown files from `doc/` (or packaged `classpath:doc/*.md` fallback inside JAR/Docker deployments) directly in the frontend using `@tailwindcss/typography`, removing the need to leave the application to read guides. | `DocsMainPanel`, `DocsSidebar`, `DocHandler` |
| Durable chat | Messages, timestamps, unread count, restore, auto-scroll, desktop floating panel, mobile bottom sheet, and Escape dismissal. | `useChatState`, `useMemoryThread`, `ChatWidget` |
| Chat rich rendering | Role-based MessageBubbles with Bot avatars, left-accent system messages, hover timestamps, and CSS entrance animations. | `MessageBubble`, `index.css` |
| Chat code blocks | Syntax-highlighted fenced blocks (`PrismLight` `vscDarkPlus` via shared `SyntaxCode` registering supported languages/aliases with plain monospace fallback) with copy-to-clipboard and language badges. | `CodeBlock`, `SyntaxCode` |
| Chat auto-collapse | Code blocks over 12 lines and prose over 300 chars automatically collapse with a gradient fade and "Read more" toggle. | `CodeBlock`, `CollapsibleText` |
| Chat input upgrades | Auto-growing textarea supporting multi-line prompts via Shift+Enter, Enter to send. | `ChatInput` |
| Chat smart scroll | Auto-scrolls to bottom only if user is already near bottom; otherwise shows a bounce-animated "New messages ↓" pill. | `ChatWidget`, `NewMessagesPill` |
| Chat stream cancellation | "Stop" button appears during generation to abort the SSE stream connection. | `ChatInput`, `useChatController` |
| Stale response protection | Old scan and thread requests cannot overwrite a newer selection. | request counters and `AbortController` |
| Last good report preservation | Starting or failing a new scan keeps the prior successful result visible. | `scanReducer` |
| Structured recovery banner | Interrupted and publication-failed runs show appropriate actions. | `ChatWidget` |
| PR link | Open PR is visible in drawer and chat. | restored or streamed publication state |
| Notification center and workflow tracking | Bell icon dropdown in header tracking real-time error and success responses during finding analysis, batch remediation, security scans, and PR publication. Features numeric unread count pill badge (`99+`), explicit read/unread state management (no auto-read on open), segmented filter tabs (`All`, `Unread`, `Alerts`), smart deep-linking to finding drawers and PR URLs, relative timestamps, single-item read on click, and inline "Clear all" confirmation with full backend deletion. Background workers directly persist notifications for terminal failures (e.g. `STALE_BASE`) and milestone successes (PR creation, scan completion) even when the browser is closed, with a 60-second server deduplication window in `UserDataService` preventing redundant entries. | `NotificationDropdown.jsx`, `notificationUtils.js`, `NotificationController`, `UserDataService`, `RemediationWorkflowService`, `ScanOrchestratorService`, `useRemediationController`, `useScanController`, `auditApi` |
| Explicit forget confirmation | Destructive memory actions require browser confirmation. | `window.confirm()` |

## Chat and AI behavior

| Feature | Behavior | Implementation |
|---|---|---|
| Finding-aware chat | Model receives current persisted findings and recent conversation. | `AuditController.chat()`, `LlmService.chat()` |
| Browser findings not trusted | Request contains no findings list; backend loads the report. | `ChatRequest` and report lookup |
| Direct local commands | `scan`, exact `VULN-...`, and `fix VULN-...` work without a model round trip. | `useChatController` |
| Model command tags | Model may request scan or analysis. | `[TRIGGER_SCAN]`, `[TRIGGER_FIX:...]` |
| No chat approval | Tags do not map to publication decisions. | publication exists only in `RunPublicationController` |
| Dual model integration | Spring AI handles chat; LangChain4j handles tool calling. | `ChatModel` and `OpenAiChatModel` |
| Dynamic skill loading | Discovered as classpath resources (`classpath*:skills/**/SKILL.md` under `src/main/resources/skills/`) with filesystem fallback. | `SkillManagerService` |
| Default remediation prompt | Agent remains functional if `patch-engineer` skill is unavailable. | `buildAgenticSystemPrompt()` fallback |
| Repository memory injection | Up to eight matching memories (both approved successes and rejected failures) enrich remediation context via PostgreSQL FTS/BM25 (mirrored from PostgreSQL). | `DatabaseService.searchRepositoryMemories()`, `DatabaseService.searchRejectedMemories()` |
| Knowledge base improvement | System learns from failures by asking user for a rejection reason, storing it, and providing it to the `MEMORY_REVIEW` agent on subsequent runs. Unmerged closed PRs lower confidence scores. | `FindingDrawer.jsx`, `RunPublicationController`, `PullRequestLifecycleService`, `DatabaseService` |
| Self-training global intelligence | Asynchronous failure reflection extracts anti-patterns from failed trajectories, while merged PR diff learning captures positive patterns into cross-repository rule intelligence. | `LlmService.reflectOnFailure()`, `LlmService.summarizeDiffForGlobalPattern()`, `RepositoryMemoryService`, `DatabaseService` |

## LangGraph4j orchestration

| Feature | Behavior | Implementation |
|---|---|---|
| State graph engine | Replaces `while` loops with a node-based state machine for agent execution. | `RemediationGraph` |
| Multi-agent architecture | 17-stage Star Topology (mandatory `PLANNING` + 16 worker stages) orchestrating specialized code review sub-agents via a Supervisor router. Uses run-scoped inner-graph checkpoints (`<threadId>:<runId>`), explicit `InitNode` state resets, structured JSON routing (`SupervisorDecision`), fuzzy enum resilience (`normalizeAgentEnum`), adaptive execution profiles (`FAST_PATH`, `STANDARD_AUDIT`, `DEEP_AUDIT`) with stage pruning, deterministic short-circuit transitions (`evaluateDeterministicNextStage`), parallel read-only analytical review fan-out/fan-in (`PARALLEL_ANALYTICAL` over `CONTROL_FLOW`, `DATA_FLOW`, `SECURITY` on Java 21 virtual threads), dynamic milestone compression (recent 3 hops detailed, older hops single-line `[Compressed]`), deterministic patch-before-completion guards, internal `ROOT_CAUSE` patch nudging, and decoupled supervisor hop budgets (`max-supervisor-hops: 25`) from per-stage retry limits (`max-stage-retries: 3`). | `MultiAgentRemediationGraph`, `RemediationWorkflowGraph`, `RemediationProfile`, `InitNode`, `SupervisorNode`, `WorkerAgentGraphFactory`, `RemediationOutcomeClassifier`, `StageMilestone`, `SupervisorDecision` |
| Supervisor routing acceleration (TypeSafe Jev) | Routes stage transitions within the multi-agent review workflow via Jev non-autoregressive multiple-choice queries (`POST /api/v1/systemone`) over profile-pruned stage options in <2s with ~98% token cost reduction, automatically falling back to standard `ChatModel` if Jev times out (3s) or encounters an error. | `SupervisorNode`, `JevClient`, `auditagent.jev.supervisor` |
| Context summarization | When conversation turns are dropped due to context budget limits, an LLM-based summary preserves key context instead of silently discarding it. Tool outputs are aggressively truncated before persistence. | `ConversationMemoryService`, `MemoryConfig.summarizationEnabled` |
| Docker sandbox | Optionally wraps agent shell commands (compile, test, lint) inside an isolated Docker container with no network access, read-only root filesystem, and configurable resource limits. | `AgentToolService.buildDockerCommand()`, `AgentConfig.sandboxEnabled` |
| PostgreSQL checkpoints | Graph state is persisted to PostgreSQL after every step for durability and recovery. | `DatabaseCheckpointSaver` |
| Idempotent tool execution & clean-workspace cache | Prevents duplicate tool calls during graph replays and caches clean-workspace read-only verification outputs (`compile_project`, `run_linter`, `run_static_analysis`) keyed by `toolName:repoPath:workspaceRevision`, invalidating immediately on `apply_patch` or `rollback_file`. | `ToolExecutionNode` (`auditagent.agent.tool-cache-enabled`) |
| Human-in-the-loop workflow pause | Graph execution pauses before decision evaluation (via `interruptBefore("process_decision")`), checkpoints state in PostgreSQL, and waits for explicit user decision (`APPROVE_AND_CREATE_PR` or `REJECT`) before routing to `publish` or `reject`. | `CompileConfig.interruptBefore("process_decision")`, `RemediationWorkflowGraph`, `RemediationWorkflowService.decide()` |
| Workflow automation | End-to-end orchestration of workspace clone, agent remediation loop, verification, approval gate, PR creation, and webhook status reconciliation. | `RemediationWorkflowGraph`, `RemediationWorkflowService` |
| Unified audit workflow | Scan, chat, and remediation are orchestrated under a single unified graph timeline. | `AuditWorkflowGraph` |
| Graph visualization | Real-time graph execution timeline with node-level progress and tool details. | `GraphTimeline.jsx`, `graph_step` SSE events |
| Token streaming | Real-time chat token streaming via SSE to improve UX. | `ChatNode`, `ChatWidget.jsx` |
| Batch remediation pipeline | Analyzes multiple vulnerabilities concurrently via a dedicated bounded-concurrency worker pool (`auditagent.agent.batch-concurrency`, default 2) on virtual threads. Each vulnerability receives an isolated Git workspace, independent run, PostgreSQL checkpoints, and separate verified PR preview up to `AWAITING_APPROVAL`. Failures are isolated, and the SSE stream multiplexes batch progress and item events. | `POST /api/analyze/batch`, `RemediationWorkflowService.analyzeBatch()`, `BatchAnalyzeRequest`, `useRemediationController` |

## Agent tools and verification

| Feature | Behavior | Implementation |
|---|---|---|
| Read file | Reads numbered lines; full reads are capped by configuration. | `read_file` |
| Search codebase | Literal substring search, optional simple glob, 30-result cap. | `search_codebase` |
| Apply exact patch | Requires one unique exact match and creates a backup first. | `apply_patch` |
| Compile | Maven `compile -q` with contained local repository, or Gradle `compileJava`. | `compile_project` |
| Target rescan | Runs all bundled rules on the selected file. | `rescan_file` |
| Tests | Maven all/specific tests or Gradle tests. | `run_tests` |
| Rollback | Restores latest timestamped file backup. | `rollback_file` |
| Secure file resolution | Rejects traversal, symlink components, non-real repository roots, and excluded search directories. | `AgentToolService`, `FilePatchService` |
| Process isolation hygiene | Removes credentials and injection variables; relocates home, temp, caches. | `ManagedProcessEnvironment` |
| Process and rule timeouts | Compilation, tests, model calls, and individual Semgrep rules have configurable limits. | `AgentConfig`, `ScannerConfig` |
| Output caps | Tool output, UI previews, durable messages, and approval diff are bounded. | agent, memory, and remediation services |
| Iteration budget | Agent has 15 rounds by default and prompt guidance for context/patch/verification phases. | `AgentConfig.maxIterations` |
| Repetition nudge | Repeating a tool four times prompts a change in approach. | `injectStuckNudgeIfNeeded()` |
| Late-patch nudge | Past two-thirds of the budget without a patch, the model is told to prioritize a fix. | same |
| Empty-response cap | Three consecutive empty model responses abort by default. | `maxConsecutiveEmptyResponses` |
| Timeout recovery | Timed-out calls add a concise retry instruction. | `CompletableFuture.get()` |
| Durable tool idempotency | Completed mutating calls with the same run/tool/arguments hash are not repeated. | `agent_steps` unique key |
| Verification gate | Final response is blocked until patch, build, target rescan, and tests satisfy policy. | `LlmService.runAgentLoop()` |
| Skip semantics | Unsupported Maven/Gradle build or tests count as explicit `SKIPPED` evidence. | tool prefixes and verification persistence |
| Run-change hashes | Before/after hashes and backup path are recorded. | `run_changes` |
| Structured trajectory | Tool, error, timeout, nudge, and final actions are tracked and logged. | trajectory list |

## Pull request publication, human-in-the-loop approval, and webhooks

| Automated webhook sync | GitHub App webhooks track PR state (`merged`, `closed`) and auto-update grouped finding statuses (e.g., instantly marking all file findings as `FIXED`). | `GitHubWebhookController` |
| GitHub Issue webhook triage & remediation | Receives signed GitHub App issue and issue comment webhooks (`opened`, `reopened`, `labeled`, `created`, `closed`), matches reported vulnerabilities via two-tier extraction (explicit VULN-ID or LLM semantic matching), autonomously executes remediation, opens fix PRs with `Fixes #<issueNumber>`, persists state in `tracked_issues`, and posts verification and progress updates back to the issue thread. | `IssueLifecycleService` |
| Tracked GitHub Issues Dashboard & Tab | Main panel tab beside Findings listing all tagged/triggered GitHub issues with live remediation status, linked finding badges, PR links, and search/filtering. | `IssuesView`, `WorkspaceTabs`, `GitHubRepositoryController` |
| Frontend webhook polling | UI polling seamlessly updates the PR timeline and displays the merged status without requiring a manual page refresh. | `useRemediationController` |
| Pull request preview | Shows exact diff, files, base, planned branch, evidence, and summary. | `ApprovalPreview` |
| PR payload digest | SHA-256 binds run, finding, base, branch, file hashes, and verification map prior to pushing. | canonical sorted map JSON |
| Diff cap | Approval diff is limited to 200,000 characters. | `MAX_DIFF_CHARS` |
| Structured decisions | Only `REJECT` or `APPROVE_AND_CREATE_PR`. | `RunDecisionRequest` |
| Fresh permission checks | User and App writes are revalidated at approval time. | `userCanPush()`, `installationCanPublish()` |
| Stale-base protection | Advanced base branch conflicts before Git writes. | current head vs `baseSha` |
| Workspace tamper protection | Changed hashes or dirty post-commit workspace conflict. | `changedFileHashes()`, `workspaceHead()` |
| Deterministic branch | Finding ID plus first eight run characters. | `branchName()` |
| Traceable bot commit | Bot author, run trailer, and approving login. | `GitHubProvider.publish()` |
| Idempotent publication | Existing approved commit or existing matching PR is reused. | commit trailer and PR search |
| Publication checkpoints | Commit, push, and PR progress are saved independently. | `PublicationCheckpoint`, `run_publications` |
| Retry publication | Approved failures resume without a second approval or duplicate commit. | `/retry-publish` |
| PR merge tracking | Signed webhook or restore reconciliation changes final status. | webhook and `getState()` |
| Positive-memory gate | Only merged PR creates approved memory. | `handlePullRequestEvent()` |
| Workspace cleanup schedule | Stale JGit workspaces from terminal runs are cleaned up hourly to prevent disk exhaustion. | `cleanupStaleWorkspaces()` |
| Co-located finding auto-marking | On PR merge, all findings in the patched file are marked FIXED, which may over-mark findings not explicitly addressed. | `handlePullRequestEvent()` |
| PR reconciliation polling & manual refresh | Frontend polls PR_OPEN status every 5 seconds and provides manual refresh in FindingsView to reconcile async webhook updates, synchronizing in-flight runs to FIXED and updating drawer and badge states without navigating away, while strictly preserving drawer visibility so closed drawers are never re-opened by polling intervals and loaded verified diff previews for active runs are preserved rather than reset. | `useRemediationController.js`, `FindingsView.jsx`, `FindingDrawer.jsx` |

## Persistence, memory, and recovery

| Feature | Behavior | Implementation |
|---|---|---|
| Transactional schema migration | Existing data is preserved while tables/columns and compatibility changes are applied. | schema version 3 |
| Pre-memory backup | Existing file DB receives one `.pre-memory-v1.bak` copy. | startup migration |
| PostgreSQL source of truth | Conversations, runs, evidence, changes, auth, and reports survive process restart. | `DatabaseService` |
| PostgreSQL-compatible GitHub persistence | Login, authorization refresh, repository discovery, and publication checkpoints update without binder or indexed-column errors. | Workflow upserts reuse `EXCLUDED.updated_at`; publication checkpoints use transactional update-then-insert |
| Stable thread identity | One user/repository/branch thread, plus optional user general thread. | unique client/repo index; server user ID used as client key |
| Owner checks | Thread and run access require the authenticated user. | controller and remediation checks |
| Message ordering | Per-thread monotonically increasing sequence. | transaction and unique index |
| Complete tool turns | Tool requests remain paired with their tool results during context compaction. | `ConversationMemoryService` |
| 12,000-token context | First two turns and newest complete turns are selected within budget. | approximate character/4 estimate |
| Secret redaction | AWS keys, bearer tokens, common assignments, and private keys are masked. | `MemoryRedactor` |
| Detail retention | Messages/tool detail expire after 30 days by default; durable outcomes remain. | hourly scheduled cleanup |
| Restart interruption | `ACTIVE` and `PUBLISHING` become `INTERRUPTED` at startup. | `markActiveRunsInterrupted()` |
| Safe resume | Applied after-hashes must match before model work resumes. | `RemediationWorkflowService.resume()` |
| Structured retrieval fallback | Metadata ranking remains when PostgreSQL FTS is unavailable. | `searchRepositoryMemories()` |
| Lexical FTS | Native PostgreSQL text search (`tsvector`/`tsquery`), English stopwords, lowercasing, and ranking. | PostgreSQL FTS |
| Deterministic ranking | Fingerprint, rule, category/type, BM25, language/framework/file, confidence, use, recency. | weighted score |
| Retrieval health | Frontend thread restore receives `ftsAvailable`. | memory response |
| Forget scopes | Conversation/run detail and approved repository memory are separate operations. | memory DELETE endpoints |
| DDD Aggregate Roots & Cascading | Domain-Driven Design aggregate roots (`MemoryThread`, `AgentRun`, `AppUser`, `ManagedRepository`) manage lifecycle with JPA mappings and dual cascading (JPA `CascadeType.ALL` + Hibernate `@OnDelete` for PostgreSQL native `ON DELETE CASCADE`). | JPA entity mappings, `entity/` package |
| Modular Domain Data Services | Persistence partitioned into four focused domain data services (`ConversationDataService`, `RemediationDataService`, `UserDataService`, `ScanDataService`) behind the `DatabaseService` unified facade. | `com.cb.auditagent.service.data.*`, `DatabaseService` |
| Startup Pre-flight Orphan Cleanup & Schema Migration | Applies idempotent DDL migrations (adding missing entity columns like `jev_*` and `triage_*`) and deletes legacy orphaned child records across messages, runs, steps, and checkpoints prior to Hibernate initialization. | `DatabasePreflightCleanup` |
| Search Vector Generated Column & GIN Indexing | Pre-computed `search_vector tsvector GENERATED ALWAYS AS ... STORED` on `repository_memories` with PostgreSQL GIN index `idx_repo_memories_search_vector`, enabling sub-millisecond lexical FTS without dynamic table scans. | `PostgresSchemaMigrationService`, `PostgresKnowledgeBaseService` |
| Native PostgreSQL Batch Finding Upserts | Ingests scan findings in chunked batches (default 100) via `JdbcTemplate.batchUpdate` with PostgreSQL `ON CONFLICT (id) DO UPDATE SET ...` and H2 compatibility, eliminating N+1 sequential query overhead while pruning stale or resolved findings not detected in subsequent scans. | `ScanDataService`, `ScanDataServiceBatchUpsertTest` |
| Relational JSON Bloat Elimination | Deprecates duplicated `reports.findings_json` column (stored as `null`); scan reports load findings transparently and lazily from normalized `vulnerabilities` table with legacy fallback. | `ScanDataService.saveReport`, `ScanDataService.mapToReport` |

## Observability and compatibility

| Feature | Behavior | Implementation |
|---|---|---|
| Method lifecycle logs | Controller/service calls log class, method, argument count, return type, and exception class without values. | AOP CGLIB interceptor |
| Redacted public errors | Common API exceptions return capped, redacted messages. | `ApiExceptionHandler` |
| Token usage tracking | Tracks AI token consumption aggregated by repository full name, model, and call count via Micrometer and PostgreSQL with a user-level observability dashboard view. | `MeterRegistry`, `token_usage` table, `TokenUsageLayout` |
| Java virtual threads | Long scans, runs, output readers, and background index work avoid platform-thread blocking. | `Thread.startVirtualThread()` |
| Reactive streams | Long workflows return SSE through Reactor `Flux`. | WebFlux and unicast sinks |
| Jackson compatibility bridge | Jackson 2 mapper is supplied for libraries while Spring Boot 4 defaults differ. | `Jackson2Config` |
| Frontend SSE protocol | CRLF/LF, comments, chunking, multiline data, and EOF frames are supported. | `readJsonSse()` |
| Environment-specific Spring profiles | Local, development, and production settings can be separated without committing credentials. | base `application.yaml`, tracked `application-example.yaml`, ignored `application-{local,dev,prod}.yaml` files |
| Dev Container configuration | Standardized development container configured with Java 21, Node.js 24, and Python 3.12. | `.devcontainer/devcontainer.json` |
| Docker Compose orchestration | Containerized application deployment connecting to external PostgreSQL databases, with optional frontend dev server and sandbox image builder. | `docker-compose.yml`, `.env.example`, `.dockerignore` |
| Containerized built-in toolchain | Production container equipped with all auditing and remediation tools: Java 21 JDK, Semgrep CLI, Maven, Gradle, Python 3, and Git. | `Dockerfile`, `Dockerfile.sandbox`, `frontend/Dockerfile.dev` |

## Developer and workspace skills

| Feature | Behavior | Implementation |
|---|---|---|
| Documentation navigation skill | Fast search, symbol cross-referencing, invariant validation, and context retrieval across the `doc/` suite (@doc). | `.agents/skills/doc-navigator/SKILL.md`, `scripts/doc-search.sh`, `references/topic-map.md` |
| Git feature workflow | Automated branch isolation, logical grouped commits, push approvals, PR verification, mandatory version parity across pom.xml and package.json, release note generation, and GitHub release publication. | `.agents/skills/git-feature-workflow/SKILL.md` |
| Mandatory Step 0 Pre-Flight Reflex | Requires verifying active branch with `git branch --show-current` before modifying any files, stopping and isolating dedicated feature branches off `dev` immediately if on protected branches (`dev`, `master`, `main`). | `.agents/skills/git-feature-workflow/SKILL.md`, `.agents/rules/git-commit-policy.md`, `AGENTS.md` |
| Automated branch & documentation pre-commit guardrail | Git hook that hard-blocks direct commits to protected branches (`dev`, `master`, `main`) and requires staged documentation updates under `doc/` when implementation/configuration files are modified. | `.githooks/pre-commit`, `scripts/install-git-hooks.sh`, `scripts/install-git-hooks.ps1` |
| Git commit and push approval policy | Prohibits autonomous commits or pushes; requires presenting diffs and test verification to the user and obtaining explicit confirmation prior to `git commit` and `git push`. | `.agents/rules/git-commit-policy.md`, `AGENTS.md` |
| Systematic debugging | Root-cause tracing, test polluter isolation, and condition-based waiting before proposing fixes. | `.agents/skills/systematic-debugging/SKILL.md` |
| Frontend design | Distinctive UI design, token styling, typography, and layout rules avoiding generic AI templates. | `.agents/skills/frontend-design/SKILL.md` |
| Frontend Context Architecture & SOLID Decomposition | Granular domain providers (`ApiContext`, `AuthContext`, `WorkspaceContext`, `ModalContext`, `AuditContext`) assembled in `AppProviders.jsx`, declarative Workspace Tab Registry (`workspaceTabs.jsx`) and centralized Modal Manager (`ModalManager.jsx`) satisfying OCP, and single-responsibility sub-components (`RepoBranchSelector`, `UploadDropzone`, `ScanProgressTracker`, `FindingsToolbar`, `FindingRow`, `FileGroup`, `BulkActionBar`, `useFindingsFilter`, `RemediationTimeline`, `ApprovalPackageViewer`, `RemediationDecisionBar`, `useLlmConfigForm`, `ProviderSelector`, `SystemOneSettings`) eliminating god-component anti-patterns, monolithic files, and deep prop drilling. | `src/context/`, `src/features/navigation/`, `src/components/ModalManager.jsx`, `frontend/src/test/test-utils.jsx` |
| Vercel ui-sdk Primitives & Agent-Readiness | Modernized interactive UI primitives powered by `@ui-sdk/react` and `@ui-sdk/core` (`CustomSelect` via `select` with lazy option mounting and `React.memo`, `Modal` via `dialog`, `ConfirmDialog` via `alert-dialog`, `WorkspaceTabs` via `tabs`, rescan toggle via `switch`), token theme mapping binding `--ui-*` tokens to DevSecOps dark variables with lightweight `@layer ui-sdk` behavioral containment eliminating `:has()` style invalidations, full WAI-ARIA and keyboard navigation compliance, scan timer isolation in `RepoBranchSelector`, and AI agent control bridge with WebMCP registration (`createAgent`, `registerTools`, `data-agent-confirm`). | `frontend/src/utils/agentBridge.js`, `frontend/src/components/CustomSelect.jsx`, `frontend/src/components/Modal.jsx`, `frontend/src/components/ConfirmDialog.jsx`, `frontend/src/features/report/WorkspaceTabs.jsx`, `frontend/src/features/scan/components/RepoBranchSelector.jsx` |
| Frontend interaction responsiveness, loading & contrast | Sub-16ms click response and reduced initial login payload via shared `PrismLight` wrapper (`SyntaxCode.jsx`) with `requestAnimationFrame` tokenization in `VulnerableCodeViewer`, `React.lazy()` code splitting across `App.jsx`/`ModalManager.jsx`/`ChatWidget.jsx`, deterministic `manualChunks(id)` splitting, non-blocking Google Fonts preload/swap, single PWA manifest, dynamic `theme-color` sync in `useTheme`, light-mode `.text-amber-100` `#92400e` contrast override, scan timer isolation in `ScanPanel`, `React.memo` memoization, CSS layout containment (`content-visibility: auto`), and `startTransition` click scheduling. | `frontend/src/components/SyntaxCode.jsx`, `frontend/src/App.jsx`, `frontend/src/components/ModalManager.jsx`, `frontend/src/features/chat/ChatWidget.jsx`, `frontend/src/features/remediation/FindingDrawer.jsx`, `frontend/src/features/scan/ScanPanel.jsx`, `frontend/src/features/findings/FindingsView.jsx`, `frontend/src/utils/useTheme.js`, `frontend/vite.config.js`, `frontend/index.html`, `frontend/src/index.css` |
| PR target and merge policy | Enforces that any Pull Request must strictly target and be merged into `dev` only (`--base dev`). | `.agents/rules/pr-merge-policy.md`, `AGENTS.md` |

## Scalability, task queuing, and distributed persistence roadmap

| Feature | Behavior | Implementation |
|---|---|---|
| RabbitMQ asynchronous task queuing | Scans and fixes return immediate `202 Accepted` with a `jobId`; execution is dispatched to RabbitMQ durable direct exchanges and queues. | `RabbitMqConfig`, `TaskProducerService`, `doc/18-scalability-and-messaging-architecture.md` |
| Queue-backed finding analysis with SSE bridge | `POST /api/analyze` routes finding remediations through RabbitMQ `auditagent.remediation.queue` (priority 10), executed by `RemediationTaskConsumer`, logging every lifecycle step into PostgreSQL `job_event_log` while bridging events back to the client via `EventBroadcastService` SSE replay sinks. Resolves authenticated user identity via `findUserById`, cleans up stale/conflicted workspaces across active lifecycle states, and streams status updates with defensive SSE framing. | `RemediationWorkflowService.enqueueAndStreamAnalysis`, `EventBroadcastService.listenEvents`, `RemediationTaskConsumer`, `AuditController`, `useRemediationController` |
| Worker backpressure & prefetch throttling | Limits concurrent heavy Semgrep scans (`prefetch = 2`) and LangGraph4j loops (`prefetch = 1`) per worker pod to prevent OOM and CPU exhaustion. | `ScanTaskConsumer`, `RemediationTaskConsumer`, RabbitMQ QoS |
| Unified deployment mode (`auditagent.mode`) | Configurable runtime mode (`all`, `web`, `worker`) enabling single-process local dev or decoupled horizontal worker scaling in production. | `application.yaml`, `AUDITAGENT_MODE` |
| Supabase PostgreSQL memory & FTS consolidation | Retires embedded DuckDB; unifies approved memories and global patterns into Supabase PostgreSQL using native `tsvector`, GIN indexes, and `pg_trgm`. | `RepositoryMemoryPostgresRepository`, `RemediationDataService` |
| Supabase Storage artifact offloading | Offloads large unified diffs (>10KB), SARIF JSON dumps, and generated PDF reports from database columns to an S3-compatible Supabase bucket (`auditagent-artifacts`) via reactive Spring `WebClient.Builder` REST client with Bearer auth, timeout handling, and automatic local filesystem fallback. | `SupabaseStorageService`, `SupabaseStorageClientTest` |
| Supabase Realtime multi-pod sync | Replaces node-local Reactor SSE sinks with Change Data Capture on `job_event_log` over WebSockets, synchronizing progress across any number of backend pods. | `JobEventLogEntity`, Supabase Realtime, `auditApi.js` |
| Automatic worker crash recovery & DLQ | Unacknowledged messages on crashed worker pods are automatically re-queued; execution errors throw `AmqpRejectAndDontRequeueException` so poisonous or failing tasks route to `auditagent.dlq` via `auditagent.dlx` without infinite redelivery loops. | `RemediationTaskConsumer`, `ScanTaskConsumer`, RabbitMQ `auditagent.dlx` dead-letter exchange |
| Drawer state recovery & re-analysis | Enables retrying analysis directly from `FindingDrawer` when a previous run failed or vulnerability is `PATCH_FAILED`, and hydrates `FAILED` run state across error and status SSE events so UI timelines never remain trapped in `ACTIVE`. When an `AWAITING_APPROVAL` finding has no active run in local state, falls back to `GET /api/runs/vulnerability/{vulnId}`, rendering a re-analysis path if the previous run was discarded or expired. | `FindingDrawer.jsx`, `useRemediationController.js`, `RunPublicationController.java` |
| Concurrency and real-time stability (Phase 1) | Distributed cross-pod event broadcasting via RabbitMQ `auditagent.events` Fanout exchange to ephemeral web pod queues; fine-grained `ReentrantLock` striping keyed by `userId` (GitHub token refresh) and `repositoryId:branch:fingerprint` (workspace preparation) eliminating carrier-thread pinning; unified scan queue alignment via `enqueueAndStreamScan` targeting `auditagent.scan.queue`; semaphore-bounded finding triage (1–32 concurrency) with exponential backoff retry on HTTP 429; and isolated multi-tenant LangGraph4j checkpoints namespaced by `threadId:runId:stage`. | `RabbitMqConfig`, `EventBroadcastService`, `GitHubAuthService`, `CloneWorkspaceNode`, `ScanOrchestratorService`, `FindingTriageService`, `MultiAgentRemediationGraph`, `doc/19-concurrency-and-realtime-stability-plan.md` |
| Database performance hardening & storage offloading (Phase 2) | Stored `tsvector` generated column on `repository_memories` with PostgreSQL GIN index, refactored `PostgresKnowledgeBaseService` FTS querying with `ts_rank_cd`, native PostgreSQL batch finding upsert via `JdbcTemplate.batchUpdate` with deduplication and status preservation, elimination of relational `reports.findings_json` bloat, and reactive Supabase/S3 REST storage upload and download client with resilient local fallback. (Delivered in v2.8.0). | `PostgresSchemaMigrationService`, `PostgresKnowledgeBaseService`, `ScanDataService`, `SupabaseStorageService`, `doc/19-concurrency-and-realtime-stability-plan.md` |
| AI framework consolidation & pipeline decomposition (Phase 3) | Standardized exclusively on LangChain4j across all AI workflows (eliminating Spring AI dependencies and duplicate model caches); decomposed monolithic `LlmService.java` into focused domain services (`ChatConversationService` for dialogue and tag parsing, `RemediationToolRegistry` for tool specs and execution dispatching, `MemoryReflectionService` for reflection patterns, `LlmTokenAuditService` for token auditing and metrics); unified `UserLlmClientFactory` model caching; and consolidated LLM configuration under `auditagent.llm.*`. (Delivered in v2.9.0). | `ChatConversationService`, `RemediationToolRegistry`, `MemoryReflectionService`, `LlmTokenAuditService`, `UserLlmClientFactory`, `LangChainModelConfig`, `doc/19-concurrency-and-realtime-stability-plan.md` |
| Multi-agent star topology & supervisor hardening (Phase 4) | Hardened 15-stage multi-agent star topology using structured JSON schema routing (`SupervisorDecision`) with `ResponseFormat.JSON`, resilient enum normalization, compact milestone-based context window compression (`StageMilestone`, max 150 tokens per completed stage), and decoupled supervisor routing hop limits (`max-supervisor-hops: 25`) from stage retries (`max-stage-retries: 3`). (Delivered in v2.11.0). | `SupervisorNode`, `WorkerAgentGraphFactory`, `MultiAgentRemediationGraph`, `AgentConfig`, `doc/19-concurrency-and-realtime-stability-plan.md` |
| Workspace storage decoupling & host sandbox hardening (Phase 5) | Stateless workspace reconstruction via remote patch bundles stored in Supabase Storage (`runs/{runId}/patch-bundle.json`) and relational audit records (`run_changes`), enabling worker nodes to discard cloned repositories immediately after `PatchBundle` persistence while `RemediationWorkflowService` reconstructs approval previews (`GET /api/runs/{runId}/approval-preview`), `PublicationNode` reconstructs workspaces at PR publication time, and `retryPublish` reconstructs ephemeral workspaces on retry; plus containerized ephemeral sandbox execution via `ContainerizedProcessRunner` enforcing resource limits (`--memory=2g`, `--cpus=2.0`), network isolation (`--network=none`), privilege escalation prevention (`--security-opt=no-new-privileges`), dropped capabilities (`CAP_NET_RAW`, `CAP_SYS_ADMIN`), and strict host secret stripping. (Delivered in v2.13.0). | `PatchBundle`, `PatchBundleService`, `PublicationNode`, `ApprovalReadyNode`, `RejectNode`, `RemediationWorkflowService`, `ContainerizedProcessRunner`, `AgentToolService`, `AgentConfig`, `doc/19-concurrency-and-realtime-stability-plan.md` |
| Multi-phase scalability, stability, and maintainability roadmap (Phases 1–6) | Comprehensive multi-phase architectural roadmap specifying Phase 1 concurrency/real-time stability (v2.7.0), Phase 2 database & storage hardening (v2.8.0), Phase 3 AI framework consolidation (LangChain4j standardization, SRP service decomposition), Phase 4 multi-agent star topology hardening (structured routing, milestone compression, decoupled iteration budgets), Phase 5 workspace & sandbox decoupling (stateless patch bundles, container sandboxes), and Phase 6 frontend state and protocol unification (domain reducer architecture, entity normalization, repository SSE event stream, polling elimination). | `doc/19-concurrency-and-realtime-stability-plan.md` |
| Independent fresh-context patch verifier (Issue #53) | Adds a `verify_patch` node between `agent_loop` and `approval_ready` in `RemediationWorkflowGraph`. `VerifierPromptBuilder` constructs a strictly isolated prompt containing only the Semgrep finding, unified diff (truncated at `verifierMaxDiffChars`, default `60000`, with explicit prompt and reason notices), and deterministic build/rescan/test results — never remediation-agent reasoning or conversation history. Persists structured `PASS`/`FAIL`/`UNAVAILABLE` verdicts in `verification_results` (`kind = "INDEPENDENT_VERIFIER"`), bypasses empty diffs so false-positive (`IGNORED`) and `NO_CHANGES_GENERATED` (`PATCH_FAILED`) paths stay intact, fails open as `UNAVAILABLE` on LLM errors/timeouts/malformed JSON, retries `agent_loop` up to `verifierMaxRetries` (default `1`) using attempt-scoped checkpoints and clean per-attempt memory (`threadId:runId:attempt-N`) with feedback injected by `InitNode`, surfaces exhausted `FAIL` verdicts to the human reviewer in `ApprovalPackageViewer`, and supports an optional per-user `verifierModelName` in BYOK mode (reusing the user's endpoint and API key, falling back to the user's primary model while ignoring server-only `VERIFIER_MODEL_NAME`) plus `auditagent.llm.openai.verifier-model-name` in system mode. | `VerifierVerdict`, `VerifierPromptBuilder`, `VerifierNode`, `RemediationWorkflowGraph`, `InitNode`, `RemediationState`, `AgentConfig`, `LlmProperties`, `UserLlmConfig`, `UserLlmConfigService`, `UserLlmClientFactory`, `LlmConfigForm.jsx`, `useLlmConfigForm.js`, `ApprovalPackageViewer.jsx`, `VerifierNodeTest`, `UserLlmClientFactoryTest`, `UserLlmConfigServiceTest`, `LlmConfigForm.test.jsx`, `ApprovalPackageViewer.test.jsx` |
