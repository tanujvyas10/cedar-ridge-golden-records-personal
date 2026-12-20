package com.cedarridge.golden.api;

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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Boots the real app against in-memory H2 with the bundled exports seeded on startup. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:golden-${random.uuid};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH")
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_EACH_TEST_METHOD)
class ApiIntegrationTest {

    private static final String KEY = "demo-cedar-ridge-key";
    private static final String OTHER_KEY = "demo-other-tenant-key";

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;

    private JsonNode call(MockHttpServletRequestBuilder req, String key, int expectedStatus) throws Exception {
        if (key != null) {
            req.header("X-API-Key", key);
        }
        String body = mvc.perform(req).andExpect(status().is(expectedStatus)).andReturn().getResponse().getContentAsString();
        return body.isEmpty() ? null : mapper.readTree(body);
    }

    private JsonNode counts(String key) throws Exception {
        return call(get("/admin/status"), key, 200).get("counts");
    }

    @Test
    void seedProducesExpectedGoldenRecords() throws Exception {
        JsonNode c = counts(KEY);
        assertThat(c.get("source_member_rows").asInt()).isEqualTo(115);
        assertThat(c.get("golden_records").asInt()).isEqualTo(112);
        assertThat(c.get("do_not_contact").asInt()).isEqualTo(13);
        assertThat(c.get("claims").asInt()).isEqualTo(4);
        assertThat(c.get("dead_letters").asInt()).isZero();
    }

