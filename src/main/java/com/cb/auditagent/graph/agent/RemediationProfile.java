package com.cb.auditagent.graph.agent;

import com.cb.auditagent.domain.Severity;
import com.cb.auditagent.domain.Vulnerability;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Adaptive remediation execution profiles used to prune unnecessary review stages
 * based on finding severity and vulnerability pattern complexity.
 */
public enum RemediationProfile {

    FAST_PATH(
            3,
            List.of(AgentStage.PLANNING, AgentStage.ROOT_CAUSE, AgentStage.POST_FIX)
    ),

    STANDARD_AUDIT(
            7,
            List.of(
                    AgentStage.PLANNING,
                    AgentStage.DISCOVERY,
                    AgentStage.SECURITY,
                    AgentStage.DATA_FLOW,
                    AgentStage.ROOT_CAUSE,
                    AgentStage.POST_FIX
            )
    ),

    DEEP_AUDIT(
            25,
            List.of(AgentStage.values())
    );

    private final int executionBudgetHops;
    private final List<AgentStage> targetStages;
    private final Set<AgentStage> stageSet;
    private final List<String> targetStageNames;

    RemediationProfile(int executionBudgetHops, List<AgentStage> targetStages) {
        this.executionBudgetHops = executionBudgetHops;
        this.targetStages = Collections.unmodifiableList(targetStages);
        this.stageSet = Collections.unmodifiableSet(EnumSet.copyOf(targetStages));
        this.targetStageNames = targetStages.stream().map(AgentStage::name).toList();
    }

    public int getExecutionBudgetHops() {
        return executionBudgetHops;
    }

    public List<AgentStage> getTargetStages() {
        return targetStages;
    }

    public List<String> getTargetStageNames() {
        return targetStageNames;
    }

    public boolean allowsStage(AgentStage stage) {
        return stage != null && stageSet.contains(stage);
    }

    public boolean allowsStage(String stageName) {
        if (stageName == null || stageName.isBlank()) {
            return false;
        }
        return targetStageNames.contains(stageName.trim().toUpperCase(Locale.ROOT));
    }

    /**
     * Classifies a vulnerability into the optimal execution profile.
     *
     * @param vuln finding to classify (may be null)
     * @return selected {@link RemediationProfile}
     */
    public static RemediationProfile classify(Vulnerability vuln) {
        if (vuln == null) {
            return STANDARD_AUDIT;
        }

        String combined = buildCombinedSignalText(vuln);
        Severity severity = vuln.getSeverity();

        if (containsAny(combined, "critical")) {
            return DEEP_AUDIT;
        }

        if (severity == Severity.HIGH) {
            return DEEP_AUDIT;
        }

        if (severity == Severity.LOW || severity == Severity.INFO) {
            return FAST_PATH;
        }

        if (containsAny(combined,
                "concurrency", "race condition", "deadlock", "thread-safe", "thread safety",
                "cryptograph", "weak cipher", "encryption", "architectur",
                "deserializ", "authentication bypass", "privilege escalation")) {
            return DEEP_AUDIT;
        }

        if (severity == Severity.MEDIUM) {
            return STANDARD_AUDIT;
        }

        if (containsAny(combined,
                "syntax", "lint", "formatting", "style", "unused",
                "null check", "null-check", "nullpointer", "typo")) {
            return FAST_PATH;
        }

        return STANDARD_AUDIT;
    }

    public static RemediationProfile fromName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return RemediationProfile.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String buildCombinedSignalText(Vulnerability vuln) {
        StringBuilder sb = new StringBuilder();
        if (vuln.getVulnType() != null) {
            sb.append(vuln.getVulnType()).append(' ');
        }
        if (vuln.getRuleId() != null) {
            sb.append(vuln.getRuleId()).append(' ');
        }
        if (vuln.getDescription() != null) {
            sb.append(vuln.getDescription());
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String needle : needles) {
            if (haystack.contains(needle)) {
                return true;
            }
        }
        return false;
    }
}
