# LangGraph4j orchestration

This document describes the orchestration layer for AI agent workflows within AuditAgent. We have migrated from a native `while`-loop execution model to a state machine paradigm using `LangGraph4j`.

## Architecture overview

`LangGraph4j` allows us to express complex, multi-step LLM operations as Directed Cyclic Graphs.

The graph executes in two concentric loops:
1. **Remediation workflow (outer)**: `RemediationWorkflowGraph` manages the macro-state of a vulnerability. It prepares the workspace (`clone_workspace`), triggers the inner agent loop (`agent_loop`), runs the independent fresh-context verifier (`verify_patch` — bypassing empty diffs, retrying `agent_loop` with attempt-scoped checkpoints and memory on bounded `FAIL`, and failing open as `UNAVAILABLE` on error/timeout), pauses for human approval (`approval_ready` before `process_decision`), and conditionally handles publishing (`publish`) or rejecting (`reject`).
2. **Remediation agent (inner)**: `RemediationGraph` / `MultiAgentRemediationGraph` manages the micro-state of an LLM turn or multi-stage review. On a verifier `FAIL` retry, inner checkpoints and retry memory are isolated under `<threadId>:<runId>:attempt-<N>`, `InitNode` injects `verifierReasons` into the retry task prompt while preserving existing workspace edits, and the outer `threadId` is preserved and temporary retry memory is cleaned up in `finally`.

## Persistence & recovery

The `DatabaseCheckpointSaver` intercepts every graph transition and stores the snapshot as JSON in PostgreSQL (`graph_checkpoints`).

This guarantees that:
- Server restarts or process crashes do not lose the conversation or patch progress.
- Human-in-the-loop workflows (like the `approval_ready` interrupt) can cleanly suspend execution, freeing up virtual threads, and securely resume only upon authenticated user input (`decide` API).
- Native lifecycle hooks and interruption registration (`registerInterruption`, `release`) conform to the LangGraph4j `BaseCheckpointSaver` contract. `release(config)` loads and supplies ordered thread checkpoints with latest-first orientation, paired with fallback guarantees and `.releaseThread(false)` compilation across outer and worker graphs to prevent empty tag exceptions during final state extraction.

## Multi-agent topology & unified workflow (phases 3 and 4)

The single agent graph was evolved into a specialized multi-agent graph:
- `MultiAgentRemediationGraph`: Acts as the Supervisor orchestrator, evaluating current state and dynamically delegating to the appropriate specialized sub-agent.
- **16-stage agentic code review workflow**: The supervisor has access to 16 distinct worker agents. A mandatory PLANNING stage runs first to generate a structured remediation plan, followed by specialized stages (Discovery, Security Review, Data-Flow, Root-Cause Analysis, etc.). Each stage is executed as an isolated sub-graph built via `WorkerAgentGraphFactory`. Graph definitions utilize increased `.recursionLimit(150)` overrides to gracefully accommodate the multi-hop worker flows.
- The agents communicate via shared `agentOutputs` and execution-state flags (`patchApplied`, `compilePassed`, `rescanPassed`, `testsPassed`) in `MultiAgentState`, ensuring the supervisor maintains global context when routing. `RemediationWorkflowGraph` scopes inner-graph checkpoint keys to `<threadId>:<runId>` (and `InitNode` resets multi-agent state fields) so separate remediation runs on the same conversation thread never inherit stale `planGenerated`, `milestones`, or `finalResponse` checkpoints. The `planGenerated` and `remediationPlan` state fields track whether the mandatory planning phase has completed, `SupervisorNode` deterministically redirects premature `POST_FIX` or `COMPLETE` selections back to `ROOT_CAUSE` while `patchApplied` is `false` (unless a false positive was explicitly confirmed), and `WorkerAgentGraphFactory` injects up to two `patch_nudge` prompts inside `ROOT_CAUSE` if the model outputs prose instead of invoking `apply_patch`. `StageMilestone` records modified files only from successful mutating tool calls (`apply_patch`, `rollback_file`).
- **Context management**: LLM-based summarization compresses dropped conversation turns when the context budget is exceeded (`MemoryConfig.summarizationEnabled`). Tool outputs are aggressively truncated before persistence (`MemoryConfig.maxToolOutputChars`).
- **Docker sandbox**: When enabled (`AgentConfig.sandboxEnabled`), shell commands are wrapped in `docker run` with `--network=none`, `--read-only`, and configurable resource limits.
- **Supervisor acceleration via TypeSafe Jev**: When enabled (`auditagent.jev.supervisor.enabled: true`), `SupervisorNode` accelerates stage routing by querying TypeSafe AI's Jev model (`typesafe/jev-1.14`) via `POST /api/v1/systemone` using structured `choice` questions over allowed `AgentStage` options. Jev delivers decisions in <2 seconds with ~98% input token cost reduction ($0.042/1M input tokens, zero output tokens). If Jev experiences a 3s timeout or network error, `SupervisorNode` automatically falls back to standard `ChatModel`, guaranteeing zero workflow stalls.
- **Dynamic prompts**: Agent system prompts are dynamically loaded via `SkillManagerService` reading markdown files packaged under `src/main/resources/skills/stage-*/SKILL.md` (resolved via `classpath*:skills/**/SKILL.md`).

