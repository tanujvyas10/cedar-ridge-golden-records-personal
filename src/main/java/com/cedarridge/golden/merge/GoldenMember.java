package com.cedarridge.golden.merge;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record GoldenMember(
        String goldenId,
        List<String> sourceMemberIds,
        LocalDate asOf,
        String firstName,
        String lastName,
        String sex,
        Integer birthYear,
        String preferredLanguage,
        String phone,
        String careManager,
        double riskScore,
        List<String> openGaps,
        Instant lastContactAt,
        String lastContactOutcome,
        Contactability contactability,
        Priority priority,
        List<ClaimRow> recentClaims,
        List<Conflict> conflicts,
        Set<String> dataQualityFlags,
        Map<String, String> provenance,
        List<String> sourceRowHashes) {

    public record Contactability(boolean doNotContact, List<String> reasons, boolean phoneDialable) {
    }

    /** Null score means the member is excluded from worklists. */
    public record Priority(Double score, List<String> reasons, String suggestedAction) {
    }

    public record Conflict(String field, Map<String, Object> valuesByMemberId, String resolution) {
    }
}
