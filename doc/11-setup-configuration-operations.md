# Setup, configuration, and operations

## Prerequisites

- Java 21.
- Node.js compatible with the checked frontend lockfile (Node 18+ is a practical minimum; Dev Container config provides Node.js 24 and Python 3.12 alongside JDK 21).
- Maven wrapper support; Maven need not be installed separately.
- Semgrep CLI on `PATH`.
- API key with permission to invoke the configured OpenAI-compatible LLM model.
- A GitHub App and OAuth configuration.
- Git available indirectly through JGit; the backend does not shell out to Git.
- Network access to GitHub, the LLM provider API, dependency repositories, and optionally DuckDB extension/CDN services.

Apache PDFBox is resolved through Maven and is packaged with the backend. Enterprise report generation needs no browser rendering service, office suite, headless Chromium, reporting CDN, or additional report configuration. PDFs are produced in application memory, so platform memory limits should allow for the largest expected persisted finding set and concurrent report requests. On first PDF use, PDFBox may inspect installed fonts and stores only reusable font metadata below `<java.io.tmpdir>/auditagent-pdfbox-font-cache`; the service identity must be able to write to its normal JVM temporary directory. No report content is written there.

Annotation processing (Lombok) is managed by `spring-boot-starter-parent` with `provided` scope, aligning AST transformation rules with Java 21 compliance and preventing dialect/AST mismatches in both `javac` and Eclipse JDT Language Server (`jdt.ls`) environments.

## Clone and install

```bash
git clone <repository-url>
cd auditagent
cd frontend
npm ci
cd ..
```

Use `npm ci` for reproducible installation from `package-lock.json`.

> [!TIP]
> When updating or modifying dependencies in `frontend/package.json`, always run `npm install` within `frontend/` to keep `package-lock.json` synchronized. Multi-stage Docker builds and automated pipelines use `npm ci`, which strictly requires that `package.json` and `package-lock.json` remain in parity.

## Spring configuration profiles

The tracked `src/main/resources/application.yaml` contains only common settings and selects the `local` profile by
default. `src/main/resources/application-example.yaml` is a safe copy template with empty credential defaults; Spring
does not load that example file as the local profile automatically.

For local development, copy the template and populate the copy through environment variables or local-only values:

PowerShell:

```powershell
Copy-Item src/main/resources/application-example.yaml src/main/resources/application-local.yaml
```

Git Bash, Linux, or macOS:

```bash
cp src/main/resources/application-example.yaml src/main/resources/application-local.yaml
```

`application-local.yaml`, `application-dev.yaml`, and `application-prod.yaml` are ignored by Git. Do not force-add
them. The ignored files are convenience overlays, not a substitute for a deployment secret manager.

Set `SPRING_PROFILES_ACTIVE=dev` or `SPRING_PROFILES_ACTIVE=prod` to override the default profile, and provide the
matching ignored/mounted profile file or environment variables. A production artifact must not depend on a developer's
local profile file being present. Keep shared, non-secret defaults in the base file or tracked example; keep actual
AWS and GitHub credentials in environment/secret management.

Enable the versioned Git pre-commit guardrails after cloning:

PowerShell:

```powershell
.\scripts\install-git-hooks.ps1
```

Git Bash, Linux, or macOS:

```bash
./scripts/install-git-hooks.sh
```

The pre-commit hook (`.githooks/pre-commit`) enforces two automated guardrails:
1. **Protected Branch Guard**: Blocks direct commits to protected long-lived branches (`dev`, `master`, `main`). All work must be authored on isolated feature branches (`feat/*`, `fix/*`, `chore/*`, `refactor/*`) and submitted via Pull Requests targeting `dev`. (Emergency override: `AUDITAGENT_ALLOW_PROTECTED_COMMIT=1 git commit ...`).
2. **Documentation Guard**: Blocks commits containing staged implementation, configuration, rule, skill, script, or build changes when no Markdown file under `doc/` is staged. (Documentation-neutral override: `AUDITAGENT_SKIP_DOCS_CHECK=1 git commit ...`). It does not generate documentation or determine which guides are affected.

## GitHub App setup

Create a GitHub App with:

- callback URL: `<public-backend>/api/auth/github/callback`;
- webhook URL: `<public-backend>/api/webhooks/github`;
- webhook secret;
- expiring user authorization tokens enabled;
- repository permissions:
  - Metadata: read;
  - Contents: read and write;
  - Pull requests: read and write;
  - Issues: read and write (required for issue triage, comments, and issue-triggered remediation);
  - Workflows: read and write (required if remediating CI/CD workflows under `.github/workflows/`);
- subscribed events: Pull request, Issues.

Install the App on the intended repositories. The frontend can show `GITHUB_APP_INSTALLATION_URL` when no repository is available.

The user OAuth flow must accept PKCE parameters used by the backend.

### Choose the production endpoints

Prefer one public HTTPS origin so browser cookies and relative API requests remain same-origin. For an application
served at `https://audit.example.com`, configure:

| Purpose | Value |
|---|---|
| Application/frontend origin | `https://audit.example.com` |
| OAuth callback | `https://audit.example.com/api/auth/github/callback` |
| GitHub webhook | `https://audit.example.com/api/webhooks/github` |
| App installation link | `https://github.com/apps/<app-slug>/installations/new` |

The reverse proxy must route `/api/**` to Spring Boot, preserve the exact webhook request body and the
`X-Hub-Signature-256`, `X-GitHub-Delivery`, and `X-GitHub-Event` headers, and must not put interactive proxy
authentication in front of the webhook. `AUDITAGENT_FRONTEND_URL` is an exact CORS origin; configure only the
scheme and authority, with no route or trailing slash.

### Generate the server-owned secrets

Create independent, high-entropy values for token encryption and webhook authentication. On Linux:

