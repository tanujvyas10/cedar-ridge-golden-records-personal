package com.cedarridge.golden.merge;

import com.cedarridge.golden.merge.MemberRow.OptOut;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class MergeEngineTest {

    private static final LocalDate SNAPSHOT = LocalDate.parse("2026-12-10");
    private final MergeEngine engine = new MergeEngine();

    private static MemberRow row(String id, String first, String last, int birthYear, String phone, String cm,
                                 double risk, List<String> gaps, String lastContact, OptOut optOut) {
        return new MemberRow(id, SNAPSHOT, first, last, "F", birthYear, "en", phone, cm, risk, gaps,
                lastContact == null ? null : OffsetDateTime.parse(lastContact).toInstant(), lastContact == null ? null : "voicemail",
                optOut, null, Set.of(), "hash-" + id);
    }

    private static MemberRow kate() {
        return row("SYN-M-070894", "Kate", "Ibarra", 1953, "+14045550120", "Jackson D.", 0.57,
                List.of("EED", "COL-E"), "2026-09-07T12:31:00-05:00", OptOut.NOT_OPTED_OUT);
    }

    private static MemberRow katherine() {
        return row("SYN-M-206419", "Katherine", "Ibarra", 1953, "+14045550120", "Alvarez R.", 0.57,
                List.of("EED", "COL-E", "GSD"), "2026-09-07T17:31:00Z", OptOut.UNRECORDED);
    }

    @Test
    void mergesNicknameDuplicatesIntoOneGoldenRecord() {
        List<GoldenMember> goldens = engine.merge(List.of(kate(), katherine()), List.of(), List.of());

        assertThat(goldens).hasSize(1);
        GoldenMember g = goldens.getFirst();
        assertThat(g.goldenId()).isEqualTo("SYN-M-070894");
        assertThat(g.sourceMemberIds()).containsExactly("SYN-M-070894", "SYN-M-206419");
        assertThat(g.firstName()).isEqualTo("Katherine");
        assertThat(g.openGaps()).containsExactly("COL-E", "EED", "GSD");
        assertThat(g.dataQualityFlags()).contains("merged_duplicate_member_ids");
        assertThat(g.conflicts()).extracting(GoldenMember.Conflict::field)
                .contains("first_name", "care_manager", "open_gaps");
    }

    @Test
    void doesNotMergeSiblingsSharingPhoneAndBirthYear() {
        MemberRow rosa = row("SYN-M-530524", "Rosa", "Escobedo", 1977, "+14045550152", "Jackson D.", 1.64,
                List.of("GSD"), null, OptOut.UNRECORDED);
        MemberRow imani = row("SYN-M-462851", "Imani", "Escobedo", 1977, "+14045550152", "Brooks T.", 2.39,
                List.of("EED"), null, OptOut.NOT_OPTED_OUT);

        assertThat(engine.merge(List.of(rosa, imani), List.of(), List.of())).hasSize(2);
    }

    @Test
    void doesNotMergeWithoutAValidPhone() {
        MemberRow a = row("SYN-M-1", "Stan", "Juarez", 1948, null, "Dube N.", 2.76, List.of("COL-E"), null, OptOut.UNRECORDED);
        MemberRow b = row("SYN-M-2", "Stanley", "Juarez", 1948, null, "Farouk S.", 2.76, List.of("COL-E"), null, OptOut.UNRECORDED);

        assertThat(engine.merge(List.of(a, b), List.of(), List.of())).hasSize(2);
    }

    @Test
    void resultIsIndependentOfArrivalOrder() {
        List<MemberRow> rows = new ArrayList<>(List.of(kate(), katherine(),
                row("SYN-M-1", "Ana", "Zamora", 1970, "+14045550165", "Engström K.", 2.73, List.of("COL-E"),
                        "2026-11-10T20:09:00Z", OptOut.NOT_OPTED_OUT)));
        List<OutcomeEvent> outcomes = List.of(
                new OutcomeEvent("SYN-M-206419", Instant.parse("2026-12-01T10:00:00Z"), "reached"),
                new OutcomeEvent("SYN-M-1", Instant.parse("2026-11-01T10:00:00Z"), "no_answer"));
        List<GoldenMember> expected = engine.merge(rows, outcomes, List.of());

        Random random = new Random(42);
        for (int i = 0; i < 20; i++) {
            Collections.shuffle(rows, random);
            List<OutcomeEvent> shuffled = new ArrayList<>(outcomes);
            Collections.shuffle(shuffled, random);
            assertThat(engine.merge(rows, shuffled, List.of())).isEqualTo(expected);
        }
    }

    @Test
    void lastContactUsesEventTimeAcrossOffsetsNotArrivalOrder() {
        MemberRow utc = row("SYN-M-1", "Leo", "Ortiz", 1960, "+14045550100", "Dube N.", 1, List.of(),
                "2026-10-01T22:00:00Z", OptOut.NOT_OPTED_OUT);
        // 2026-10-01T20:00-06:00 is 02:00Z on Oct 2, so it is the later event even though it "looks" earlier as text.
        OutcomeEvent laterInstant = new OutcomeEvent("SYN-M-1",
                OffsetDateTime.parse("2026-10-01T20:00:00-06:00").toInstant(), "reached");
        OutcomeEvent staleArrival = new OutcomeEvent("SYN-M-1", Instant.parse("2026-09-01T00:00:00Z"), "wrong_number");

        GoldenMember g = engine.merge(List.of(utc), List.of(laterInstant, staleArrival), List.of()).getFirst();

        assertThat(g.lastContactAt()).isEqualTo(Instant.parse("2026-10-02T02:00:00Z"));
        assertThat(g.lastContactOutcome()).isEqualTo("reached");
    }

    @Test
    void optOutOnAnyDuplicateMakesTheGoldenRecordDoNotContact() {
        MemberRow optedOut = row("SYN-M-206419", "Katherine", "Ibarra", 1953, "+14045550120", "Alvarez R.", 0.57,
                List.of("GSD"), null, OptOut.OPTED_OUT);

        GoldenMember g = engine.merge(List.of(kate(), optedOut), List.of(), List.of()).getFirst();

        assertThat(g.contactability().doNotContact()).isTrue();
        assertThat(g.contactability().reasons()).containsExactly("outreach_opt_out");
        assertThat(g.priority().score()).isNull();
        assertThat(g.priority().suggestedAction()).isEqualTo("do_not_contact");
    }

    @Test
    void optedOutOutcomeAndDeceasedDateBothBlockContact() {
        MemberRow deceased = new MemberRow("SYN-M-9", SNAPSHOT, "Al", "Bo", "M", 1940, "en", "+14045550111", "Dube N.",
                3, List.of("EED"), null, null, OptOut.NOT_OPTED_OUT, LocalDate.parse("2026-11-01"), Set.of(), "h9");
        MemberRow alive = row("SYN-M-8", "Cy", "Do", 1950, "+14045550112", "Dube N.", 1, List.of(), null, OptOut.NOT_OPTED_OUT);
        OutcomeEvent optOut = new OutcomeEvent("SYN-M-8", Instant.parse("2026-12-01T10:00:00Z"), OutcomeEvent.OPTED_OUT);

        List<GoldenMember> goldens = engine.merge(List.of(deceased, alive), List.of(optOut), List.of());

        assertThat(goldens).allSatisfy(g -> assertThat(g.contactability().doNotContact()).isTrue());
        assertThat(goldens.get(0).contactability().reasons()).containsExactly("outreach_opt_out");
        assertThat(goldens.get(1).contactability().reasons()).containsExactly("deceased");
    }

    @Test
    void newerSnapshotWinsForAttributesRegardlessOfOrder() {
        MemberRow old = row("SYN-M-1", "Ana", "Zamora", 1970, "+14045550165", "Dube N.", 1.0, List.of("COL-E"), null, OptOut.NOT_OPTED_OUT);
        MemberRow newer = new MemberRow("SYN-M-1", SNAPSHOT.plusDays(7), "Ana", "Zamora", "F", 1970, "en", "+14045550165",
                "Brooks T.", 2.0, List.of(), null, null, OptOut.NOT_OPTED_OUT, null, Set.of(), "hash-newer");

        GoldenMember a = engine.merge(List.of(old, newer), List.of(), List.of()).getFirst();
        GoldenMember b = engine.merge(List.of(newer, old), List.of(), List.of()).getFirst();

        assertThat(a).isEqualTo(b);
        assertThat(a.careManager()).isEqualTo("Brooks T.");
        assertThat(a.riskScore()).isEqualTo(2.0);
        assertThat(a.openGaps()).isEmpty();
        assertThat(a.asOf()).isEqualTo(SNAPSHOT.plusDays(7));
    }

    @Test
    void sameInstantInDifferentOffsetsIsATieResolvedByLowestIdInAnyOrder() {
        MemberRow stan = row("SYN-M-371404", "Stan", "Juarez", 1948, "+14045550125", "Dube N.", 2.76,
                List.of("COL-E"), "2026-09-27T22:34:00Z", OptOut.UNRECORDED);
        MemberRow stanley = row("SYN-M-064905", "Stanley", "Juarez", 1948, "+14045550125", "Farouk S.", 2.76,
                List.of("COL-E"), "2026-09-27T16:34:00-06:00", OptOut.UNRECORDED);

        GoldenMember a = engine.merge(List.of(stan, stanley), List.of(), List.of()).getFirst();
        GoldenMember b = engine.merge(List.of(stanley, stan), List.of(), List.of()).getFirst();

        assertThat(a).isEqualTo(b);
        assertThat(a.goldenId()).isEqualTo("SYN-M-064905");
        assertThat(a.careManager()).isEqualTo("Farouk S.");
        assertThat(a.provenance()).containsEntry("care_manager", "SYN-M-064905");
        assertThat(a.lastContactAt()).isEqualTo(Instant.parse("2026-09-27T22:34:00Z"));
        GoldenMember.Conflict cm = a.conflicts().stream().filter(c -> c.field().equals("care_manager")).findFirst().orElseThrow();
        assertThat(cm.valuesByMemberId()).containsEntry("SYN-M-064905", "Farouk S.").containsEntry("SYN-M-371404", "Dube N.");
    }

    @Test
    void claimsAttachToTheMergedRecordAndNeverCloseGaps() {
        ClaimRow eyeExam = new ClaimRow("SYN-M-206419", "EYE-EXAM", LocalDate.parse("2026-11-20"),
                LocalDate.parse("2026-12-05"), "informational");

        GoldenMember g = engine.merge(List.of(kate(), katherine()), List.of(), List.of(eyeExam)).getFirst();

        assertThat(g.recentClaims()).containsExactly(eyeExam);
        assertThat(g.openGaps()).containsExactly("COL-E", "EED", "GSD");
    }

    @Test
    void laterContactOutcomeNeverReversesAnOptOut() {
        MemberRow member = row("SYN-M-1", "Ana", "Zamora", 1970, "+14045550165", "Dube N.", 2, List.of("EED"),
                null, OptOut.NOT_OPTED_OUT);
        List<OutcomeEvent> outcomes = List.of(
                new OutcomeEvent("SYN-M-1", Instant.parse("2026-11-01T10:00:00Z"), OutcomeEvent.OPTED_OUT),
                new OutcomeEvent("SYN-M-1", Instant.parse("2026-12-01T10:00:00Z"), "reached"));

        GoldenMember g = engine.merge(List.of(member), outcomes, List.of()).getFirst();

        assertThat(g.contactability().doNotContact()).isTrue();
        assertThat(g.lastContactOutcome()).isEqualTo("reached");
    }

    @Test
    void firstNameCompatibility() {
        assertThat(MergeEngine.firstNamesCompatible("Kate", "Katherine")).isTrue();
        assertThat(MergeEngine.firstNamesCompatible("Cliff", "Clifford")).isTrue();
        assertThat(MergeEngine.firstNamesCompatible("Stan", "Stanley")).isTrue();
        assertThat(MergeEngine.firstNamesCompatible("Rosa", "Imani")).isFalse();
        assertThat(MergeEngine.firstNamesCompatible("Al", "Alejandro")).isFalse();
    }

    // ---- v1 -> v2 overlap ------------------------------------------------------------------

    private static MemberRow v2(MemberRow r, String first, String last, int birthYear, OptOut optOut,
                                LocalDate deceased, String careManager) {
        return new MemberRow(r.memberId(), SNAPSHOT.plusDays(5), first, last, null, birthYear, "en", r.phoneE164(),
                careManager, r.riskScore(), r.openGaps(), null, null, optOut, deceased, Set.of(),
                "v2-" + r.rowHash(), MemberRow.V2);
    }

    @Test
    void sameMemberInV1AndV2IsOneGoldenRecordWithNewerV2Values() {
        MemberRow v1 = kate();
        MemberRow v2 = v2(v1, "Katherine", "Ibarra", 1953, OptOut.NOT_OPTED_OUT, null, "Brooks T.");

        List<GoldenMember> a = engine.merge(List.of(v1, v2), List.of(), List.of());
        List<GoldenMember> b = engine.merge(List.of(v2, v1), List.of(), List.of());

        assertThat(a).isEqualTo(b).hasSize(1);
        GoldenMember g = a.getFirst();
        assertThat(g.sourceRowHashes()).hasSize(2);
        assertThat(g.careManager()).isEqualTo("Brooks T.");
        assertThat(g.dataQualityFlags()).doesNotContain(MergeEngine.V2_IDENTITY_MISMATCH);
    }

    @Test
    void v2RowNamingADifferentPersonUnderTheSameIdIsQuarantinedNotMerged() {
        MemberRow v1 = kate();
        MemberRow other = v2(v1, "Rosa", "Lindqvist", 1951, OptOut.NOT_OPTED_OUT, null, "Brooks T.");
        GoldenMember before = engine.merge(List.of(v1), List.of(), List.of()).getFirst();

        List<GoldenMember> a = engine.merge(List.of(v1, other), List.of(), List.of());
        List<GoldenMember> b = engine.merge(List.of(other, v1), List.of(), List.of());

        assertThat(a).isEqualTo(b).hasSize(1);
        GoldenMember g = a.getFirst();
        assertThat(g.firstName()).isEqualTo("Kate");
        assertThat(g.lastName()).isEqualTo("Ibarra");
        assertThat(g.careManager()).isEqualTo(before.careManager());
        assertThat(g.priority()).isEqualTo(before.priority());
        assertThat(g.sourceRowHashes()).isEqualTo(before.sourceRowHashes());
        assertThat(g.dataQualityFlags()).contains(MergeEngine.V2_IDENTITY_MISMATCH);
        assertThat(g.contactability().doNotContact()).isFalse();
    }

    @Test
    void quarantinedV2RowWithRevokedConsentOrDeathHoldsContact() {
        MemberRow v1 = kate();
        GoldenMember revoked = engine.merge(List.of(v1,
                v2(v1, "Harold", "Okafor", 1948, OptOut.OPTED_OUT, null, "Jackson D.")), List.of(), List.of()).getFirst();
        GoldenMember deceased = engine.merge(List.of(v1,
                v2(v1, "Tomas", "Reyes", 1953, OptOut.NOT_OPTED_OUT, LocalDate.parse("2026-12-08"), "Jackson D.")),
                List.of(), List.of()).getFirst();

        for (GoldenMember g : List.of(revoked, deceased)) {
            assertThat(g.firstName()).isEqualTo("Kate");
            assertThat(g.contactability().doNotContact()).isTrue();
            assertThat(g.contactability().reasons()).containsExactly(MergeEngine.V2_RESTRICTION_HELD);
            assertThat(g.priority().score()).isNull();
        }
    }

    @Test
    void v2OnlyMemberBecomesItsOwnGoldenRecord() {
        MemberRow onlyV2 = v2(row("SYN-M-900417", "Signe", "Halvorsen", 1960, "+12185550163", "Dube N.", 1.0,
                List.of("COL-E"), null, OptOut.NOT_OPTED_OUT), "Signe", "Halvorsen", 1960, OptOut.NOT_OPTED_OUT, null, "Dube N.");
        List<GoldenMember> g = engine.merge(List.of(kate(), onlyV2), List.of(), List.of());
        assertThat(g).extracting(GoldenMember::goldenId).containsExactly("SYN-M-070894", "SYN-M-900417");
    }
}
