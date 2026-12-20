package com.cedarridge.golden.api;

import com.cedarridge.golden.merge.MergeEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Starts from the v1-only state that is live today, then lands the Northstar v2 overlap drop the
 * same way production will (POST /v1/ingest/members) and checks what care managers see Monday.
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:golden-${random.uuid};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
        "app.seed.include-v2=false"})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_EACH_TEST_METHOD)
class V2MigrationIntegrationTest {

    private static final String KEY = "demo-cedar-ridge-key";
    private static final List<String> OVERLAP = List.of("SYN-M-720246", "SYN-M-316610", "SYN-M-431684", "SYN-M-530524");

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;

    private JsonNode call(MockHttpServletRequestBuilder req, int expected) throws Exception {
        String body = mvc.perform(req.header("X-API-Key", KEY)).andExpect(status().is(expected))
                .andReturn().getResponse().getContentAsString();
        return body.isEmpty() ? null : mapper.readTree(body);
    }

    private JsonNode ingest(JsonNode file, int expected) throws Exception {
        return call(post("/v1/ingest/members").contentType(MediaType.APPLICATION_JSON).content(file.toString()), expected);
    }

    private JsonNode v2Sample() throws Exception {
        try (InputStream in = new ClassPathResource("seed/members_v2_overlap.json").getInputStream()) {
            return mapper.readTree(in);
        }
    }

    /** Data counts; ingest_runs is excluded because every upload, even a duplicate, is logged as a run. */
    private JsonNode counts() throws Exception {
        ObjectNode c = (ObjectNode) call(get("/admin/status"), 200).get("counts");
        c.remove("ingest_runs");
        return c;
    }