```bash
openssl rand -base64 48  # AUDITAGENT_TOKEN_ENCRYPTION_KEY
openssl rand -hex 32     # GITHUB_APP_WEBHOOK_SECRET
```

PowerShell equivalent:

```powershell
$encryptionBytes = New-Object byte[] 48
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($encryptionBytes)
[Convert]::ToBase64String($encryptionBytes)

$webhookBytes = New-Object byte[] 32
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($webhookBytes)
[Convert]::ToHexString($webhookBytes).ToLowerInvariant()
```

Generate these directly in the deployment secret manager when possible. Never reuse one value for both purposes.
`TokenCipher` derives the AES key from `AUDITAGENT_TOKEN_ENCRYPTION_KEY`; losing or changing it makes existing OAuth
token ciphertext unreadable. Back up that key separately but consistently with the PostgreSQL database.

### Register the GitHub App

In the owning user or organization, open **Settings → Developer settings → GitHub Apps → New GitHub App** and:

1. Set the homepage to the public frontend origin.
2. Set the callback URL to the exact `/api/auth/github/callback` URL above.
3. Leave expiring user authorization tokens enabled so OAuth supplies refresh tokens.
4. Enable webhooks, set the exact `/api/webhooks/github` URL, paste `GITHUB_APP_WEBHOOK_SECRET`, and keep SSL
   verification enabled.
5. Grant Metadata read, Contents read/write, Pull requests read/write, Issues read/write, and Workflows read/write (required if remediating CI/CD workflows under `.github/workflows/`).
6. Subscribe to the Pull request and Issues events.
7. Select the appropriate visibility: account-only for a private internal deployment, or a broader option only when
   other accounts must install it.

Do not grant Actions, Administration, Secrets, or other permissions unless a separately reviewed feature requires
them. If permissions are changed after installation, each installation owner must approve the new permissions.

### Collect the App credentials and private key

After registration:

1. Record the App ID, Client ID, and App slug. App ID and Client ID are distinct.
2. Generate a client secret and store it immediately as `GITHUB_APP_CLIENT_SECRET`.
3. Generate a GitHub App RSA private key and transfer the downloaded PEM over a secure channel.
4. Prefer mounting the PEM as a read-only file and setting `GITHUB_APP_PRIVATE_KEY` to its path. The implementation
   also accepts literal/escaped PEM and handles both PKCS#1 and PKCS#8, but a file avoids multiline environment
   handling and accidental disclosure.

Linux file example:

```bash
sudo install -d -o auditagent -g auditagent -m 0700 /etc/auditagent/secrets
sudo install -o auditagent -g auditagent -m 0400 \
  auditagent.private-key.pem \
  /etc/auditagent/secrets/github-app.private-key.pem
```

### Install the App

Open **Install App**, select the intended user or organization, and choose **Only select repositories** unless all
repositories are deliberately in scope. Organization policy may require an owner to approve the installation.
Installation and user OAuth authorization are separate: login can succeed while the repository list is empty if the
App is not installed on that account/repository or an organization/SAML authorization is still pending.

## Required GitHub/server environment

| Variable | Required | Purpose |
|---|---:|---|
| `GITHUB_APP_ID` | yes | Issuer for App JWT. |
| `GITHUB_APP_CLIENT_ID` | yes | OAuth client. |
| `GITHUB_APP_CLIENT_SECRET` | yes | OAuth exchange/refresh. |
| `GITHUB_APP_PRIVATE_KEY` | yes | PEM content, escaped PEM, or secure server file path. |
| `GITHUB_APP_WEBHOOK_SECRET` | yes | Webhook HMAC. |
| `AUDITAGENT_TOKEN_ENCRYPTION_KEY` | yes | High-entropy token encryption material. |
| `GITHUB_APP_CALLBACK_URL` | production | OAuth callback. Defaults to local backend. |
| `AUDITAGENT_FRONTEND_URL` | production | Redirect and exact CORS origin. |
| `GITHUB_APP_INSTALLATION_URL` | recommended | User installation/configuration link. |
| `AUDITAGENT_WORKSPACE_ROOT` | recommended | Dedicated managed-clone root. |
| `AUDITAGENT_SECURE_COOKIES` | recommended | Force secure cookies; HTTPS URLs also do so automatically. |
| `AUDITAGENT_SESSION_HOURS` | optional | Session lifetime; default 24. |
| `AUDITAGENT_SCANNER_TIMEOUT_SECONDS` | optional | Semgrep wall-clock deadline; default 900 seconds. |
| `AUDITAGENT_SCANNER_HEARTBEAT_SECONDS` | optional | Scan liveness SSE interval; default 15 seconds. |
| `GITHUB_API_VERSION` | optional | API header; default `2026-03-10`. |
| `GITHUB_API_URL` | optional | GitHub API base, useful for tests/enterprise compatibility. |
| `GITHUB_AUTHORIZE_URL` | optional | OAuth authorization endpoint. |
| `GITHUB_TOKEN_URL` | optional | OAuth token endpoint. |

Do not expose these to Vite or the browser.

### Complete production environment example

```dotenv
GITHUB_APP_ID=123456
GITHUB_APP_CLIENT_ID=Iv1.example
GITHUB_APP_CLIENT_SECRET=<injected-client-secret>
GITHUB_APP_PRIVATE_KEY=/etc/auditagent/secrets/github-app.private-key.pem
GITHUB_APP_WEBHOOK_SECRET=<injected-webhook-secret>
AUDITAGENT_TOKEN_ENCRYPTION_KEY=<injected-encryption-key>

GITHUB_APP_CALLBACK_URL=https://audit.example.com/api/auth/github/callback
AUDITAGENT_FRONTEND_URL=https://audit.example.com
GITHUB_APP_INSTALLATION_URL=https://github.com/apps/your-auditagent-app/installations/new

AUDITAGENT_WORKSPACE_ROOT=/var/lib/auditagent/workspaces
# PostgreSQL configuration
SPRING_DATASOURCE_URL=jdbc:postgresql://postgres-host:5432/auditagent
SPRING_DATASOURCE_USERNAME=auditagent
SPRING_DATASOURCE_PASSWORD=strongpassword

# DuckDB FTS configuration
AUDITAGENT_DB_PATH=/var/lib/auditagent/data/audit_reports.duckdb
AUDITAGENT_SECURE_COOKIES=true
AUDITAGENT_SESSION_HOURS=24
GITHUB_API_VERSION=2026-03-10
```

