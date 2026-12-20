package com.cedarridge.golden.merge;

import com.cedarridge.golden.merge.GoldenMember.Priority;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Explainable additive score. Recency is measured against the export's as-of date,
 * not the wall clock, so the same data always produces the same ranking.
 */
public final class PriorityScorer {

    static final double RISK_WEIGHT = 10.0;
    static final double GAP_POINTS = 8.0;
    static final double NEVER_CONTACTED_POINTS = 30.0;
    static final int RECENCY_CAP_DAYS = 90;

    private PriorityScorer() {
    }

    public static Priority score(boolean doNotContact, List<String> doNotContactReasons, double riskScore,
                                 int openGapCount, Instant lastContactAt, String lastContactOutcome,
                                 boolean phoneDialable, LocalDate asOf) {
        if (doNotContact) {
            return new Priority(null, List.of("excluded: " + String.join(", ", doNotContactReasons)), "do_not_contact");
        }
        List<String> reasons = new ArrayList<>();
        double riskPoints = riskScore * RISK_WEIGHT;
        reasons.add("risk_score %.2f (+%.1f)".formatted(riskScore, riskPoints));

        double gapPoints = openGapCount * GAP_POINTS;
        reasons.add("%d open gap(s) (+%.1f)".formatted(openGapCount, gapPoints));

        double recencyPoints;
        if (lastContactAt == null) {
            recencyPoints = NEVER_CONTACTED_POINTS;
            reasons.add("no valid contact on record (+%.1f)".formatted(recencyPoints));
        } else {
            long days = Math.max(0, ChronoUnit.DAYS.between(lastContactAt.atZone(ZoneOffset.UTC).toLocalDate(), asOf));
            recencyPoints = Math.min(days, RECENCY_CAP_DAYS) / 3.0;
            reasons.add("last contact %d day(s) before as-of (+%.1f)".formatted(days, recencyPoints));
        }

        double score = Math.round((riskPoints + gapPoints + recencyPoints) * 100.0) / 100.0;
        String action;
        if (!phoneDialable) {
            action = "find_contact_info";
        } else if ("wrong_number".equals(lastContactOutcome)) {
            action = "verify_phone";
        } else {
            action = "call";
        }
        return new Priority(score, reasons, action);
    }
}
