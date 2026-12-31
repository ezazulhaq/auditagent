# Data and persistence

## Overview

AuditAgent uses PostgreSQL, configured by `auditagent.database.path` and defaulting to `jdbc:postgresql://localhost:5432/auditagent`. `DatabaseService` is the sole persistence boundary. Most methods are synchronized to serialize access to the shared database.

## Startup behavior

1. Load PostgreSQL JDBC driver.
2. If a file database already exists and no pre-memory backup exists, copy it to `<db>.pre-memory-v1.bak`.
3. Run schema creation/migration in a transaction.
4. Record schema versions in order. Current schema version is 4; a fresh database records versions 1, 2, 3, and 4.
5. Change runs in `ACTIVE` or `PUBLISHING` to `INTERRUPTED`.
6. Start the FTS index check on a virtual thread when enabled.

Initialization errors are logged. The service currently does not fail application startup explicitly, so health/functional checks are important.

## Tables

### Legacy-compatible scan tables

#### `reports`

Reports and all related scan artifacts (`vulnerabilities`, `scan_snapshots`, `scan_history_stats`) can be manually deleted in bulk per repository and branch using the `DELETE /api/reports/history` endpoint.

| Column        | Meaning                                                                                                          |
|---------------|------------------------------------------------------------------------------------------------------------------|
| `repo_path`   | Primary report key. Format is `github:<repositoryId>:<branch>` for GitHub scans or `upload:<uploadId>` for uploaded ZIP projects. |
| `md_report`   | Generated enterprise Markdown retained as the durable scan representation and for compatibility.                 |
| `html_report` | Generated standalone HTML retained for schema and API compatibility; it is not rendered by the current frontend. |
| `findings`    | Deprecated; set to `NULL` to eliminate relational JSON bloat. Reports load findings transparently from the normalized `vulnerabilities` table, with legacy fallback to this column for historical records. |
| `metadata`    | JSON scan metadata.                                                                                              |

#### `uploaded_projects`

Tracks manual project uploads per authenticated user:

| Column               | Meaning                                                            |
|----------------------|--------------------------------------------------------------------|
| `upload_id`          | Unique UUID primary key identifying the upload.                    |
| `user_id`            | Authenticated user ID owning the upload.                           |
| `project_name`       | Display name of the uploaded project.                              |
| `original_file_name` | Original ZIP archive filename.                                     |
| `report_key`         | Pointer to the `reports` row (`upload:<uploadId>`).                |
| `file_size_bytes`    | Size of the compressed archive in bytes.                           |
| `total_findings`     | Count of vulnerabilities identified.                               |
| `created_at`         | Timestamp of the upload.                                           |

#### `scan_history_stats`

Stores the aggregated finding counts per scan for a repository and branch:

- history ID (primary key);
- repository ID, branch, and base SHA;
- creation timestamp;
- total findings, and high/medium/low/info severity counts.

Used to render the historical trend timeline on the dashboard.

PDF bytes are not stored in PostgreSQL and no schema migration is required for PDF reporting. PDF and downloadable Markdown are generated in memory from the authorized latest report, findings, metadata, repository identity, branch, and scan snapshot base SHA. This avoids duplicate binary storage, binds both exports to the selected snapshot, and ensures an export reflects current persisted finding statuses. The existing stored Markdown/HTML, report key, and scan-snapshot relationship remain unchanged.

#### `vulnerabilities`

| Column                                                                   | Meaning                             |
|--------------------------------------------------------------------------|-------------------------------------|
| `id`                                                                     | Visible `VULN-XXXXXX` identity.     |
| `repo_path`                                                              | Report key.                         |
| `file`, `type`, `description`, `code_context`, `severity`, `line_number` | Finding evidence.                   |
| `status`, `proposed_fix`                                                 | Remediation lifecycle.              |
| `rule_id`, `language`, `finding_fingerprint`                             | Migrated identity/retrieval fields. |
| `triage_actionable`, `triage_confidence`, `triage_classification`         | Pre-flight finding triage assessment from TypeSafe Jev (nullable). |

No secondary fingerprint index is used because of a DuckDB/PostgreSQL update limitation; lookup remains bounded by repository.

### Conversation tables