The three endpoint overrides below normally remain at their GitHub.com defaults and are mainly useful for tests or a
deliberately supported GitHub Enterprise deployment:

```dotenv
GITHUB_API_URL=https://api.github.com
GITHUB_AUTHORIZE_URL=https://github.com/login/oauth/authorize
GITHUB_TOKEN_URL=https://github.com/login/oauth/access_token
```

Do not prefix server values with `VITE_`, bake them into a container image, commit them in a manifest, or print them
in deployment logs.

### Example systemd secret injection

Create a protected environment file and edit it without placing secret values in shell history:

```bash
sudo install -d -o root -g root -m 0700 /etc/auditagent
sudo install -o root -g root -m 0600 /dev/null /etc/auditagent/auditagent.env
sudoedit /etc/auditagent/auditagent.env
```

Reference it from the service:

```ini
[Service]
User=auditagent
Group=auditagent
EnvironmentFile=/etc/auditagent/auditagent.env
WorkingDirectory=/opt/auditagent
ExecStart=/usr/bin/java -jar /opt/auditagent/auditagent-1.0.0.jar
Restart=on-failure
RestartSec=5
PrivateTmp=true
NoNewPrivileges=true
ReadWritePaths=/var/lib/auditagent/workspaces /var/lib/auditagent/data
```

Then run `systemctl daemon-reload`, restart the service, and inspect only secret-safe status/log output. A deployment
secret manager is preferable to a static environment file.

### Container and Kubernetes secret injection

- Inject App ID, client ID/secret, webhook secret, and encryption key from the orchestrator secret store.
- Mount the private key as a read-only file and set `GITHUB_APP_PRIVATE_KEY` to the mounted path.
- Mount durable storage for PostgreSQL, DuckDB, and separate disposable/capacity-limited storage for workspaces.
- For Kubernetes, use `secretKeyRef`/`envFrom` or an external-secret operator; do not commit a plaintext or merely
  base64-encoded Secret manifest.
- Remember that privileged container administrators can inspect process environments; enforce platform access
  controls as well as application controls.

## LLM / Model environment

| Variable | Default | Purpose |
|---|---|---|
| `OPENAI_API_KEY` | empty | OpenAI-compatible API key for LangChain4j. |
| `OPENAI_BASE_URL` | `https://openrouter.ai/api/v1` | Base URL for the OpenAI-compatible API. |
| `OPENAI_MODEL_NAME` / `PROVIDER_MODEL` | `z-ai/glm-5.3-flash` | Model name for chat and remediation agents. |
| `SUPERVISOR_MODEL_NAME` | `z-ai/glm-5.3-flash` | Model name for supervisor routing. |

All LLM configuration is consolidated strictly under `auditagent.llm.*` using LangChain4j (Spring AI is fully deprecated and removed). Provide valid API keys through secrets management rather than plain text.

## Database and workspace environment

