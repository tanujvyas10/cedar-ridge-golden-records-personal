package com.cedarridge.golden.ingest;

import com.cedarridge.golden.ingest.MemberNormalizer.Accepted;
import com.cedarridge.golden.ingest.MemberNormalizer.Rejected;
import com.cedarridge.golden.merge.MemberRow;
import com.cedarridge.golden.merge.MemberRow.OptOut;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

class V2MemberAdapterTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final LocalDate SNAP = LocalDate.parse("2026-12-15");

    private static JsonNode json(String s) throws Exception {
        return M.readTree(s);
    }

    private static MemberRow accept(String v2) throws Exception {
        var r = MemberNormalizer.normalize(json(v2), SNAP, "h", MemberRow.V2);
        assertThat(r).isInstanceOf(Accepted.class);
        return ((Accepted) r).row();
    }

    private static final String FULL = """
            {"memberId":"SYN-M-1","name":{"given":"Rosa","family":"Lindqvist"},"birthYear":1951,"lang":"ES",
             "contact":{"phone":"701-555-0142"},"assignedCareManager":"Jackson D.","riskScore":"2.41",
             "gaps":["gsd","EED"],"lastContact":{"at":"2026-11-02T15:10:00-06:00","outcome":"voicemail"},
             "consent":{"outreach":"granted"},"deceasedOn":null}""";

    @Test
    void mapsEveryRenamedAndNestedField() throws Exception {
        MemberRow r = accept(FULL);
        assertThat(r.memberId()).isEqualTo("SYN-M-1");
        assertThat(r.firstName()).isEqualTo("Rosa");
        assertThat(r.lastName()).isEqualTo("Lindqvist");
        assertThat(r.birthYear()).isEqualTo(1951);
        assertThat(r.preferredLanguage()).isEqualTo("es");
        assertThat(r.phoneE164()).isEqualTo("+17015550142");
        assertThat(r.careManager()).isEqualTo("Jackson D.");
        assertThat(r.riskScore()).isEqualTo(2.41);
        assertThat(r.openGaps()).containsExactly("GSD", "EED");
        assertThat(r.lastContactAt()).isEqualTo(Instant.parse("2026-11-02T21:10:00Z"));
        assertThat(r.lastContactOutcome()).isEqualTo("voicemail");
        assertThat(r.optOut()).isEqualTo(OptOut.NOT_OPTED_OUT);
        assertThat(r.deceasedDate()).isNull();
        assertThat(r.schemaVersion()).isEqualTo(MemberRow.V2);
    }

    @Test
    void consentRevokedIsAnOptOutMissingIsUnrecordedUnknownFailsSafe() throws Exception {
        assertThat(accept(FULL.replace("\"granted\"", "\"revoked\"")).optOut()).isEqualTo(OptOut.OPTED_OUT);
        assertThat(accept(FULL.replace("\"granted\"", "\"REVOKED\"")).optOut()).isEqualTo(OptOut.OPTED_OUT);
        assertThat(accept(FULL.replace("\"consent\":{\"outreach\":\"granted\"},", "")).optOut()).isEqualTo(OptOut.UNRECORDED);
        MemberRow odd = accept(FULL.replace("\"granted\"", "\"yes\""));
        assertThat(odd.optOut()).isEqualTo(OptOut.OPTED_OUT);
        assertThat(odd.dataQualityFlags()).contains("opt_out_unrecognized_treated_as_opted_out");
    }

    @Test
    void deceasedOnBlocksAndBlankPhoneIsFlagged() throws Exception {
        MemberRow r = accept(FULL.replace("\"deceasedOn\":null", "\"deceasedOn\":\"2026-12-08\"")
                .replace("701-555-0142", ""));
        assertThat(r.deceasedDate()).isEqualTo(LocalDate.parse("2026-12-08"));
        assertThat(r.phoneE164()).isNull();
        assertThat(r.dataQualityFlags()).contains("phone_missing_or_invalid");
    }

    @Test
    void nonDecimalRiskScoreIsDeadLettered() throws Exception {
        var r = MemberNormalizer.normalize(json(FULL.replace("\"2.41\"", "\"high\"")), SNAP, "h", MemberRow.V2);
        assertThat(r).isInstanceOf(Rejected.class);
        var missingId = MemberNormalizer.normalize(json(FULL.replace("\"memberId\":\"SYN-M-1\",", "\"x\":1,")), SNAP, "h", MemberRow.V2);
        assertThat(missingId).isInstanceOf(Rejected.class);
    }

    @Test
    void extractedAtBecomesTheUtcSnapshotDateAndRowsAreDetectedIndividually() throws Exception {
        assertThat(V2MemberAdapter.snapshotDate(json("{\"extractedAt\":\"2026-12-15T23:00:00Z\"}")))
                .isEqualTo(LocalDate.parse("2026-12-15"));
        assertThat(V2MemberAdapter.snapshotDate(json("{\"extractedAt\":\"2026-12-15T20:00:00-06:00\"}")))
                .isEqualTo(LocalDate.parse("2026-12-16"));
        assertThat(V2MemberAdapter.snapshotDate(json("{}"))).isNull();
        assertThat(V2MemberAdapter.isV2Row(json(FULL))).isTrue();
        assertThat(V2MemberAdapter.isV2Row(json("{\"mbr_id\":\"SYN-M-1\"}"))).isFalse();
    }
}
