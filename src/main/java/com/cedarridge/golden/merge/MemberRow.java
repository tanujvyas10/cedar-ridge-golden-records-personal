package com.cedarridge.golden.merge;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/** One validated, normalized row from a member export (any source schema version). */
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
        String rowHash,
        String schemaVersion) {

    public static final String V1 = "v1";
    public static final String V2 = "v2";

    public enum OptOut { OPTED_OUT, NOT_OPTED_OUT, UNRECORDED }

    /** v1 rows (the original export). */
    public MemberRow(String memberId, LocalDate snapshotDate, String firstName, String lastName, String sex,
                     Integer birthYear, String preferredLanguage, String phoneE164, String careManager,
                     double riskScore, List<String> openGaps, Instant lastContactAt, String lastContactOutcome,
                     OptOut optOut, LocalDate deceasedDate, Set<String> dataQualityFlags, String rowHash) {
        this(memberId, snapshotDate, firstName, lastName, sex, birthYear, preferredLanguage, phoneE164, careManager,
                riskScore, openGaps, lastContactAt, lastContactOutcome, optOut, deceasedDate, dataQualityFlags, rowHash, V1);
    }

    public MemberRow withSchemaVersion(String version) {
        return new MemberRow(memberId, snapshotDate, firstName, lastName, sex, birthYear, preferredLanguage, phoneE164,
                careManager, riskScore, openGaps, lastContactAt, lastContactOutcome, optOut, deceasedDate,
                dataQualityFlags, rowHash, version);
    }
}