| Variable | Default | Purpose |
|---|---|---|
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/auditagent` | PostgreSQL connection URL. |
| `SPRING_DATASOURCE_USERNAME` | `postgres` | PostgreSQL username. |
| `SPRING_DATASOURCE_PASSWORD` | | PostgreSQL password. |
| `AUDITAGENT_DB_PATH` | `audit_reports.duckdb` | DuckDB FTS file. |
| `AUDITAGENT_WORKSPACE_ROOT` | OS temp `/auditagent-workspaces` | Managed isolated clones. |

Place the DB on durable storage. Place workspaces on disposable, capacity-limited storage. Do not point the workspace root at the repository, user home, filesystem root, or shared source tree.

### Provision a Linux workspace

Use a dedicated service identity and narrowly writable directories:

```bash
sudo useradd --system --home-dir /var/lib/auditagent --shell /usr/sbin/nologin auditagent
sudo install -d -o auditagent -g auditagent -m 0700 /var/lib/auditagent/workspaces
sudo install -d -o auditagent -g auditagent -m 0700 /var/lib/auditagent/data
```

Skip `useradd` if the deployment already provisions the identity. Apply disk quotas and monitor orphaned workspaces.
Run repository builds in a container/VM or equivalent OS sandbox with CPU, memory, process, disk, timeout, and egress
limits. A `noexec` mount can break repository wrappers such as `mvnw` and `gradlew`; choose the mount policy according
to the supported build contract. Java path validation and process-environment scrubbing are defense-in-depth, not a
complete boundary against malicious build scripts.

## Application settings

### Scanner and Messaging

| Property | Default | Meaning |
|---|---:|---|
| `auditagent.scanner.timeout-seconds` | 900 | Maximum wall-clock duration for one Semgrep process. |
| `auditagent.scanner.heartbeat-seconds` | 15 | Interval between Semgrep liveness progress events. |
| `auditagent.scanner.rule-timeout-seconds` | 2 | Maximum seconds Semgrep will spend evaluating a single rule on a single file. |
| `auditagent.scanner.queue-priority` | 5 | Default priority for queued scan tasks in RabbitMQ (`auditagent.scan.queue`). |
| `auditagent.messaging.events-exchange` | `auditagent.events` | RabbitMQ Fanout exchange name for cross-pod real-time SSE streaming. |
| `auditagent.jev.triage.concurrency` | 8 | Maximum concurrent virtual-thread triage requests (bounded by Semaphore, 1–32). |
| `auditagent.jev.triage.max-retries` | 3 | Maximum retry attempts on HTTP 429 rate limit responses from the LLM provider. |
| `auditagent.jev.triage.backoff-initial-ms` | 500 | Initial backoff duration in milliseconds before jitter for HTTP 429 retries. |

### Database and Storage Performance (Phase 2)

| Property | Default | Meaning |
|---|---:|---|
| `auditagent.database.batch-size` | 100 | Chunked batch size for bulk finding upserts in `ScanDataService` via `JdbcTemplate.batchUpdate`. |
| `auditagent.supabase.storage.enabled` | `true` | Toggle for remote Supabase S3-compatible REST storage offloading. When `false` or unreachable, automatically uses local filesystem fallback. |
| `auditagent.supabase.storage.bucket-name` | `auditagent-artifacts` | Destination Supabase Storage bucket for unified diffs, patches, and reports. |
| `auditagent.supabase.storage.timeout-seconds` | 15 | HTTP request timeout in seconds for reactive WebClient storage uploads and downloads. |
| `auditagent.supabase.storage.fallback-local-dir` | `.auditagent/storage` | Local directory path used for resilient artifact fallback storage when remote storage is unavailable. |

Semgrep also requires a short, writable JVM OS-temp root (`java.io.tmpdir`), especially on Windows. AuditAgent creates one random `aa-*` child per scan and removes it after Semgrep and its observed RPC descendants stop. Do not redirect the JVM OS-temp root into the deeply nested managed scan workspace; Windows Semgrep can fail native RPC `socketpair` creation there. No repository path or credential is used in the temp name.

### Project upload and multipart codecs

| Property | Default | Meaning |
|---|---:|---|
| Codec max in-memory size | 60MB | WebFlux codec in-memory buffer limit configured in `WebFluxConfig` to accommodate ZIP project uploads. |
| Max compressed archive size | 50MB | Maximum allowed `.zip` file size accepted by `ZipArchiveExtractor`. |
| Max uncompressed size | 250MB | Cumulative uncompressed bytes limit to guard against zip bomb attacks. |
| Max entry count | 10,000 | Maximum number of files permitted within an uploaded archive. |

### Agent and LLM Provider Configuration

| Property | Default | Meaning |
|---|---:|---|
| `auditagent.agent.max-iterations` | 15 | Model/tool rounds for worker agent reasoning loops. Controlled via `AUDITAGENT_AGENT_MAX_ITERATIONS` or `AUDITAGENT_MAX_ITERATIONS`. |
| `auditagent.agent.max-supervisor-hops` | 25 | Maximum routing transitions allowed for `SupervisorNode` before aborting to `FAIL`. Controlled via `AUDITAGENT_AGENT_MAX_SUPERVISOR_HOPS` or alias `AUDITAGENT_SUPERVISOR_MAX_HOPS`. |
| `auditagent.agent.max-stage-retries` | 3 | Maximum consecutive or total failure retries allowed for an individual worker stage before aborting. Controlled via `AUDITAGENT_AGENT_MAX_STAGE_RETRIES` or alias `AUDITAGENT_STAGE_MAX_RETRIES`. |
| `auditagent.agent.structured-supervisor` | `true` | Enforces structured JSON output (`SupervisorDecision`) via LangChain4j `ResponseFormat.JSON` with fuzzy enum resilience. Controlled via `AUDITAGENT_AGENT_STRUCTURED_SUPERVISOR` or alias `AUDITAGENT_STRUCTURED_SUPERVISOR`. |
| `auditagent.agent.deterministic-transitions` | `true` | Short-circuits mathematically certain supervisor transitions (`ROOT_CAUSE -> POST_FIX`, `POST_FIX -> COMPLETE` or `ROOT_CAUSE` retry, and `FAST_PATH` `PLANNING -> ROOT_CAUSE`) without external LLM or Jev calls. Controlled via `AUDITAGENT_DETERMINISTIC_TRANSITIONS`. |
| `auditagent.agent.adaptive-profiles` | `true` | Classifies findings into `FAST_PATH`, `STANDARD_AUDIT`, or `DEEP_AUDIT` (`RemediationProfile`) upon `PLANNING` completion and prunes `targetStages` for supervisor/Jev routing. Controlled via `AUDITAGENT_ADAPTIVE_PROFILES`. |
| `auditagent.agent.tool-cache-enabled` | `true` | Caches clean-workspace read-only verification outputs (`compile_project`, `run_linter`, `run_static_analysis`) keyed by `toolName:repoPath:workspaceRevision` and invalidates on `apply_patch` or `rollback_file`. Controlled via `AUDITAGENT_TOOL_CACHE_ENABLED`. |
| `auditagent.agent.parallel-analytical-stages` | `true` | Executes scheduled read-only analytical stages (`CONTROL_FLOW`, `DATA_FLOW`, `SECURITY`) concurrently via Java 21 virtual threads (`PARALLEL_ANALYTICAL`). Controlled via `AUDITAGENT_PARALLEL_ANALYTICAL_STAGES`. |
| `auditagent.agent.batch-concurrency` | 2 | Maximum concurrent remediation tasks executed in batch analysis. Controlled via `AUDITAGENT_AGENT_BATCH_CONCURRENCY` or alias `AUDITAGENT_BATCH_CONCURRENCY`. |
| `auditagent.agent.stateless-workspaces` | `true` (in dev/local yaml) / `false` (default field) | Whether to store patch bundles in object storage and discard local cloned repositories on workers, reconstructing workspaces on-demand at PR publication. Controlled via `AUDITAGENT_AGENT_STATELESS_WORKSPACES` or alias `AUDITAGENT_STATELESS_WORKSPACES`. |
| `auditagent.agent.verifier-enabled` | `true` | Whether to run the independent fresh-context `verify_patch` node between `agent_loop` and `approval_ready`. Controlled via `AUDITAGENT_VERIFIER_ENABLED`. |
| `auditagent.agent.verifier-max-retries` | `1` | Maximum remediation retries triggered by a verifier `FAIL` verdict before proceeding to `AWAITING_APPROVAL` with the `FAIL` verdict displayed. Controlled via `AUDITAGENT_VERIFIER_MAX_RETRIES`. |
| `auditagent.agent.verifier-max-diff-chars` | `60000` | Maximum unified diff characters passed to the independent verifier prompt; larger diffs are truncated with explicit warnings in both the prompt and verdict reasons. Controlled via `AUDITAGENT_VERIFIER_MAX_DIFF_CHARS`. |
| `auditagent.agent.sandbox-enabled` | `false` | Whether to execute worker commands inside isolated Docker sandbox container. Controlled via `AUDITAGENT_AGENT_SANDBOX_ENABLED` or alias `AUDITAGENT_SANDBOX_ENABLED`. |
| `auditagent.agent.sandbox-image` | `auditagent-sandbox:latest` | Docker image tag for worker sandbox execution. Controlled via `AUDITAGENT_AGENT_SANDBOX_IMAGE` or alias `AUDITAGENT_SANDBOX_IMAGE`. |
| `auditagent.agent.sandbox-memory-limit` | `2g` | Memory allocation limit for worker sandbox containers. Controlled via `AUDITAGENT_AGENT_SANDBOX_MEMORY_LIMIT` or alias `AUDITAGENT_SANDBOX_MEMORY`. |
| `auditagent.agent.sandbox-cpu-limit` | `2.0` | CPU allocation limit for worker sandbox containers. Controlled via `AUDITAGENT_AGENT_SANDBOX_CPU_LIMIT` or alias `AUDITAGENT_SANDBOX_CPU`. |
| `auditagent.llm.user-keys-required` | `true` | When true (default), authenticated users must supply their own LLM API key and model (BYOK). Chat and multi-agent remediation fail fast with HTTP 422 (`LLM_KEY_REQUIRED`) if not configured. Controlled via `AUDITAGENT_LLM_USER_KEYS_REQUIRED`. |
| `auditagent.llm.mode` | `user` | Execution mode (`user` for user-provided credentials, `system` for global system credentials). |
| `auditagent.llm.provider` | `openrouter` | Default LLM provider (`openrouter` or `openai-compatible`). |
| `auditagent.llm.openai.base-url` | empty | Fallback system API Base URL when `user-keys-required` is disabled. |
| `auditagent.llm.openai.api-key` | empty | Fallback system API key when `user-keys-required` is disabled. |
| `auditagent.llm.openai.model-name` | `gpt-4o` | Fallback system model name when `user-keys-required` is disabled. |
| `auditagent.llm.openai.verifier-model-name` | empty | Optional model name override for the independent patch verifier (`VERIFIER_MODEL_NAME`) in system mode; defaults to the active remediation model when blank. In BYOK/user mode, the user's optional `verifierModelName` (configured in API Provider & Key Management under Advanced Orchestration Settings) is used instead and falls back to the user's primary model, ignoring this server-level setting. |
| `compile-timeout-seconds` | 120 | Build and target-rescan process timeout. |
| `test-timeout-seconds` | 180 | Test timeout. |
| `backup-dir` | `.auditagent/backups` | Workspace-relative backups. |
| `max-file-read-lines` | 200 | Read tool cap. |
| `max-retries` | 3 | Reserved/configured retry allowance; current loop is iteration-driven. |
| `llm-call-timeout-seconds` | 120 | One model call. |
| `max-tool-result-chars` | 4000 | Tool result stored in model history. |
| `max-history-messages` | 40 | Configuration exists; durable token-budget selection is the current effective window. |
| `max-consecutive-empty-responses` | 3 | Abort threshold. |
| `llm-temperature` | 0.2 | LangChain model temperature. |
| `llm-max-output-tokens` | 4096 | LangChain output cap. |
| `sandbox-enabled` | false | Execute agent shell commands inside a Docker container. |
| `sandbox-image` | auditagent-sandbox:latest | Docker image for sandbox execution. |
| `sandbox-memory-limit` | 2g | Memory limit for sandbox containers. |
| `sandbox-cpu-limit` | 2.0 | CPU limit for sandbox containers. |
| `stateless-workspaces` | true | Reconstruct workspaces from patch bundles and delete worker clones. |

### Skills Configuration

| Property | Environment Variable | Default | Meaning |
|---|---|---|---|
| `auditagent.skills.location` | `AUDITAGENT_SKILLS_LOCATION` | `classpath:skills/` | Base location for runtime remediation skills. |
| `auditagent.skills.pattern` | `AUDITAGENT_SKILLS_PATTERN` | `classpath*:skills/**/SKILL.md` | Spring resource pattern for discovering skill playbooks. |
| `auditagent.skills.fallback-dir` | `AUDITAGENT_SKILLS_FALLBACK_DIR` | `.auditagent/skills` | Filesystem fallback directory when classpath discovery is empty. |

### TypeSafe Jev Model Configuration

| Property | Environment Variable | Default | Meaning |
|---|---|---|---|
| `auditagent.jev.enabled` | `AUDITAGENT_JEV_ENABLED` | `true` | Master switch enabling TypeSafe Jev non-autoregressive decision model integration. |
| `auditagent.jev.base-url` | `AUDITAGENT_JEV_BASE_URL` | `https://openrouter.ai/api/v1` | Jev endpoint base URL. Automatically resolves `/systemone` endpoint. |
| `auditagent.jev.api-key` | `AUDITAGENT_JEV_API_KEY` | `${OPENAI_API_KEY}` | API key for Jev calls (defaults to OpenRouter/OpenAI API key). |
| `auditagent.jev.model-name` | `AUDITAGENT_JEV_MODEL` | `typesafe/jev-1.14` | Jev model identifier on OpenRouter. |
| `auditagent.jev.timeout-ms` | `AUDITAGENT_JEV_TIMEOUT_MS` | `3000` | HTTP client read timeout in milliseconds before triggering retry/fallback. |
| `auditagent.jev.max-retries` | `AUDITAGENT_JEV_MAX_RETRIES` | `1` | Retry count for transient network or 5xx server errors. |
| `auditagent.jev.triage.enabled` | `AUDITAGENT_JEV_TRIAGE_ENABLED` | `true` | Enables post-scan pre-flight finding triage to flag false positives and test mocks. |
| `auditagent.jev.triage.confidence-threshold` | `AUDITAGENT_JEV_TRIAGE_CONFIDENCE` | `0.75` | Minimum confidence required to mark standard findings as false positives. |
| `auditagent.jev.triage.critical-confidence-threshold` | `AUDITAGENT_JEV_TRIAGE_CRITICAL_CONFIDENCE` | `0.95` | Elevated confidence required to mark HIGH severity findings as false positives. |
| `auditagent.jev.supervisor.enabled` | `AUDITAGENT_JEV_SUPERVISOR_ENABLED` | `true` | Enables fast-path multiple-choice stage routing in `SupervisorNode`. |
| `auditagent.jev.supervisor.fallback-to-chat-model` | - | `true` | Automatically falls back to standard `ChatModel` if Jev call fails or times out. |

