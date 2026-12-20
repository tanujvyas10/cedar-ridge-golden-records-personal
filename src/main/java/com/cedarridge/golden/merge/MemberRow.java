package com.cedarridge.golden.merge;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/** One validated, normalized row from a member export. */
public record MemberRow(
        String memberId,
        LocalDate snapshotDate,
        String firstName,
        String lastName,
        String sex,
        Integer birthYear,
        String preferredLanguage,
        String phoneE164,
        String careManager,
        double riskScore,
        List<String> openGaps,
        Instant lastContactAt,
        String lastContactOutcome,
        OptOut optOut,
        LocalDate deceasedDate,
        Set<String> dataQualityFlags,
        String rowHash) {

    public enum OptOut { OPTED_OUT, NOT_OPTED_OUT, UNRECORDED }
}
