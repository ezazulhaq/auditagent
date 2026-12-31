package com.cb.auditagent.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;
import java.util.Objects;

/**
 * Structured verdict produced by the fresh-context independent verifier node
 * before a remediation patch proceeds to AWAITING_APPROVAL.
 */
public record VerifierVerdict(
        String verdict,
        List<String> reasons,
        int attempt,
        int maxAttempts,
        boolean diffTruncated,
        String modelName) {

    public static final String VERIFICATION_KIND = "INDEPENDENT_VERIFIER";
    public static final String PASS = "PASS";
    public static final String FAIL = "FAIL";
    public static final String UNAVAILABLE = "UNAVAILABLE";
    public static final String SKIPPED = "SKIPPED";

    public VerifierVerdict {
        verdict = verdict != null ? verdict : UNAVAILABLE;
        reasons = reasons == null ? List.of() : reasons.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        attempt = Math.max(0, attempt);
        maxAttempts = Math.max(1, maxAttempts);
    }

    @JsonIgnore
    public boolean isPass() {
        return PASS.equalsIgnoreCase(verdict);
    }

    @JsonIgnore
    public boolean isFail() {
        return FAIL.equalsIgnoreCase(verdict);
    }

    @JsonIgnore
    public boolean isUnavailable() {
        return UNAVAILABLE.equalsIgnoreCase(verdict);
    }
}