    @Test
    void replayingTheSameFilesChangesNothing() throws Exception {
        Map<String, Object> before = snapshot();
        JsonNode results = call(post("/admin/replay-seed"), KEY, 200);
        results.forEach(r -> {
            assertThat(r.get("status").asText()).isEqualTo("DUPLICATE_FILE");
            assertThat(r.get("rows_new").asInt()).isZero();
        });
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void reorderedAndReformattedPageIsDetectedRowByRow() throws Exception {
        Map<String, Object> before = snapshot();
        ObjectNode page = (ObjectNode) readSeed("members_page_1.json");
        List<JsonNode> rows = new ArrayList<>();
        page.get("data").forEach(rows::add);
        Collections.shuffle(rows, new Random(7));
        ArrayNode shuffled = mapper.createArrayNode();
        rows.forEach(r -> shuffled.add(reverseKeys((ObjectNode) r)));
        page.set("data", shuffled);

        JsonNode result = call(post("/v1/ingest/members").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(page)), KEY, 200);

        assertThat(result.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(result.get("rows_new").asInt()).isZero();
        assertThat(result.get("rows_duplicate").asInt()).isEqualTo(100);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void lookupResolvesAnyDuplicateIdToTheSameGoldenRecord() throws Exception {
        JsonNode a = call(get("/v1/members/SYN-M-070894"), KEY, 200);
        JsonNode b = call(get("/v1/members/SYN-M-206419"), KEY, 200);
        assertThat(a).isEqualTo(b);
        assertThat(a.get("golden_id").asText()).isEqualTo("SYN-M-070894");
        assertThat(a.get("first_name").asText()).isEqualTo("Katherine");
        call(get("/v1/members/SYN-M-999999"), KEY, 404);
    }

    @Test
    void worklistIsSortedAndExcludesDoNotContact() throws Exception {
        JsonNode body = call(get("/v1/worklist").param("care_manager", "Jackson D.").param("limit", "200"), KEY, 200);
        JsonNode items = body.get("items");
        assertThat(items.size()).isEqualTo(body.get("total").asInt()).isPositive();
        double previous = Double.MAX_VALUE;
        for (JsonNode item : items) {
            assertThat(item.get("contactability").get("do_not_contact").asBoolean()).isFalse();
            assertThat(item.get("care_manager").asText()).isEqualTo("Jackson D.");
            double score = item.get("priority").get("score").asDouble();
            assertThat(score).isLessThanOrEqualTo(previous);
            previous = score;
        }
        // SYN-M-576565 opted out ("1") and is managed by Jackson D.
        assertThat(items.findValuesAsText("golden_id")).doesNotContain("SYN-M-576565");
        assertThat(call(get("/v1/members/SYN-M-576565"), KEY, 200).get("priority").get("suggested_action").asText())
                .isEqualTo("do_not_contact");
    }

    @Test
    void tenantsAreIsolated() throws Exception {
        call(get("/v1/members/SYN-M-070894"), OTHER_KEY, 404);
        assertThat(call(get("/v1/worklist").param("care_manager", "Jackson D."), OTHER_KEY, 200).get("total").asInt()).isZero();
        assertThat(counts(OTHER_KEY).get("golden_records").asInt()).isZero();
    }

    @Test
    void requestsWithoutAValidKeyAreRejected() throws Exception {
        call(get("/v1/members/SYN-M-070894"), null, 401);
        call(get("/v1/worklist").param("care_manager", "Jackson D."), null, 401);
        call(post("/admin/replay-seed"), null, 401);
        call(get("/admin/status"), "wrong-key", 401);
        call(get("/healthz"), null, 200);
        call(get("/readyz"), null, 200);
    }

    @Test
    void statusViewIsPublicAndShowsOnlyAggregates() throws Exception {
        JsonNode status = call(get("/admin/status"), null, 200);
        assertThat(status.get("tenant").asText()).isEqualTo("cedar-ridge");
        assertThat(status.get("counts").get("golden_records").asInt()).isEqualTo(112);
        assertThat(status.toString()).doesNotContain("SYN-M-", "555-01", "Ibarra");
        assertThat(call(get("/admin/status"), OTHER_KEY, 200).get("tenant").asText()).isEqualTo("other-tenant");
    }

    @Test
    void outcomesAreIdempotentAndMergedByEventTime() throws Exception {
        String newer = """
                {"member_id":"SYN-M-206419","contacted_at":"2026-12-09T10:00:00-05:00","outcome":"reached"}""";
        String older = """
                {"member_id":"SYN-M-070894","contacted_at":"2026-10-01T10:00:00Z","outcome":"wrong_number"}""";

        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "k1").content(newer), KEY, 201);
        JsonNode replay = call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "k1").content(newer), KEY, 200);
        assertThat(replay.get("duplicate").asBoolean()).isTrue();
        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).content(older), KEY, 201);

        JsonNode g = call(get("/v1/members/SYN-M-070894"), KEY, 200);
        assertThat(g.get("last_contact_at").asText()).isEqualTo("2026-12-09T15:00:00Z");
        assertThat(g.get("last_contact_outcome").asText()).isEqualTo("reached");
        assertThat(counts(KEY).get("outcomes").asInt()).isEqualTo(2);
    }

    @Test
    void optOutOutcomeRemovesMemberFromWorklist() throws Exception {
        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).content("""
                {"member_id":"SYN-M-086789","contacted_at":"2026-12-09T10:00:00Z","outcome":"opted_out"}"""), KEY, 201);
        JsonNode items = call(get("/v1/worklist").param("care_manager", "Jackson D.").param("limit", "200"), KEY, 200).get("items");
        assertThat(items.findValuesAsText("golden_id")).doesNotContain("SYN-M-086789");
    }

    @Test
    void invalidRowsGoToDeadLetterWithoutFailingTheBatch() throws Exception {
        String page = """
                {"snapshot_date":"2026-12-11","data":[
                  {"mbr_id":"SYN-M-777777","first_name":"Zed","last_name":"Quill","birth_year":1960,"phone":"(404) 555-0123",
                   "care_manager":"Dube N.","risk_score":1.2,"open_gaps":["EED"],"last_contact_at":null,
                   "last_contact_outcome":null,"outreach_opt_out":"N","deceased_date":null},
                  {"first_name":"NoId","risk_score":1.0},
                  {"mbr_id":"SYN-M-777778","risk_score":"high"}]}""";
        JsonNode result = call(post("/v1/ingest/members").contentType(MediaType.APPLICATION_JSON).content(page), KEY, 200);
        assertThat(result.get("rows_new").asInt()).isEqualTo(1);
        assertThat(result.get("rows_rejected").asInt()).isEqualTo(2);
        assertThat(counts(KEY).get("dead_letters").asInt()).isEqualTo(2);

        call(post("/v1/ingest/members").contentType(MediaType.APPLICATION_JSON).content(page), KEY, 200);
        assertThat(counts(KEY).get("dead_letters").asInt()).isEqualTo(2);
        call(post("/v1/ingest/members").contentType(MediaType.APPLICATION_JSON).content("{\"data\":[]}"), KEY, 400);
    }

    private Map<String, Object> snapshot() throws Exception {
        Map<String, Object> s = new TreeMap<>();
        JsonNode c = counts(KEY);
        c.fieldNames().forEachRemaining(f -> {
            if (!f.equals("ingest_runs")) {
                s.put(f, c.get(f).asText());
            }
        });
        s.put("worklist", call(get("/v1/worklist").param("care_manager", "Dube N.").param("limit", "200"), KEY, 200));
        s.put("member", call(get("/v1/members/SYN-M-371404"), KEY, 200));
        return s;
    }

    private JsonNode readSeed(String file) throws Exception {
        try (InputStream in = new ClassPathResource("seed/" + file).getInputStream()) {
            return mapper.readTree(in);
        }
    }

    private ObjectNode reverseKeys(ObjectNode row) {
        List<String> keys = new ArrayList<>();
        Iterator<String> it = row.fieldNames();
        it.forEachRemaining(keys::add);
        Collections.reverse(keys);
        ObjectNode out = mapper.createObjectNode();
        keys.forEach(k -> out.set(k, row.get(k)));
        return out;
    }
}