Additionally, `AuditWorkflowGraph` provides a unified graph over scan, chat, and remediation processes, and streams real-time state change events (`graph_step`) to the frontend's Graph Timeline UI using Server-Sent Events (SSE). Token streaming is also enabled for live chat interactions.

## Orchestration optimizations (implemented)

The multi-agent orchestration layer implements the four optimization pillars specified in [20-agent-orchestration-optimization-plan.md](20-agent-orchestration-optimization-plan.md):

1. **Adaptive execution profiles & stage pruning (`RemediationProfile`, `auditagent.agent.adaptive-profiles`)**: Upon `PLANNING` completion, `MultiAgentRemediationGraph` classifies the finding into `FAST_PATH` (`PLANNING`, `ROOT_CAUSE`, `POST_FIX`), `STANDARD_AUDIT` (`PLANNING`, `DISCOVERY`, `SECURITY`, `DATA_FLOW`, `ROOT_CAUSE`, `POST_FIX`), or `DEEP_AUDIT` (all 17 stages) and stores `remediationProfile` and `targetStages` in `MultiAgentState`. `SupervisorNode` filters both `ChatModel` and TypeSafe Jev `choice` criteria to `targetStages`.
2. **Deterministic short-circuiting (`SupervisorNode.evaluateDeterministicNextStage`, `auditagent.agent.deterministic-transitions`)**: Intercepts mathematically certain transitions in 0ms without invoking Jev or `ChatModel` (`ROOT_CAUSE` with `patchApplied=true` -> `POST_FIX`; `POST_FIX` with compile, rescan, and any attempted tests passing -> `COMPLETE`; `POST_FIX` failure -> `ROOT_CAUSE` retry or `FAIL`; `FAST_PATH` `PLANNING` -> `ROOT_CAUSE`; and all pre-patch review stages completed -> `ROOT_CAUSE`).
3. **Idempotent clean-workspace tool caching (`ToolExecutionNode`, `auditagent.agent.tool-cache-enabled`)**: Caches read-only verification outputs (`compile_project`, `run_linter`, `run_static_analysis`) keyed by `toolName:repoPath:workspaceRevision` and immediately invalidates repository cache entries and increments `workspaceRevision` on `apply_patch` or `rollback_file`.
4. **Parallel analytical review grouping & milestone compression (`PARALLEL_ANALYTICAL`, `auditagent.agent.parallel-analytical-stages`)**: Executes pending read-only analytical stages (`CONTROL_FLOW`, `DATA_FLOW`, `SECURITY`) concurrently across Java 21 virtual threads using isolated memory sub-threads, merging their `StageMilestone` and `agentOutputs` back into `MultiAgentState`. `SupervisorNode.buildExecutionContext` also compresses historical milestones older than 3 hops into single-line `[Compressed]` summaries.