> [!NOTE]
> The server environment variables above (`AUDITAGENT_JEV_*`) establish the baseline defaults for the application. Individual authenticated users can override Jev activation (`jevEnabled`), model name (`jevModelName`), and provide custom SystemOne endpoints or API keys within their User Profile (`UserLlmConfig`). In multi-agent remediation and triage workflows, user-configured settings take precedence over server environment defaults.

### Memory

| Property | Default | Meaning |
|---|---:|---|
| `auditagent.memory.enabled` | true | Approved-memory retrieval. Durable persistence still underlies workflows. |
| `fts-enabled` | true | DuckDB lexical FTS. |
| `retention-days` | 30 | Verbose detail retention. |
| `context-token-budget` | 12000 | Approximate prompt history. |
| `candidate-limit` | 50 | Retrieval candidates. |
| `top-k` | 8 | Memories injected. |
| `max-chat-chars` | 8000 | Persisted chat cap. |
| `max-tool-chars` | 4000 | Persisted tool cap. |
| `summarization-enabled` | true | Use LLM-based summarization for dropped context turns instead of a static notice. |
| `max-tool-output-chars` | 2000 | Maximum characters per individual tool output before aggressive truncation. |

## Run locally

### Backend and frontend hot reload

```bash
./run-dev.sh
```

