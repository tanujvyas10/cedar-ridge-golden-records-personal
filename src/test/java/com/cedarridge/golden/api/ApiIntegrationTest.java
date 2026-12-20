package com.cedarridge.golden.api;

import com.cedarridge.golden.ingest.IngestService;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Boots the real app against in-memory H2 with the bundled exports seeded on startup. */
// v1-only seed: this class is the regression proof that v1 behaviour is unchanged by the v2 reader.
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:golden-${random.uuid};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
        "app.seed.include-v2=false"})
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

    // ---- 1. tenant isolation on writes ---------------------------------------------------

    @Test
    void anotherTenantCannotWriteOutcomesForThisTenantsMembers() throws Exception {
        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).content("""
                {"member_id":"SYN-M-086789","contacted_at":"2026-12-09T10:00:00Z","outcome":"opted_out"}"""), OTHER_KEY, 404);

        assertThat(counts(KEY).get("outcomes").asInt()).isZero();
        assertThat(call(get("/v1/members/SYN-M-086789"), KEY, 200).get("contactability").get("do_not_contact").asBoolean()).isFalse();
    }

    @Test
    void sameFileInTwoTenantsProducesSeparateRecords() throws Exception {
        Map<String, Object> cedarBefore = snapshot();
        JsonNode result = call(post("/v1/ingest/members").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(readSeed("members_page_1.json"))), OTHER_KEY, 200);

        assertThat(result.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(result.get("rows_new").asInt()).isEqualTo(100);
        assertThat(counts(OTHER_KEY).get("golden_records").asInt()).isEqualTo(97);
        assertThat(snapshot()).isEqualTo(cedarBefore);

        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).content("""
                {"member_id":"SYN-M-086789","contacted_at":"2026-12-09T10:00:00Z","outcome":"opted_out"}"""), OTHER_KEY, 201);
        assertThat(call(get("/v1/members/SYN-M-086789"), OTHER_KEY, 200).get("contactability").get("do_not_contact").asBoolean()).isTrue();
        assertThat(call(get("/v1/members/SYN-M-086789"), KEY, 200).get("contactability").get("do_not_contact").asBoolean()).isFalse();
    }

    // ---- 2. Stan/Stanley same-instant tie ----------------------------------------------

    @Test
    void sameInstantDuplicatesResolveDeterministicallyAndFlagTheCareManagerConflict() throws Exception {
        JsonNode g = call(get("/v1/members/SYN-M-371404"), KEY, 200);
        assertThat(call(get("/v1/members/SYN-M-064905"), KEY, 200)).isEqualTo(g);

        assertThat(g.get("golden_id").asText()).isEqualTo("SYN-M-064905");
        assertThat(g.get("first_name").asText()).isEqualTo("Stanley");
        assertThat(g.get("care_manager").asText()).isEqualTo("Farouk S.");
        assertThat(g.get("last_contact_at").asText()).isEqualTo("2026-09-27T22:34:00Z");
        JsonNode cm = null;
        for (JsonNode c : g.get("conflicts")) {
            if (c.get("field").asText().equals("care_manager")) {
                cm = c;
            }
        }
        assertThat(cm).isNotNull();
        assertThat(cm.get("values_by_member_id").get("SYN-M-371404").asText()).isEqualTo("Dube N.");

        assertThat(worklistIds("Farouk S.")).contains("SYN-M-064905");
        assertThat(worklistIds("Dube N.")).doesNotContain("SYN-M-064905", "SYN-M-371404");
    }

    // ---- 3. concurrent ingest ----------------------------------------------------------

    @Autowired
    IngestService ingestService;

    @Test
    void concurrentIngestsOfTheSamePageNeverDoubleCount() throws Exception {
        JsonNode page = readSeed("members_page_1.json");
        ObjectNode reordered = page.deepCopy();
        ArrayNode rows = mapper.createArrayNode();
        List<JsonNode> list = new ArrayList<>();
        page.get("data").forEach(list::add);
        Collections.reverse(list);
        list.forEach(rows::add);
        reordered.set("data", rows);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<IngestService.IngestResult>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            JsonNode body = i % 2 == 0 ? page : reordered;
            futures.add(pool.submit(() -> {
                start.await();
                return ingestService.ingestMembers("other-tenant", "concurrent", body);
            }));
        }
        start.countDown();
        int totalNew = 0;
        for (Future<IngestService.IngestResult> f : futures) {
            totalNew += f.get(60, TimeUnit.SECONDS).rowsNew();
        }
        pool.shutdown();

        assertThat(totalNew).isEqualTo(100);
        JsonNode c = counts(OTHER_KEY);
        assertThat(c.get("source_member_rows").asInt()).isEqualTo(100);
        assertThat(c.get("golden_records").asInt()).isEqualTo(97);
        assertThat(c.get("ingest_runs").asInt()).isEqualTo(threads);
    }

    // ---- 4. claims ---------------------------------------------------------------------

    @Test
    void seededClaimIsAttachedButDoesNotCloseAnyGap() throws Exception {
        JsonNode g = call(get("/v1/members/SYN-M-441006"), KEY, 200);
        assertThat(g.get("recent_claims").size()).isEqualTo(1);
        assertThat(g.get("recent_claims").get(0).get("code").asText()).isEqualTo("A1C-LAB");
        assertThat(g.get("open_gaps").toString()).isEqualTo("[\"COL-E\",\"EED\",\"GSD\"]");
    }

    @Test
    void claimForAMergedDuplicateAttachesToTheGoldenRecord() throws Exception {
        call(post("/v1/ingest/claims").contentType(MediaType.APPLICATION_JSON).content("""
                {"data":[{"mbr_id":"SYN-M-206419","code":"EYE-EXAM","service_date":"2026-11-20",
                          "received_date":"2026-12-05","note":"informational"}]}"""), KEY, 200);

        JsonNode g = call(get("/v1/members/SYN-M-070894"), KEY, 200);
        assertThat(g.get("recent_claims").findValuesAsText("code")).containsExactly("EYE-EXAM");
        assertThat(g.get("open_gaps").toString()).contains("EED");
    }

    @Test
    void reorderedClaimsFileAddsNothingAndBadClaimsAreDeadLettered() throws Exception {
        ObjectNode claims = (ObjectNode) readSeed("recent_claims.json");
        List<JsonNode> list = new ArrayList<>();
        claims.get("data").forEach(list::add);
        Collections.reverse(list);
        ArrayNode reversed = mapper.createArrayNode();
        list.forEach(r -> reversed.add(reverseKeys((ObjectNode) r)));
        reversed.add(mapper.readTree("{\"mbr_id\":\"SYN-M-441006\",\"note\":\"missing code and date\"}"));
        claims.set("data", reversed);

        JsonNode result = call(post("/v1/ingest/claims").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(claims)), KEY, 200);

        assertThat(result.get("rows_new").asInt()).isZero();
        assertThat(result.get("rows_duplicate").asInt()).isEqualTo(4);
        assertThat(result.get("rows_rejected").asInt()).isEqualTo(1);
        assertThat(counts(KEY).get("claims").asInt()).isEqualTo(4);
        assertThat(counts(KEY).get("dead_letters").asInt()).isEqualTo(1);
    }

    @Test
    void claimArrivingBeforeItsMemberAttachesOnceTheMemberArrives() throws Exception {
        call(post("/v1/ingest/claims").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(readSeed("recent_claims.json"))), OTHER_KEY, 200);
        call(get("/v1/members/SYN-M-441006"), OTHER_KEY, 404);

        call(post("/v1/ingest/members").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(readSeed("members_page_1.json"))), OTHER_KEY, 200);

        JsonNode g = call(get("/v1/members/SYN-M-441006"), OTHER_KEY, 200);
        assertThat(g.get("recent_claims").findValuesAsText("code")).containsExactly("A1C-LAB");
    }

    // ---- 5. outcome validation and opt-out permanence ------------------------------------

    @Test
    void invalidOutcomeRequestsAreRejectedWithoutSideEffects() throws Exception {
        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).content("""
                {"member_id":"SYN-M-999999","contacted_at":"2026-12-09T10:00:00Z","outcome":"reached"}"""), KEY, 404);
        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).content("""
                {"member_id":"SYN-M-086789","contacted_at":"2026-12-09T10:00:00Z","outcome":"emailed"}"""), KEY, 400);
        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).content("""
                {"member_id":"SYN-M-086789","outcome":"reached"}"""), KEY, 400);
        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).content("""
                {"member_id":"SYN-M-086789","contacted_at":"yesterday","outcome":"reached"}"""), KEY, 400);
        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).content("""
                {"contacted_at":"2026-12-09T10:00:00Z","outcome":"reached"}"""), KEY, 400);
        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).content("{not json"), KEY, 400);

        assertThat(counts(KEY).get("outcomes").asInt()).isZero();
    }

    @Test
    void reachedOutcomeAfterExportOptOutKeepsMemberOffTheWorklist() throws Exception {
        call(post("/v1/outcomes").contentType(MediaType.APPLICATION_JSON).content("""
                {"member_id":"SYN-M-576565","contacted_at":"2026-12-09T10:00:00Z","outcome":"reached"}"""), KEY, 201);

        JsonNode g = call(get("/v1/members/SYN-M-576565"), KEY, 200);
        assertThat(g.get("contactability").get("do_not_contact").asBoolean()).isTrue();
        assertThat(g.get("last_contact_outcome").asText()).isEqualTo("reached");
        assertThat(worklistIds("Jackson D.")).doesNotContain("SYN-M-576565");
    }

    // ---- 6. other merges ----------------------------------------------------------------

    @Test
    void cliffAndCliffordMergeAndTheEscobedoSiblingsDoNot() throws Exception {
        JsonNode g = call(get("/v1/members/SYN-M-822642"), KEY, 200);
        assertThat(call(get("/v1/members/SYN-M-720469"), KEY, 200)).isEqualTo(g);
        assertThat(g.get("golden_id").asText()).isEqualTo("SYN-M-720469");
        assertThat(g.get("source_member_ids").toString()).isEqualTo("[\"SYN-M-720469\",\"SYN-M-822642\"]");
        assertThat(g.get("first_name").asText()).isEqualTo("Clifford");
        assertThat(g.get("care_manager").asText()).isEqualTo("Engström K.");
        assertThat(g.get("contactability").get("do_not_contact").asBoolean()).isFalse();

        JsonNode rosa = call(get("/v1/members/SYN-M-530524"), KEY, 200);
        JsonNode imani = call(get("/v1/members/SYN-M-462851"), KEY, 200);
        assertThat(rosa.get("golden_id").asText()).isEqualTo("SYN-M-530524");
        assertThat(imani.get("golden_id").asText()).isEqualTo("SYN-M-462851");
        assertThat(rosa.get("source_member_ids").size()).isEqualTo(1);
    }

    // ---- 7. worklist paging and validation ----------------------------------------------

    @Test
    void worklistPagesAreStableAndNonOverlapping() throws Exception {
        List<String> first = worklistIds("Jackson D.", 5, 0);
        List<String> second = worklistIds("Jackson D.", 5, 5);
        List<String> both = worklistIds("Jackson D.", 10, 0);

        assertThat(first).hasSize(5).doesNotContainAnyElementsOf(second);
        List<String> combined = new ArrayList<>(first);
        combined.addAll(second);
        assertThat(combined).isEqualTo(both);

        JsonNode capped = call(get("/v1/worklist").param("care_manager", "Jackson D.").param("limit", "1000"), KEY, 200);
        assertThat(capped.get("limit").asInt()).isEqualTo(200);
        assertThat(capped.get("items").size()).isEqualTo(capped.get("total").asInt());

        JsonNode unknown = call(get("/v1/worklist").param("care_manager", "Nobody X."), KEY, 200);
        assertThat(unknown.get("total").asInt()).isZero();
        assertThat(unknown.get("items").size()).isZero();
    }

    @Test
    void invalidWorklistRequestsAreRejected() throws Exception {
        call(get("/v1/worklist"), KEY, 400);
        call(get("/v1/worklist").param("care_manager", " "), KEY, 400);
        call(get("/v1/worklist").param("care_manager", "Jackson D.").param("limit", "0"), KEY, 400);
        call(get("/v1/worklist").param("care_manager", "Jackson D.").param("offset", "-1"), KEY, 400);
        call(get("/v1/worklist").param("care_manager", "Jackson D.").param("limit", "abc"), KEY, 400);
    }

    private List<String> worklistIds(String careManager) throws Exception {
        return worklistIds(careManager, 200, 0);
    }

    private List<String> worklistIds(String careManager, int limit, int offset) throws Exception {
        JsonNode items = call(get("/v1/worklist").param("care_manager", careManager)
                .param("limit", String.valueOf(limit)).param("offset", String.valueOf(offset)), KEY, 200).get("items");
        List<String> ids = new ArrayList<>();
        items.forEach(i -> ids.add(i.get("golden_id").asText()));
        return ids;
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
