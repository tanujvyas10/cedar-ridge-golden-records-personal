package com.cedarridge.golden.merge;

import com.cedarridge.golden.merge.GoldenMember.Priority;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PriorityScorerTest {

    private static final LocalDate AS_OF = LocalDate.parse("2026-12-10");

    private static Priority score(double risk, int gaps, String lastContact, String outcome, boolean dialable) {
        return PriorityScorer.score(false, List.of(), risk, gaps,
                lastContact == null ? null : Instant.parse(lastContact), outcome, dialable, AS_OF);
    }

    @Test
    void higherRiskMoreGapsAndStalerContactRankHigher() {
        double base = score(1.0, 1, "2026-12-01T00:00:00Z", "reached", true).score();
        assertThat(score(3.0, 1, "2026-12-01T00:00:00Z", "reached", true).score()).isGreaterThan(base);
        assertThat(score(1.0, 3, "2026-12-01T00:00:00Z", "reached", true).score()).isGreaterThan(base);
        assertThat(score(1.0, 1, "2026-09-01T00:00:00Z", "reached", true).score()).isGreaterThan(base);
    }

    @Test
    void neverContactedGetsMaximumRecencyAndRecencyIsCapped() {
        double never = score(1.0, 1, null, null, true).score();
        double veryStale = score(1.0, 1, "2025-01-01T00:00:00Z", "reached", true).score();
        assertThat(never).isEqualTo(veryStale);
    }

    @Test
    void scoreIsComputedAgainstAsOfDateNotWallClock() {
        // 9 days before as-of -> 3 recency points; 10 risk + 8 gap points.
        assertThat(score(1.0, 1, "2026-12-01T00:00:00Z", "reached", true).score()).isEqualTo(21.0);
    }

    @Test
    void suggestedActionReflectsPhoneQuality() {
        assertThat(score(1, 1, null, null, false).suggestedAction()).isEqualTo("find_contact_info");
        assertThat(score(1, 1, "2026-12-01T00:00:00Z", "wrong_number", true).suggestedAction()).isEqualTo("verify_phone");
        assertThat(score(1, 1, "2026-12-01T00:00:00Z", "voicemail", true).suggestedAction()).isEqualTo("call");
    }

    @Test
    void doNotContactHasNoScore() {
        Priority p = PriorityScorer.score(true, List.of("deceased"), 4.0, 3, null, null, true, AS_OF);
        assertThat(p.score()).isNull();
        assertThat(p.suggestedAction()).isEqualTo("do_not_contact");
    }
}