- Backend: `http://localhost:8173`
- Frontend: `http://localhost:5173`
- Logs: `backend.log`, `frontend.log`

The script is Bash-oriented. On Windows, run the backend and frontend in separate PowerShell terminals.

### Backend only

Windows:

```powershell
.\mvnw.cmd spring-boot:run
```

Unix:

```bash
./mvnw spring-boot:run
```

### Frontend only

```bash
cd frontend
npm run dev
```

### Production-like local run

`run.sh` builds the frontend into Spring static resources, then starts Spring Boot.

```bash
./run.sh
```

For a deployable jar:

```bash
cd frontend
npm ci
npm run build
cd ..
./mvnw clean package
java -jar target/auditagent-2.0.0.jar
```

### Docker and Docker Compose deployment

AuditAgent provides a containerized deployment via `docker-compose.yml` that packages the application, embedded frontend, DuckDB memory persistence, and built-in scanning/remediation tools, connecting to an external or public PostgreSQL database.

#### Services defined in Compose

| Service | Image / Build | Default Port | Profile | Description |
|---|---|---|---|---|
| `auditagent` | `Dockerfile` (multi-stage) | `8173` | default | Full-stack application containing Spring Boot, static UI, and all built-in CLI tools. |
| `rabbitmq` | `rabbitmq:3-management-alpine` | `5672`, `15672` | default | Message broker providing AMQP task queues for asynchronous worker tasks and management console. |
| `frontend` | `frontend/Dockerfile.dev` | `5173` | `dev`, `frontend-dev` | Vite development server with Hot Module Replacement (HMR) proxying `/api` to the backend. |
| `sandbox` | `Dockerfile.sandbox` | - | `sandbox`, `all` | Isolated execution container (`auditagent-sandbox:latest`) used when `AUDITAGENT_SANDBOX_ENABLED=true`. |

#### Built-in tools in the container

The production `Dockerfile` builds a Debian-based container equipped with the full suite of security auditing and remediation tools:
- **Java 21 JDK**: Eclipse Temurin OpenJDK 21 for running the server and compiling/testing Java repositories.
- **Semgrep CLI**: Installed inside an isolated virtual environment (`/opt/venv`) via pip for vulnerability detection, file rescanning, and linting without modifying system Python packages.
- **Maven (`mvn`)**: Installed for compiling and running tests on Maven-based repositories.
- **Gradle (`gradle`)**: Version 8.10.2 installed for compiling and testing Gradle-based projects.
- **Python 3 & venv**: Python 3 runtime with an isolated virtual environment (`/opt/venv`) supporting Semgrep execution and auxiliary scripts.
- **Git (`git`)**: For JGit support and CLI-based workspace operations.
- **Docker CLI**: For delegating tool execution to sandboxed worker containers when enabled.
- **Curl & Jq**: Used for container healthchecks and JSON diagnostics.

#### Quick start with Docker Compose

