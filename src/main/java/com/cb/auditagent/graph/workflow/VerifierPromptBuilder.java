package com.cb.auditagent.graph.workflow;

import com.cb.auditagent.domain.VerifierVerdict;
import com.cb.auditagent.domain.Vulnerability;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Builds the strictly isolated prompt for the independent patch verifier and parses its structured verdict.
 *
 * <p>By signature design, {@link #buildUserPrompt} accepts only the deterministic finding,
 * the unified diff, and deterministic verification/test results — never remediation-agent
 * reasoning, final summaries, trajectories, or conversation history.</p>
 */
public class VerifierPromptBuilder {

    public static final Set<String> ALLOWED_EVIDENCE_KINDS = Set.of(
            "BUILD",
            "RESCAN",
            "TEST",
            "LINTER",
            "STATIC_ANALYSIS");

    private static final int MAX_EVIDENCE_CHARS_PER_KIND = 4000;
    private static final String TRUNCATION_VERDICT_REASON =
            "Unified diff was truncated before verification; human reviewer should inspect the full diff.";

    private final ObjectMapper objectMapper;

    public VerifierPromptBuilder(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /**
     * Deterministic test and verification signals supplied to the independent verifier.
     */
    public record VerifierTestResults(
            boolean compilePassed,
            boolean rescanPassed,
            boolean testsPassed,
            boolean testsAttempted,
            Map<String, String> evidenceByKind) {

        public VerifierTestResults {
            evidenceByKind = filterAllowedEvidence(evidenceByKind);
        }

        private static Map<String, String> filterAllowedEvidence(Map<String, String> raw) {
            if (raw == null || raw.isEmpty()) {
                return Map.of();
            }
            Map<String, String> filtered = new LinkedHashMap<>();
            for (String kind : List.of("BUILD", "RESCAN", "TEST", "LINTER", "STATIC_ANALYSIS")) {
                String value = raw.get(kind);
                if (value != null && !value.isBlank()) {
                    String trimmed = value.trim();
                    if (trimmed.length() > MAX_EVIDENCE_CHARS_PER_KIND) {
                        trimmed = trimmed.substring(0, MAX_EVIDENCE_CHARS_PER_KIND) + "\n... [evidence truncated]";
                    }
                    filtered.put(kind, trimmed);
                }
            }
            return Map.copyOf(filtered);
        }
    }

    public String buildSystemPrompt() {
        return """
                You are an independent, skeptical security code reviewer.
                You are evaluating a proposed patch WITHOUT access to the author's reasoning.
                Judge ONLY from the provided security finding, unified git diff, and deterministic build/rescan/test results.

                Evaluate two criteria with concrete evidence from the diff and test output:
                1. **Closes the finding**: Does the patch genuinely eliminate the root cause of the reported vulnerability rather than hiding, suppressing, or bypassing the scanner?
                2. **Blast radius**: Does the patch avoid unrelated modifications, weakened security controls, broken behavior, or newly introduced attack surface?

                Respond ONLY with a single JSON object matching this exact schema (no prose outside JSON):
                {
                  "verdict": "PASS" | "FAIL",
                  "reasons": ["concise evidence-backed reason 1", "concise evidence-backed reason 2"]
                }

                Return "FAIL" if:
                - The vulnerability is not actually fixed or can still be exploited.
                - The fix only suppresses/comments out/bypasses the scanner rule.
                - The diff weakens security controls, introduces a new vulnerability, or makes risky unrelated changes.
                - The build/rescan failed with evidence showing the patch is incomplete or unsafe.

                Return "PASS" only when the patch clearly closes the finding and keeps blast radius minimal and safe.
                """;
    }

    public String buildUserPrompt(
            Vulnerability finding,
            String unifiedDiff,
            boolean diffTruncated,
            VerifierTestResults testResults) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Security Finding\n");
        if (finding != null) {
            sb.append("- **ID**: ").append(safe(finding.getId(), "unknown")).append("\n");
            sb.append("- **Rule / Type**: ").append(safe(finding.getVulnType(), "unknown")).append("\n");
            sb.append("- **Severity**: ").append(finding.getSeverity() != null ? finding.getSeverity().name() : "UNKNOWN").append("\n");
            sb.append("- **File**: ").append(safe(finding.getFilePath(), "unknown")).append("\n");
            sb.append("- **Line**: ").append(finding.getLineNumber()).append("\n");
            sb.append("- **Language**: ").append(safe(finding.getLanguage(), "unknown")).append("\n");
            sb.append("- **Description**: ").append(safe(finding.getDescription(), "none")).append("\n");
            if (finding.getCodeSnippet() != null && !finding.getCodeSnippet().isBlank()) {
                String lang = Optional.ofNullable(finding.getLanguage()).orElse("").toLowerCase(Locale.ROOT);
                sb.append("- **Reported Code Snippet**:\n```").append(lang).append("\n")
                        .append(finding.getCodeSnippet()).append("\n```\n");
            }
        } else {
            sb.append("- Finding metadata unavailable.\n");
        }

        sb.append("\n## Deterministic Verification Results\n");
        if (testResults != null) {
            sb.append("- **Compile Passed**: ").append(testResults.compilePassed()).append("\n");
            sb.append("- **Rescan Passed**: ").append(testResults.rescanPassed()).append("\n");
            sb.append("- **Tests Attempted**: ").append(testResults.testsAttempted()).append("\n");
            sb.append("- **Tests Passed**: ").append(testResults.testsPassed()).append("\n");
            if (!testResults.evidenceByKind().isEmpty()) {
                sb.append("\n### Tool Output Evidence\n");
                for (Map.Entry<String, String> entry : testResults.evidenceByKind().entrySet()) {
                    sb.append("- **").append(entry.getKey()).append("**:\n```\n")
                            .append(entry.getValue()).append("\n```\n");
                }
            }
        } else {
            sb.append("- No deterministic test results recorded.\n");
        }

        sb.append("\n## Proposed Unified Diff\n");
        if (diffTruncated) {
            sb.append("> WARNING: The unified diff was truncated due to size limits. ")
                    .append("Flag any unverified risk explicitly in your reasons.\n\n");
        }
        sb.append("```diff\n");
        sb.append(unifiedDiff != null ? unifiedDiff : "");
        sb.append("\n```\n");

        return sb.toString();
    }

    public VerifierVerdict parseVerdict(
            String rawResponse,
            int attempt,
            int maxAttempts,
            boolean diffTruncated,
            String modelName) {
        if (rawResponse == null || rawResponse.isBlank()) {
            return unavailable("Verifier returned an empty response.", attempt, maxAttempts, diffTruncated, modelName);
        }

        String jsonCandidate = extractJsonObject(rawResponse);
        if (jsonCandidate == null) {
            return unavailable("Verifier response did not contain a valid JSON verdict object.",
                    attempt, maxAttempts, diffTruncated, modelName);
        }

        try {
            JsonNode root = objectMapper.readTree(jsonCandidate);
            String rawVerdict = root.path("verdict").asText("").trim().toUpperCase(Locale.ROOT);
            if (!VerifierVerdict.PASS.equals(rawVerdict) && !VerifierVerdict.FAIL.equals(rawVerdict)) {
                return unavailable("Verifier returned unrecognized verdict: " + rawVerdict,
                        attempt, maxAttempts, diffTruncated, modelName);
            }

            List<String> reasons = new ArrayList<>();
            JsonNode reasonsNode = root.path("reasons");
            if (reasonsNode.isArray()) {
                for (JsonNode item : reasonsNode) {
                    if (item != null && !item.isNull()) {
                        String text = item.asText("").trim();
                        if (!text.isEmpty()) {
                            reasons.add(text);
                        }
                    }
                }
            } else if (reasonsNode.isTextual() && !reasonsNode.asText("").isBlank()) {
                reasons.add(reasonsNode.asText("").trim());
            }

            if (reasons.isEmpty()) {
                reasons.add(VerifierVerdict.PASS.equals(rawVerdict)
                        ? "Verifier confirmed the patch addresses the finding without widening blast radius."
                        : "Verifier rejected the patch without providing detailed reasons.");
            }
            if (diffTruncated) {
                reasons.add(TRUNCATION_VERDICT_REASON);
            }

            return new VerifierVerdict(rawVerdict, reasons, attempt, maxAttempts, diffTruncated, modelName);
        } catch (Exception e) {
            return unavailable("Failed to parse verifier JSON verdict: " + e.getMessage(),
                    attempt, maxAttempts, diffTruncated, modelName);
        }
    }

    public VerifierVerdict unavailable(
            String reason,
            int attempt,
            int maxAttempts,
            boolean diffTruncated,
            String modelName) {
        List<String> reasons = new ArrayList<>();
        reasons.add(reason != null && !reason.isBlank() ? reason : "Independent verifier was unavailable.");
        if (diffTruncated) {
            reasons.add(TRUNCATION_VERDICT_REASON);
        }
        return new VerifierVerdict(VerifierVerdict.UNAVAILABLE, reasons, attempt, maxAttempts, diffTruncated, modelName);
    }

    private String extractJsonObject(String raw) {
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            int lastFence = trimmed.lastIndexOf("```");
            if (firstNewline >= 0 && lastFence > firstNewline) {
                trimmed = trimmed.substring(firstNewline + 1, lastFence).trim();
            }
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return trimmed.substring(start, end + 1);
        }
        return null;
    }

    private String safe(String value, String fallback) {
        return value != null && !value.isBlank() ? value : fallback;
    }
}
