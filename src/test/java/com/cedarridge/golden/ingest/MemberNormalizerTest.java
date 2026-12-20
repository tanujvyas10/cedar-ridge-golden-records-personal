package com.cedarridge.golden.ingest;

import com.cedarridge.golden.ingest.MemberNormalizer.Accepted;
import com.cedarridge.golden.ingest.MemberNormalizer.Rejected;
import com.cedarridge.golden.merge.MemberRow;
import com.cedarridge.golden.merge.MemberRow.OptOut;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class MemberNormalizerTest {

    private static final LocalDate SNAPSHOT = LocalDate.parse("2026-12-10");
    private final ObjectMapper mapper = new ObjectMapper();

    private ObjectNode base() {
        ObjectNode n = mapper.createObjectNode();
        n.put("mbr_id", "SYN-M-000001");
        n.put("first_name", "Ana");
        n.put("last_name", "Zamora");
        n.put("birth_year", 1970);
        n.put("phone", "(404) 555-0165");
        n.put("care_manager", "Dube N.");
        n.put("risk_score", 1.5);
        n.putArray("open_gaps").add("COL-E");
        n.put("last_contact_at", "2026-11-10T20:09:00Z");
        n.put("last_contact_outcome", "reached");
        n.put("outreach_opt_out", "N");
        n.putNull("deceased_date");
        return n;
    }

    private MemberRow accept(ObjectNode n) {
        MemberNormalizer.Result r = MemberNormalizer.normalize(n, SNAPSHOT, "h");
        assertThat(r).isInstanceOf(Accepted.class);
        return ((Accepted) r).row();
    }

    @ParameterizedTest
    @CsvSource({"1,OPTED_OUT", "Y,OPTED_OUT", "yes,OPTED_OUT", "TRUE,OPTED_OUT",
            "0,NOT_OPTED_OUT", "N,NOT_OPTED_OUT", "no,NOT_OPTED_OUT", "false,NOT_OPTED_OUT",
            "maybe,OPTED_OUT"})
    void optOutEncodings(String raw, OptOut expected) {
        assertThat(MemberNormalizer.parseOptOut(raw, new HashSet<>())).isEqualTo(expected);
    }

    @Test
    void blankOptOutIsUnrecordedAndFlagged() {
        Set<String> flags = new HashSet<>();
        assertThat(MemberNormalizer.parseOptOut(null, flags)).isEqualTo(OptOut.UNRECORDED);
        assertThat(flags).contains("opt_out_unrecorded");
    }

    @ParameterizedTest
    @CsvSource(value = {"(404) 555-0155|+14045550155", "404.555.0155|+14045550155", "1-404-555-0155|+14045550155",
            "N/A|", "5550100|", "000-000-0000|", "(404) 555-01|", "|"}, delimiter = '|')
    void phoneNormalization(String raw, String expected) {
        assertThat(MemberNormalizer.normalizePhone(raw)).isEqualTo(expected);
    }

    @Test
    void contactAfterSnapshotIsIgnoredAndFlagged() {
        ObjectNode n = base();
        n.put("last_contact_at", "2026-12-15T06:00:00Z");
        MemberRow row = accept(n);
        assertThat(row.lastContactAt()).isNull();
        assertThat(row.lastContactOutcome()).isNull();
        assertThat(row.dataQualityFlags()).contains("last_contact_after_snapshot_ignored");
    }

    @Test
    void lateEveningLocalContactOnSnapshotDayIsNotFutureDated() {
        ObjectNode n = base();
        n.put("last_contact_at", "2026-12-10T22:00:00-06:00");
        assertThat(accept(n).lastContactAt()).isNotNull();
    }

    @Test
    void structurallyBrokenRowsAreRejected() {
        ObjectNode noId = base();
        noId.remove("mbr_id");
        assertThat(MemberNormalizer.normalize(noId, SNAPSHOT, "h")).isInstanceOf(Rejected.class);

        ObjectNode badRisk = base();
        badRisk.put("risk_score", "high");
        assertThat(MemberNormalizer.normalize(badRisk, SNAPSHOT, "h")).isInstanceOf(Rejected.class);
    }

    @Test
    void deceasedDateIsCarried() {
        ObjectNode n = base();
        n.put("deceased_date", "2026-11-02");
        assertThat(accept(n).deceasedDate()).isEqualTo(LocalDate.parse("2026-11-02"));
    }
}