#### `memory_threads`

One stable row per `client_id` plus `repo_path`. In the current flow, `client_id` is the opaque server user ID, and `repo_path` is the GitHub report key. The historical column name does not make a browser client ID authoritative.

Fields include summary, state, created, updated, and last-accessed timestamps.

#### `memory_messages`

Stores:

- UUID and thread/run references;
- per-thread sequence number;
- role and message type;
- redacted content and content hash;
- estimated tokens;
- tool metadata JSON;
- creation and expiry.

Message types are `SYSTEM`, `TEXT`, `TOOL_REQUEST`, and `TOOL_RESULT` as used by the memory service.

### Graph orchestration tables

#### `graph_checkpoints`

Stores LangGraph4j state snapshots after every node execution.

- `checkpoint_id`: Unique identifier for the checkpoint.
- `run_id`: The remediation run ID (nullable; populated once workspace clone initializes `agent_runs`).
- `thread_id`: The LangGraph4j workflow execution thread ID (e.g., `<threadId>-<vulnId>`).
- `graph_name`: The name of the graph being executed.
- `node_name`: The graph node that produced this state.
- `iteration`: The iteration loop counter.
- `state_json`: The serialized `WorkflowState` or `RemediationState` (redacted).
- `state_hash`: SHA-256 of `state_json` for tamper detection.
- `parent_checkpoint_id`: For resuming interrupted or failed runs.
- `interrupt_reason`: Non-NULL when graph is paused. (Note: Human approval pauses have been replaced with autonomous progression).
- `created_at`: Checkpoint timestamp.
- `expires_at`: Expiration for 30-day TTL.

#### `graph_node_events`

Tracks execution metrics and outcomes for individual graph nodes.

- `event_id`: Unique identifier for the event.
- `run_id`: The remediation run ID.
- `checkpoint_id`: The checkpoint associated with this event.
- `graph_name`: The name of the graph being executed.
- `node_name`: The executed graph node.
- `event_type`: The type of event (e.g., `NODE_START`, `NODE_END`, `TOOL_CALL`).
- `iteration`: The iteration loop counter.
- `duration_ms`: Node execution duration.
- `detail_json`: Event-specific payload (redacted).
- `status`: Node execution status (e.g., `OK`, `ERROR`, `TIMEOUT`).
- `created_at`: Event timestamp.
- `expires_at`: Expiration for 7-day TTL.

#### `subagent_state`

Tracks state handoffs and boundaries for multi-agent delegation (Phase 3+).

- `state_id`: Unique state record identifier.
- `run_id`: The remediation run ID.
- `parent_agent`: Name of the parent delegating agent.
- `child_agent`: Name of the delegated sub-agent.
- `handoff_direction`: The direction of handoff (e.g., `FORWARD`, `RETRY`).
- `context_json`: Serialized sub-agent input context (redacted).
- `result_json`: Serialized sub-agent execution result (redacted).
- `status`: Execution state of the sub-agent.
- `sequence_number`: Ordering of sub-agent transitions.
- `created_at`: Event timestamp.
- `expires_at`: Expiration for 30-day TTL.

### Agent-run tables

#### `token_usage`

Stores LLM token consumption metrics per request, joined with finding and repository context.

* `id` (VARCHAR PK): Random UUID.
* `user_id` (VARCHAR): The authenticated user who initiated the prompt.
* `repo_name` (VARCHAR, nullable): The resolved human-readable repository full name (e.g., `owner/repo`), general conversation label (`General Chat`), or upload project label (`Project Upload`), used for repository-level token aggregation.
* `repo_path` (VARCHAR): The structured repository and branch context (e.g., `github:{repoId}:{branch}`). This is reliably synced from the originating memory thread.
* `vulnerability_id` (VARCHAR, nullable): The finding ID if the usage occurred during remediation.
* `thread_id` (VARCHAR): The originating conversation. Tracks both UI streaming chat tokens and agentic loops.
* `run_id` (VARCHAR, nullable): The agent run ID.
* `model_name` (VARCHAR): Dynamically resolved identifier for the underlying model/provider, populated from `auditagent.llm.openai.model-name` configuration instead of a framework literal.
* `tokens` (INTEGER): Total tokens consumed (prompt + completion). Tracks standard calls and Flux-streamed chat responses.
* `created_at` (TIMESTAMP): Insertion time.