1. **Prepare configuration**:
   ```bash
   cp .env.example .env
   ```
   Edit `.env` to configure your PostgreSQL connection parameters (`POSTGRES_HOSTNAME`, `POSTGRES_PORT`, `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_DB` or `POSTGRES_URL`), finding batch upsert size (`AUDITAGENT_DB_BATCH_SIZE=100`), RabbitMQ broker host (`RABBITMQ_HOST=rabbitmq` for Docker Compose / Dokploy on Linux instances; `RABBITMQ_HOST=localhost` only for bare-metal host development), RabbitMQ credentials (`RABBITMQ_USER`, `RABBITMQ_PASSWORD`), deployment mode (`AUDITAGENT_MODE=all|web|worker`), cross-pod event exchange (`AUDITAGENT_EVENTS_EXCHANGE=auditagent.events`), scan priority (`AUDITAGENT_SCANNER_QUEUE_PRIORITY=5`), Supabase integration and storage offloading settings (`SUPABASE_URL`, `SUPABASE_SERVICE_KEY`, `SUPABASE_STORAGE_BUCKET`, `AUDITAGENT_STORAGE_REMOTE_ENABLED=true`, `AUDITAGENT_STORAGE_TIMEOUT_SECONDS=15`), runtime remediation skills configuration (`AUDITAGENT_SKILLS_LOCATION=classpath:skills/`, `AUDITAGENT_SKILLS_PATTERN`, `AUDITAGENT_SKILLS_FALLBACK_DIR`), OpenAI/OpenRouter credentials, TypeSafe Jev triage/supervisor settings (`AUDITAGENT_JEV_*`, `AUDITAGENT_JEV_TRIAGE_CONCURRENCY=8`), and GitHub App keys.

2. **Start the application and messaging infrastructure**:
   ```bash
   docker compose up --build -d
   ```
   This starts both the RabbitMQ message broker (`ports 5672, 15672`) and AuditAgent. The backend API and web interface will be accessible at `http://localhost:8173`, and the RabbitMQ management console at `http://localhost:15672`.

3. **Start with interactive frontend development server (Vite on port 5173)**:
   ```bash
   docker compose --profile dev up --build
   ```

4. **Build the agent execution sandbox image**:
   ```bash
   docker compose --profile sandbox build
   ```

5. **View logs and check health**:
   ```bash
   docker compose logs -f auditagent
   docker compose logs -f rabbitmq
   docker compose ps
   ```

6. **Verify Queue-backed Finding Analysis & Event Logging**:
   When analyzing vulnerabilities via the web interface or `POST /api/analyze`, requests are dispatched through RabbitMQ queue `auditagent.remediation.queue` and processed by `RemediationTaskConsumer`.
   * **RabbitMQ Management Dashboard**: Navigate to `http://localhost:15672` (default user: `auditagent` / pass: `auditagent`). Under the **Queues** tab, inspect `auditagent.remediation.queue` to view active consumer channels and message throughput.
   * **PostgreSQL Event Log (`job_event_log`)**: Connect to your PostgreSQL database to inspect recorded lifecycle steps:
     ```sql
     SELECT event_id, job_id, run_id, event_type, created_at, payload_json
     FROM job_event_log
     WHERE job_id LIKE 'remed-%'
     ORDER BY created_at ASC;
     ```
     Logged events include `queued`, `workspace_prepared`, `graph_step`, `approval_ready`, and `analysis_complete`. If an execution failure occurs, `RemediationTaskConsumer` logs the failure, broadcasts an `error` event, and rejects the message with `requeue = false` via `AmqpRejectAndDontRequeueException`, dead-lettering the failed task into `auditagent.dlq` to prevent infinite redelivery loops. The web drawer allows immediate re-analysis retry once the error or `PATCH_FAILED` status is hydrated.

7. **Stop and cleanup**:
   ```bash
   docker compose down
   # To also wipe workspace and RabbitMQ volumes:
   docker compose down -v
   ```

## Validate the GitHub integration


### Configuration readiness

After startup:

```bash
curl -sS https://audit.example.com/api/auth/session
```

Before login, a configured deployment returns the equivalent of:

```json
{
  "configured": true,
  "installationUrl": "https://github.com/apps/your-auditagent-app/installations/new",
  "authenticated": false
}
```

If `configured` is false, check the App ID, client ID/secret, private key, webhook secret, and token-encryption key.

### OAuth and repository validation

1. Open `/api/auth/github/login` in a browser.
2. Confirm GitHub displays the expected App and returns to the configured callback.
3. Confirm the callback redirects to the frontend and `/api/auth/session` now reports `authenticated: true` plus a
   CSRF token.
4. Confirm the repository picker contains only installed/user-accessible repositories and branch selection works.
5. If an organization uses SAML SSO, establish the required GitHub organization session before reauthorizing.

### Publication and webhook validation

Use a disposable repository: scan a branch, remediate one finding, and observe the autonomous PR generation. Verify exactly one bot branch, one commit, and one ready-for-review PR. The finding must remain
`PR_OPEN` until merge. Merge the PR and verify the signed pull-request webhook changes it to `FIXED`.

In the GitHub App's **Advanced -> Recent deliveries** page, verify the delivery URL, `pull_request` event, and 2xx
response. Redeliver the event to confirm idempotency. A request without a valid `X-Hub-Signature-256` must be rejected.

### GitHub setup troubleshooting