    /** golden_id -> priority_score, in worklist order. */
    private Map<String, String> worklist(String cm) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        call(get("/v1/worklist").param("care_manager", cm).param("limit", "200"), 200).get("items")
                .forEach(i -> out.put(i.get("golden_id").asText(), i.at("/priority/score").asText()));
        return out;
    }

    private JsonNode member(String id) throws Exception {
        return call(get("/v1/members/" + id), 200);
    }

    @Test
    void overlapDropKeepsExistingGoldenRecordsAndMondayListsRight() throws Exception {
        Map<String, JsonNode> before = new LinkedHashMap<>();
        for (String id : OVERLAP) {
            before.put(id, member(id));
        }
        Map<String, Map<String, String>> listsBefore = new LinkedHashMap<>();
        for (String cm : List.of("Jackson D.", "Brooks T.", "Dube N.", "Farouk S.", "Alvarez R.")) {
            listsBefore.put(cm, worklist(cm));
        }

        JsonNode result = ingest(v2Sample(), 200);
        assertThat(result.get("rows_new").asInt()).isEqualTo(6);
        assertThat(result.get("rows_rejected").asInt()).isZero();

        JsonNode c = counts();
        assertThat(c.get("source_member_rows").asInt()).isEqualTo(121);
        assertThat(c.get("golden_records").asInt()).isEqualTo(114); // +2 genuinely new members, no version duplicates
        assertThat(c.get("do_not_contact").asInt()).isEqualTo(15);  // +2 held: revoked consent / death notice on a conflicting ID

        // Same ID, different person in v2: identity, care manager and score stay as they were.
        for (String id : OVERLAP) {
            JsonNode was = before.get(id), now = member(id);
            for (String f : List.of("golden_id", "first_name", "last_name", "birth_year", "phone", "care_manager",
                    "risk_score", "open_gaps", "source_row_hashes")) {
                assertThat(now.get(f)).as(id + " " + f).isEqualTo(was.get(f));
            }
            assertThat(now.get("data_quality_flags").toString()).contains(MergeEngine.V2_IDENTITY_MISMATCH);
        }
        for (String held : List.of("SYN-M-316610", "SYN-M-530524")) {
            assertThat(member(held).at("/contactability/reasons").toString()).contains(MergeEngine.V2_RESTRICTION_HELD);
        }

        // Lists: only the two held members leave Jackson D.; the two new members join their managers; nothing else moves.
        Map<String, String> jackson = new LinkedHashMap<>(listsBefore.get("Jackson D."));
        jackson.remove("SYN-M-316610");
        jackson.remove("SYN-M-530524");
        assertThat(worklist("Jackson D.")).containsExactlyEntriesOf(jackson);
        assertThat(worklist("Brooks T.")).containsExactlyEntriesOf(listsBefore.get("Brooks T."));
        assertThat(worklist("Alvarez R.")).containsExactlyEntriesOf(listsBefore.get("Alvarez R."));
        Map<String, String> dube = worklist("Dube N.");
        assertThat(dube).containsKey("SYN-M-900417");
        dube.remove("SYN-M-900417");
        assertThat(dube).containsExactlyEntriesOf(listsBefore.get("Dube N."));
        Map<String, String> farouk = worklist("Farouk S.");
        assertThat(farouk).containsKey("SYN-M-900418");
        farouk.remove("SYN-M-900418");
        assertThat(farouk).containsExactlyEntriesOf(listsBefore.get("Farouk S."));

        assertThat(member("SYN-M-900418").get("preferred_language").asText()).isEqualTo("so");
    }

    @Test
    void sameMemberArrivingInV2MergesIntoTheExistingGoldenRecord() throws Exception {
        JsonNode v1 = member("SYN-M-371404");
        ObjectNode row = mapper.createObjectNode();
        row.put("memberId", "SYN-M-371404");
        row.putObject("name").put("given", v1.get("first_name").asText()).put("family", v1.get("last_name").asText());
        row.put("birthYear", v1.get("birth_year").asInt());
        row.putObject("contact").put("phone", v1.get("phone").asText());
        row.put("assignedCareManager", v1.get("care_manager").asText());
        row.put("riskScore", "9.50");
        row.set("gaps", v1.get("open_gaps"));
        row.putObject("consent").put("outreach", "granted");
        ObjectNode file = mapper.createObjectNode().put("schemaVersion", "2.0").put("extractedAt", "2026-12-15T23:00:00Z");
        file.putArray("members").add(row);

        int goldensBefore = counts().get("golden_records").asInt();
        ingest(file, 200);

        JsonNode after = member("SYN-M-371404");
        assertThat(counts().get("golden_records").asInt()).isEqualTo(goldensBefore);
        assertThat(after.get("golden_id")).isEqualTo(v1.get("golden_id"));
        assertThat(after.get("source_row_hashes").size()).isEqualTo(v1.get("source_row_hashes").size() + 1);
        assertThat(after.get("risk_score").asDouble()).isEqualTo(9.5); // newer extract wins
        assertThat(after.get("as_of").asText()).isEqualTo("2026-12-15");
        assertThat(after.get("data_quality_flags").toString()).doesNotContain(MergeEngine.V2_IDENTITY_MISMATCH);
    }

    @Test
    void replayingV2IsIdempotentEvenReordered() throws Exception {
        ingest(v2Sample(), 200);
        JsonNode c = counts();

        assertThat(ingest(v2Sample(), 200).get("status").asText()).isEqualTo("DUPLICATE_FILE");
        ObjectNode reordered = (ObjectNode) v2Sample();
        ArrayNode rows = (ArrayNode) reordered.get("members");
        ArrayNode reversed = mapper.createArrayNode();
        for (int i = rows.size() - 1; i >= 0; i--) {
            reversed.add(rows.get(i));
        }
        reordered.set("members", reversed);
        JsonNode r = ingest(reordered, 200);
        assertThat(r.get("rows_new").asInt()).isZero();
        assertThat(r.get("rows_duplicate").asInt()).isEqualTo(6);
        assertThat(counts()).isEqualTo(c);
    }

    @Test
    void mixedDropWithBothVersionsInOneFileIsAccepted() throws Exception {
        ObjectNode file = (ObjectNode) v2Sample();
        ObjectNode v1Row = mapper.createObjectNode().put("mbr_id", "SYN-M-990001").put("first_name", "Lena")
                .put("last_name", "Moe").put("birth_year", 1949).put("phone", "(701) 555-0199")
                .put("care_manager", "Dube N.").put("risk_score", 1.2).put("outreach_opt_out", "N");
        v1Row.putArray("open_gaps").add("EED");
        ((ArrayNode) file.get("members")).add(v1Row);

        JsonNode r = ingest(file, 200);
        assertThat(r.get("rows_new").asInt()).isEqualTo(7);
        assertThat(call(get("/admin/status"), 200).get("source_member_rows_by_schema").toString())
                .contains("\"v1\":116").contains("\"v2\":6");
    }

    @Test
    void malformedV2FilesAreRejectedOrDeadLettered() throws Exception {
        ingest(mapper.readTree("{\"schemaVersion\":\"3.0\",\"extractedAt\":\"2026-12-15T23:00:00Z\",\"members\":[]}"), 400);
        ingest(mapper.readTree("{\"schemaVersion\":\"2.0\",\"members\":[]}"), 400);
        ingest(mapper.readTree("{\"schemaVersion\":\"2.0\",\"extractedAt\":\"2026-12-15T23:00:00Z\"}"), 400);

        JsonNode r = ingest(mapper.readTree("""
                {"schemaVersion":"2.0","extractedAt":"2026-12-15T23:00:00Z","members":[
                  {"memberId":"SYN-M-990002","name":{"given":"A","family":"B"},"birthYear":1950,"riskScore":"n/a"}]}"""), 200);
        assertThat(r.get("rows_rejected").asInt()).isEqualTo(1);
        assertThat(counts().get("dead_letters").asInt()).isEqualTo(1);
    }

    @Test
    void recomputeIsSafeToRepeat() throws Exception {
        ingest(v2Sample(), 200);
        JsonNode c = counts();
        Map<String, String> jackson = worklist("Jackson D.");
        call(post("/admin/recompute"), 200);
        call(post("/admin/recompute"), 200);
        assertThat(counts()).isEqualTo(c);
        assertThat(worklist("Jackson D.")).containsExactlyEntriesOf(jackson);
    }
}