#### `agent_runs`

The durable lifecycle record:

- thread, finding, fingerprint, report/workspace key;
- phase and status;
- iteration, retry, max iteration;
- patch/build/rescan/test booleans;
- checkpoint JSON;
- final summary and safe error;
- create/update/complete timestamps.

Active run lifecycle queries (`getActiveManagedRunIds` and `hasActiveManagedRun`) match all non-terminal runs (`ACTIVE`, `INTERRUPTED`, `AWAITING_APPROVAL`, `CONFLICTED`, `PUBLISHING`, `PUBLISH_FAILED`, `PR_OPEN`) to ensure workspaces and publications from interrupted, conflicted, or awaiting runs are cleaned up and discarded before a new run begins. User lookups via `UserDataService.findUserById` resolve the authenticated user's real GitHub numeric ID, login, and display name for git authorship and reviewer tracking.

#### `agent_steps`

Stores redacted tool actions, arguments, results, duration, status, and idempotency key. `(run_id, idempotency_key)` is unique.

#### `verification_results`

Also stores structured independent patch verifier verdicts using `kind = "INDEPENDENT_VERIFIER"`, `status` (`PASS`, `FAIL`, or `UNAVAILABLE`), and JSON-serialized `VerifierVerdict` payloads in `evidence_redacted`. Because `getVerificationEvidence(runId)` orders ascending by `created_at`, the latest attempt's verdict wins in `ApprovalPreview` while earlier failed attempts stay preserved in history.

Stores kind (`BUILD`, `RESCAN`, `TEST`), status (`PASS`, `FAIL`, `SKIPPED`), redacted evidence, optional exit code, and timestamp.

#### `run_changes`

Stores file, before/after SHA-256, backup path, and change state. Current applied changes use `APPLIED`.

### Approved memory tables

#### `repository_memories`

Stores repository-scoped approved and rejected remediation:

- finding fingerprint, rule, category, type;
- language, framework, file pattern;
- title, summary, root cause, remediation pattern (or rejection reason);
- deterministic search text;
- `search_vector` (`tsvector GENERATED ALWAYS AS (...) STORED` indexed via PostgreSQL GIN index `idx_repo_memories_search_vector` for fast sub-millisecond lexical full-text search with `ts_rank_cd`);
- confidence, source run, approval flag (`TRUE` for merged, `FALSE` for rejected), usage count, timestamps.

The repository/fingerprint pair is unique. Both positive memory (on PR merge) and negative memory (on manual reject) are written here and indexed in FTS. Automatic startup schema migration (`PostgresSchemaMigrationService`) ensures the stored column and GIN index exist when connected to PostgreSQL.

#### `global_remediation_patterns`

Stores cross-repository security intelligence (positive fixes and negative anti-patterns) keyed by Semgrep rule ID:

- `pattern_id` (primary key);
- `rule_id` (not null, unique index `idx_global_pattern_rule`);
- `category`;
- `positive_pattern` (abstract remediation patterns synthesized from merged PR diffs);
- `negative_pattern` (anti-pattern warnings synthesized from failed agent trajectories);
- `confidence`, `source_run_id`, `created_at`, `updated_at`.

Accumulation semantics:
When saving new positive or negative patterns for an existing `rule_id`, patterns accumulate rather than overwrite. Existing and new text are concatenated using a `\n---\n` separator and capped at 4,000 characters via SQL `LEFT()`. Managed through `saveGlobalPatternTx` and queried via `getGlobalPattern`.

#### `memory_fts_state`

Tracks source version, indexed version, last result, and timestamp so full-text rebuilding is explicit and serialized.

### Authentication and GitHub tables

#### `app_users`

Maps stable server UUID to GitHub numeric ID, login, display name, and avatar.

#### `user_llm_configs`

Stores encrypted Bring-Your-Own-Key (BYOK) provider credentials and model choices per authenticated user. Keyed 1:1 with `app_users(id)` with cascading delete (`ON DELETE CASCADE`).