| Symptom | Likely cause or action |
|---|---|
| `/api/auth/session` returns `configured: false` | One of the six required App/crypto settings is blank. |
| `incorrect_client_credentials` | Client ID/secret do not belong to the same App. |
| Login state mismatch | Callback host changed, browser rejected the state cookie, another browser initiated login, or the ten-minute state was reused/expired. A non-UTC server is supported; immediate failures should be checked against the UTC-normalized auth-expiry query and an accurate system clock. |
| `Could not authenticate GitHub App` | App ID/private key mismatch, unreadable key file, malformed PEM, or server clock skew. |
| Login works but repositories are empty | App is not installed on the repository, org access is pending, or user access was revoked. |
| Publication returns 403 or rejection | App Contents/PR permissions are missing/unapproved, the user lacks push permission, or changes touch `.github/workflows/` without the GitHub App's `Workflows: read and write` permission. |
| Webhook signature fails | GitHub and server secrets differ, or a proxy modified the raw request body. |
| Webhook never arrives | URL/TLS/network is invalid, webhook is disabled, or Pull request is not subscribed. |
| Workspace preparation fails | Ownership, disk capacity, unsafe root, or a stale workspace directory is blocking preparation. |
| Run becomes `CONFLICTED` | The remote base branch advanced; perform a fresh scan/remediation. |

## Operational lifecycle

### Startup checks

- GitHub App configured.
- DB path writable and backup policy valid.
- workspace root writable and outside sensitive paths.
- LLM model accessible.
- Semgrep executable available.
- JVM OS-temp root is short, writable by only the service identity, is a real directory rather than a symlink, and has enough space for Semgrep's per-run files.
- FTS availability expected; metadata fallback is acceptable if intentionally offline.
- frontend origin/callback match public HTTPS URLs.

### Runtime monitoring

Monitor:

- application startup/migration logs;
- authentication and permission failures;
- scan start, heartbeat, duration, timeout, and Semgrep non-0/1 exits;
- model timeouts and empty responses;
- build/test timeouts;
- `CONFLICTED` and `PUBLISH_FAILED` runs;
- webhook signature/replay/processing failures;
- workspace cleanup and disk use;
- stale `aa-*` entries beneath the service identity's OS-temp root, which indicate abnormal scanner/temp cleanup;
- DB file growth and retention cleanup;
- FTS `last_result`.

When recovering an instance running the older sequential-stream scanner, stop the backend before terminating its Semgrep child tree. Killing only Semgrep can let the old backend save a false empty success. After the backend has stopped, terminate the remaining explicit Semgrep descendants, clean only the affected managed `scan-<UUID>` workspace through the workspace-root safety checks, deploy/restart, and run a fresh scan.



**Custom Metrics:**
- `ai.tokens.consumed` (Counter): Tracks total model tokens consumed, tagged by `model` dynamically resolved from configuration (e.g., `claude-3.5-sonnet` instead of static framework identifiers).
- `findings.resolved` (Counter): Tracks successful resolution events based on merged PRs, tagged by vulnerability `type`.

Actuator is present, but database health is disabled in configuration. Add deployment-specific readiness checks rather than assuming process liveness means functional readiness.

### Backup and recovery

Back up:

- PostgreSQL database backup;
- DuckDB file;
- `AUDITAGENT_TOKEN_ENCRYPTION_KEY` in a separate secret manager;
- GitHub App private key and configuration.

The PostgreSQL database and encryption key must be recoverable together to refresh user authorizations. Managed workspaces are temporary; interrupted unpublished runs may require the matching workspace, so avoid deleting the root while runs are recoverable.

### Workspace cleanup

Normal scan workspaces are removed after completion. Remediation workspaces remain only while review/retry/recovery needs them. Periodically identify orphan directories only after reconciling against active `run_publications`. Do not bulk-delete the configured root without that check.

Each scan also creates a short `aa-*` directory directly under `java.io.tmpdir`. Normal completion, scan failure, timeout, and interruption all attempt to terminate observed Semgrep descendants before deleting that exact validated directory. If a crash leaves one behind, first stop or identify the owning backend/descendant process; then remove only the explicit stale `aa-*` child after confirming it belongs to an inactive scan. Never bulk-delete the OS-temp root.

### Token and key rotation

- GitHub App private key: create an additional key, deploy it, validate installation-token generation, then revoke the
  old key. Never revoke the only working key before deployment verification.
- Client secret: generate a replacement, deploy it, validate a new OAuth login and refresh, then revoke the old one.
- Webhook secret: coordinate the GitHub and server update in a maintenance window. The current implementation accepts
  only one webhook secret, so there is no dual-secret overlap.
- Token encryption key: current code has no multi-key re-encryption workflow. Rotating it without migrating ciphertext
  invalidates stored OAuth authorizations; implement versioned re-encryption or deliberately require all users to
  reauthenticate. Preserve unrelated audit/history records.
- Installation tokens: no manual rotation is needed; they are requested just in time, remain memory-only, and GitHub
  expires them after one hour.
- User access tokens: keep expiration enabled; the backend refreshes them while the stored refresh token remains valid.

## Dependency and build notes

- LangGraph4j (`1.9.5`) provides the graph-based orchestration and requires Java 17+.
- LangChain4j (`1.22.0`) and `langchain4j-open-ai` are included to support OpenRouter, Gemini, and other OpenAI-compatible API proxies.
- `async-generator-5.0.0` provides async streaming compatibility for the graph engine.
- Spring Boot 4 and LangChain4j 1.22.0 provide unified AI client integration without dual-framework fragmentation.
- JUnit BOM is pinned to JUnit 6 for Spring Framework 7 compatibility.
- Frontend build empties the static output directory.
- Generated static assets are intentionally tracked/allowed by `.gitignore`.
- DuckDB FTS may attempt extension installation, requiring network/filesystem support the first time.

## Production hardening

- HTTPS only.
- dedicated runtime user;
- container/VM sandbox for repository processes;
- read-only application image;
- narrowly writable DB and workspace mounts;
- egress policy;
- resource quotas;
- centralized secret-safe logs;
- reverse-proxy SSE timeouts;
- DB backup and restore drills;
- GitHub webhook delivery monitoring;
- dependency and Semgrep update process.