| Column | Type | Meaning |
|---|---|---|
| `user_id` | `VARCHAR(64)` | Primary key, foreign key referencing `app_users(id)`. |
| `provider` | `VARCHAR(32)` | Configured provider identifier (`openrouter` or `openai-compatible`), non-null. |
| `api_key_ciphertext` | `TEXT` | AES-GCM encrypted API key ciphertext generated by `TokenCipher`, non-null. |
| `base_url` | `VARCHAR(512)` | Optional custom API base URL for OpenAI-compatible endpoints. |
| `model_name` | `VARCHAR(128)` | Selected primary model identifier (e.g. `anthropic/claude-3.5-sonnet`), non-null. |
| `supervisor_model_name` | `VARCHAR(128)` | Optional separate model identifier for the multi-agent supervisor. |
| `verifier_model_name` | `VARCHAR(255)` | Optional separate model identifier for the independent fresh-context patch verifier in BYOK mode (reuses user's `base_url` and API key; falls back to `model_name`). |
| `jev_enabled` | `BOOLEAN` | Whether SystemOne (TypeSafe Jev) decision engine is enabled for this user. When null, defaults to system default. |
| `jev_model_name` | `VARCHAR(128)` | Model identifier for SystemOne decision engine (defaults to `typesafe/jev-1.14`). |
| `jev_base_url` | `VARCHAR(512)` | Optional custom endpoint URL for SystemOne / Jev calls. |
| `jev_api_key_ciphertext` | `TEXT` | Optional separate AES-GCM encrypted API key ciphertext for SystemOne / Jev. If null, inherits primary key. |
| `created_at` | `TIMESTAMP` | Record creation timestamp. |
| `updated_at` | `TIMESTAMP` | Record last modification timestamp. |

#### `github_authorizations`

Stores AES-GCM ciphertext for access/refresh tokens and expiry timestamps.

#### `user_sessions`

Stores only session hash, user, CSRF token, and lifetime timestamps.

#### `oauth_states`

Stores only OAuth state hash and encrypted PKCE verifier with a ten-minute expiry.

OAuth-state and user-session expiry values are generated in UTC and stored in PostgreSQL `TIMESTAMP` columns without a
timezone marker. Queries and retention cleanup therefore compare them with
`CURRENT_TIMESTAMP AT TIME ZONE 'UTC'`. Comparing these fields with raw `CURRENT_TIMESTAMP` would reinterpret the
stored value in PostgreSQL's configured timezone and could expire a fresh login immediately on a non-UTC server. This is
a query-semantics rule and requires no schema migration. OAuth access/refresh expiry is likewise generated and
evaluated as UTC `LocalDateTime` values in Java.

#### `managed_repositories`

Stores repository and installation identity, owner/name/full name, clone URL, default branch, privacy, last known permission, and update time. Operations still revalidate current access.

#### `scan_snapshots`

Connects repository/branch to base SHA, report key, temporary workspace path, creator, and time. The scan workspace is later deleted; its path is historical metadata, not a recovery source.

#### `run_publications`

Publication checkpoint saves use a transaction that updates by `run_id` and inserts only when the row does not yet
exist. Schema version 3 removes the optional `(repository_id, pr_number)` secondary index because PostgreSQL (and previously DuckDB) cannot
reliably update `pr_number` while that index exists. Webhook lookup remains correct and repository-bounded through a
table scan, while one durable publication row per run remains protected by the `run_id` primary key.

Stores:

- owner and repository/installation;
- report key and pinned base;
- remediation workspace;
- planned branch;
- PR digest and generator/time;
- commit and push checkpoint;
- PR number, URL, state;
- safe publication error.

#### `publication_checkpoints`

Stores finer-grained publication progress markers (`COMMITTED`, `PUSHED`, `PR_CREATED`) for resume and retry capabilities, though primary tracking relies on `run_publications`.

#### `webhook_deliveries`

Deduplicates GitHub delivery IDs and stores event type/time.

#### `tracked_issues`

Tracks GitHub issues triggered for autonomous remediation via webhooks, labels (`auditagent-fix`), or `@auditagent` mentions. Mapped with a bidirectional `@ManyToOne` relationship to `ManagedRepository` with cascading delete:

| Column | Meaning |
|---|---|
| `id` | Composite primary key formatted as `<repositoryId>-<issueNumber>`. |
| `repository_id` | Foreign key referencing `managed_repositories(repository_id)` with `ON DELETE CASCADE`. |
| `issue_number` | GitHub issue number. |
| `title` | Issue title. |
| `body` | Issue markdown body context. |
| `labels` | Comma-delimited issue labels. |
| `state` | GitHub issue state (`OPEN`, `CLOSED`). |
| `target_vulnerability_id` | Matched finding ID (e.g. `VULN-XXXXXX`), or null if unmatched. |
| `run_id` | Autonomous remediation agent run ID. |
| `remediation_status` | Status: `ANALYZING`, `AWAITING_APPROVAL`, `PR_OPEN`, `FIXED`, `UNMATCHED`, `FAILED`, `DISCARDED`. |
| `pull_request_number` | Number of opened pull request, if created. |
| `pull_request_url` | HTML URL of opened pull request. |
| `status_message` | Human-readable explanation of current status. |
| `created_at`, `updated_at` | Audit timestamps. |

## Finding identity and rescan behavior

Fingerprint material:

```text
lower(trim(ruleId))
normalized lower path with /
lower code with each line trimmed and joined by spaces
```

SHA-256 produces the fingerprint. On report save, a matching repository/fingerprint reuses the earlier finding ID, status, and proposed fix. This prevents every rescan from resetting human and remediation state.

## Thread identity and ownership

- General key: `github:general:<githubUserId>`.
- Repository key: `github:<repositoryId>:<branch>`.
- Unique thread lookup uses server `userId` plus key.
- Controllers verify `memoryThreadBelongsTo(threadId, userId)` before reading or acting.

## Conversation context selection

The memory service reconstructs LangChain4j messages from durable rows.

1. Tool requests and following tool results are grouped as one indivisible turn.
2. The first two turns are retained, normally preserving system/task context.
3. Newest complete turns are added backward until the configured 12,000-token estimate is reached.
4. A system notice is inserted when middle history was compacted.
5. Token estimate is approximate characters divided by four.

General chat and run-specific tool histories are queried separately.

## Redaction and retention

Before persistence, patterns mask:

- AWS access keys matching `AKIA...`;
- bearer tokens;
- password/passwd/secret/token/API/access-key assignments;
- PEM private keys.

Default caps:

- chat: 8,000 characters;
- tool: 4,000 characters;
- public safe errors: 500 characters;
- PR summary: 12,000 characters;
- PR diff: 200,000 characters.

Hourly scheduled cleanup:

- deletes expired message and agent-step detail;
- deletes expired user sessions and OAuth states using the same UTC-normalized clock as authentication;
- nulls old run error detail;
- nulls old verification evidence.

Run outcome, hashes, summary, status, publication, and approved memory remain until explicit deletion.

## Approved memory retrieval

### Categories and aliases

The concept catalog recognizes injection/SQLi, XSS, path traversal, command injection, unsafe deserialization, CSRF, and XXE. It infers Spring, React, Django, Flask, Express, or Angular when present.

### Candidate sources

- Cross-repository `global_remediation_patterns` queried directly by Semgrep rule ID.
- PostgreSQL native FTS (`tsvector` / `plainto_tsquery` / `ts_rank_cd`) and metadata ranking for repository-scoped memories via `PostgresKnowledgeBaseService`.
- Always-on structured metadata fallback.
- Maximum 50 candidates from each query path by default.
- Maximum eight returned prompt memories.

### Ranking priority

Large deterministic weights enforce:

1. exact fingerprint;
2. exact rule ID;
3. category;
4. vulnerability type;
5. PostgreSQL FTS ranking / BM25;
6. language;
7. framework;
8. file extension pattern;
9. confidence;
10. prior usage and recency.

Usage counters increment for selected memories.

### FTS lifecycle

PostgreSQL native text search (`tsvector` and `plainto_tsquery`) handles lexical candidate matching across title, summary, root cause, remediation pattern, and search text using English stemming and lowercasing. Embedded DuckDB has been completely retired, removing single-process file locks and ensuring horizontal scalability across multiple application and worker pods.

### Realtime event log (`job_event_log`)

Stores lifecycle events (`queued`, `progress`, `workspace_prepared`, `graph_step`, `pr_created`, `complete`, `error`) with `job_id`, optional `run_id`, event type, payload JSON, and UTC timestamp. Supabase Realtime listens to PostgreSQL WAL changes to push updates directly to connected WebSocket clients across pods.

### Artifact offloading (`SupabaseStorageService`)

Heavy binary and text artifacts (raw Semgrep SARIF JSON dumps, unified git diffs exceeding 10 KB, generated PDF reports, and stateless `PatchBundle` JSON manifests) are stored in Supabase Storage (`auditagent-artifacts` bucket), keeping relational database tables compact and query latencies fast.

- `runs/{runId}/patch-bundle.json`: Full stateless `PatchBundle` record (unified diff, modified file paths, hashes, file contents, base SHA, branch name) enabling cross-pod workspace reconstruction.
- `runs/{runId}/patch.diff`: Isolated raw unified diff for transparency and quick inspection.
- When `SupabaseStorageService` remote mode is disabled or unreachable, artifacts automatically fall back to local disk persistence under `<workspace.root>/artifacts/`.
- File modifications within a patch bundle are also recorded in the relational `run_changes` table (`run_id`, `file_path`, `before_hash`, `after_hash`, `state`) for transactional audit tracking.

## Entity Relationships, Aggregate Roots, and Modular Domain Data Services

AuditAgent organizes persistence around Domain-Driven Design (DDD) Aggregate Roots and modular domain data services behind the unified `DatabaseService` facade:

### Aggregate Roots and Child Entities

1. **Conversation Aggregate**:
   - Aggregate Root: `MemoryThread` (`memory_threads`)
   - Children: `MemoryMessage` (`memory_messages`) with `@ManyToOne` pointing to `MemoryThread`, and referencing `AgentRun` with `OnDeleteAction.SET_NULL`.
   - Collections: `MemoryThread.messages` (`CascadeType.ALL`, orphan removal) and `MemoryThread.runs` (`CascadeType.ALL`, orphan removal).

2. **Remediation Aggregate**:
   - Aggregate Root: `AgentRun` (`agent_runs`)
   - Children:
     - `AgentStep` (`agent_steps`): `@ManyToOne` to `AgentRun`.
     - `VerificationResult` (`verification_results`): `@ManyToOne` to `AgentRun`.
     - `RunChange` (`run_changes`): `@ManyToOne` to `AgentRun`.
     - `GraphCheckpoint` (`graph_checkpoints`): Optional `@ManyToOne` to `AgentRun` (`run_id` is nullable to allow graph preflight/validation checkpoints prior to workspace cloning and run creation), with child `GraphNodeEvent` collection (`CascadeType.ALL`). The `thread_id` field stores the LangGraph4j workflow execution identifier (`<threadId>-<vulnId>`) decoupled from `memory_threads`.
     - `GraphNodeEvent` (`graph_node_events`): `@ManyToOne` to `GraphCheckpoint` and `AgentRun`.
     - `SubagentState` (`subagent_states`): `@ManyToOne` to `AgentRun`.
     - `RunPublication` (`run_publications`): `@OneToOne` to `AgentRun`.
   - Foreign Keys & Loose Navigation:
     - `AgentRun.thread` maps `@ManyToOne` with `ON DELETE CASCADE`.
     - `AgentRun.vulnerability` maps `@ManyToOne` using `ConstraintMode.NO_CONSTRAINT` because agent runs can analyze in-memory/synthetic findings prior to report persistence.
     - `RunPublication` maps scalar PK with `@JoinColumn(insertable = false, updatable = false, foreignKey = @ForeignKey(ConstraintMode.NO_CONSTRAINT))` to prevent unmanaged transient graph cascades during publication updates.
   - Concurrency & Active Run Constraints:
     - In managed remediation (`createManagedAgentRun`), active run validation (`findActiveRunsByVulnOrWorkspace`) is constrained to finding identity (`vulnerability_id` / `findingFingerprint`) and isolated workspace directory rather than locking the entire thread. This enables concurrent batch remediation across distinct findings within the same repository thread while preventing duplicate active or interrupted runs on the same finding or workspace.
     - In legacy unmanaged execution (`createAgentRun`), active runs remain constrained by thread or host repository directory (`findActiveRunsByThreadOrRepo`).

3. **User & Authentication Aggregate**:
   - Aggregate Root: `AppUser` (`app_users`)
   - Children:
     - `UserSession` (`user_sessions`): `@ManyToOne` to `AppUser`.
     - `UserLlmConfig` (`user_llm_configs`): `@OneToOne` to `AppUser` with `@JoinColumn(name = "user_id")` and `CascadeType.ALL`.
     - `GithubAuthorization` (`github_authorizations`): `@OneToOne` to `AppUser` with `@JoinColumn(insertable = false, updatable = false, foreignKey = @ForeignKey(ConstraintMode.NO_CONSTRAINT))`.
     - `UserNotification` (`user_notifications`): `@ManyToOne` to `AppUser`. Stores durable notifications (`type`, `message`, `is_read`, `created_at`). `UserDataService.saveNotification` implements deduplication via `existsByUserIdAndTypeAndMessageAndCreatedAtAfter` within a 60-second window, ensuring reliable notifications from background workers without duplicating entries dispatched by connected frontend SSE streams.

4. **Repository & Scanning Aggregate**:
   - Aggregate Root: `ManagedRepository` (`managed_repositories`)
   - Children:
     - `ScanSnapshot` (`scan_snapshots`): `@ManyToOne` to `ManagedRepository`.
     - `ScanHistoryStats` (`scan_history_stats`): `@ManyToOne` to `ManagedRepository`.

### Dual Cascading Strategy

All aggregate boundaries enforce **dual cascading**:
- **Application Level**: JPA `CascadeType.ALL` with `orphanRemoval = true` on parent collections ensures in-memory entity graph lifecycle management.
- **Database Level**: Hibernate `@OnDelete(action = OnDeleteAction.CASCADE)` instructs Hibernate DDL generation to apply native PostgreSQL `ON DELETE CASCADE` constraints on child foreign keys. Deleting a `MemoryThread` or `AgentRun` cleanly cascades at the database engine level.

### Delegate Accessors

To ensure zero breaking changes across existing domain mappers, record constructors, and controllers, every refactored child entity retains delegate ID accessors:
- `getThreadId()`, `setThreadId(String)`
- `getRunId()`, `setRunId(String)`
- `getUserId()`, `setUserId(String)`
- `getRepositoryId()`, `setRepositoryId(Long)`
- `getVulnerabilityId()`, `setVulnerabilityId(String)`

### Startup Pre-flight Orphan Cleanup & Schema Migration

Before Hibernate applies schema updates (`ddl-auto: update`), existing databases might contain orphaned child rows (e.g. messages or steps with invalid foreign references) or miss recently added columns when running under strict schema validation. `DatabasePreflightCleanup` executes via `DataSource` prior to `LocalContainerEntityManagerFactoryBean` initialization to:
1. Apply idempotent DDL column additions (`ALTER TABLE ... ADD COLUMN IF NOT EXISTS`) for entities such as `user_llm_configs` (`jev_enabled`, `jev_model_name`, `jev_base_url`, `jev_api_key_encrypted`, `verifier_model_name`) and `vulnerabilities` (`triage_actionable`, `triage_confidence`, `triage_classification`).
2. Purge orphaned records from child tables (`memory_messages`, `agent_runs`, `agent_steps`, `verification_results`, `run_changes`, `graph_checkpoints`, `graph_node_events`, `subagent_states`, `user_sessions`, `user_notifications`, `user_llm_configs`, `scan_snapshots`, `scan_history_stats`), ensuring seamless foreign key constraint creation.

### Domain Data Services

`DatabaseService` no longer injects all 24 raw repositories. Instead, persistence logic is partitioned into four domain data services in `com.cb.auditagent.service.data`:
- `ConversationDataService`: Encapsulates `MemoryThreadRepository` and `MemoryMessageRepository`.
- `RemediationDataService`: Encapsulates `AgentRunRepository`, `AgentStepRepository`, `VerificationResultRepository`, `RunChangeRepository`, `GraphCheckpointRepository`, `GraphNodeEventRepository`, `SubagentStateRepository`, `RunPublicationRepository`, `RepositoryMemoryRepository`, and `GlobalRemediationPatternRepository`.
- `UserDataService`: Encapsulates `AppUserRepository`, `UserSessionRepository`, `GithubAuthorizationRepository`, `UserNotificationRepository`, and `OauthStateRepository`.
- `ScanDataService`: Encapsulates `ManagedRepositoryRepository`, `ScanSnapshotRepository`, `ScanHistoryStatsRepository`, `ReportRepository`, `VulnerabilityEntityRepository`, `WebhookDeliveryRepository`, `TokenUsageRepository`, and `TrackedIssueRepository`.

`DatabaseService` remains as the unified public facade, preserving its exact method signatures and transactional contracts.

### Batch Finding Ingestion & Deduplication

In `ScanDataService.saveReport()`, finding persistence uses optimized batch operations instead of sequential N+1 query loops:
1. Pre-fetches all existing findings for the repository (`vulnerabilityEntityRepository.findByRepoPath(repoPath)`) into an in-memory fingerprint map in a single indexed query.
2. Reconciles existing findings by preserving existing IDs, statuses (`FIXED`, `IGNORED`, `AWAITING_APPROVAL`), and proposed fixes, or generates new UUIDs and `DETECTED` statuses for newly discovered findings.
3. Chunks upsert statements in batches configured by `auditagent.database.batch-size` (default: 100).
4. Executes native batch updates via `JdbcTemplate.batchUpdate`:
   - On PostgreSQL: uses `INSERT INTO vulnerabilities (...) VALUES (...) ON CONFLICT (id) DO UPDATE SET severity = EXCLUDED.severity, status = EXCLUDED.status, proposed_fix = EXCLUDED.proposed_fix, triage_actionable = EXCLUDED.triage_actionable, triage_confidence = EXCLUDED.triage_confidence, triage_classification = EXCLUDED.triage_classification`.
   - On H2/test engines: uses `MERGE INTO vulnerabilities (...) KEY (id) VALUES (...)`.
5. Prunes stale and previously resolved findings: identifies existing records for the `repo_path` whose fingerprints are no longer detected by the current scan and deletes them in chunked batches from `vulnerabilities` so that `getReport()` returns only the active findings left.
6. Eliminates JSON serialization bloat by setting `reports.findings_json` to `null`. Finding retrieval loads normalized findings from the `vulnerabilities` table with legacy fallback.

### Storage Offloading & Artifact Management

`SupabaseStorageService` provides cloud object storage offloading for unified diffs, patch files, generated PDF reports, and SARIF dumps:
- **Remote REST Client**: Uses reactive Spring `WebClient.Builder` with HTTP `POST` to `/storage/v1/object/{bucket}/{path}` with Bearer authorization and gateway `apikey` headers (`serviceKey`), and configurable timeout (`auditagent.supabase.storage.timeout-seconds`).
- **Resilient Local Fallback**: When remote storage is disabled (`auditagent.supabase.storage.enabled: false`), unconfigured, or returns an HTTP error, artifacts automatically persist to local disk at `auditagent.supabase.storage.fallback-local-dir` (`.auditagent/storage`), returning `local://<path>` URIs.
- **Artifact Downloads**: `downloadArtifact(uri)` and `downloadTextArtifact(uri)` parse `storage://` and `local://` schemes, retrieving content from Supabase REST API or reading from the local disk fallback.

## Deletion semantics

- Forget thread: deletes steps, verification, changes, runs, messages, and thread. Publication records are not explicitly deleted by `deleteMemoryThread`; unpublished work is first discarded, while remote publication is protected.
- Forget repository memory: deletes only `repository_memories` for the report key and rebuilds FTS.
- Logout: deletes only the current session.

## Migration rules for future work

- Add ordered, transactional migration logic in `DatabaseService`.
- Never reset or replace the database to add a feature.
- Preserve existing reports and finding identity.
- Create a recovery backup before a high-risk migration.
- Use prepared statements for user/query-derived values.
- Redact and cap new persisted prose.
- Decide explicit retention and deletion behavior.
- Add idempotency, ownership, migration, and restart tests.
