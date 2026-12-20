package com.cedarridge.golden.api;

import com.cedarridge.golden.auth.ApiKeyAuthFilter;
import com.cedarridge.golden.store.GoldenStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@RestController
public class AdminController {

    private final GoldenStore store;
    private final ObjectMapper mapper;
    private final String demoKey;

    public AdminController(GoldenStore store, ObjectMapper mapper, @Value("${app.public-demo-key:}") String demoKey) {
        this.store = store;
        this.mapper = mapper;
        this.demoKey = demoKey;
    }

    @GetMapping("/")
    public Map<String, Object> index() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service", "cedar-ridge-golden-records");
        body.put("public", List.of("/healthz", "/readyz", "/admin/status", "/actuator/prometheus"));
        if (!demoKey.isBlank()) {
            body.put("demo_api_key", demoKey + " (synthetic data only; send as X-API-Key header)");
            body.put("try", List.of(
                    "curl -H 'X-API-Key: " + demoKey + "' <this-url>/v1/members/SYN-M-206419",
                    "curl -H 'X-API-Key: " + demoKey + "' '<this-url>/v1/worklist?care_manager=Jackson%20D.&limit=5'"));
        }
        body.put("requires_X-API-Key", List.of(
                "GET /v1/members/{member_id}",
                "GET /v1/worklist?care_manager=Dube%20N.",
                "POST /v1/outcomes",
                "POST /v1/ingest/members",
                "POST /v1/ingest/claims",
                "POST /admin/replay-seed",
                "POST /admin/recompute"));
        return body;
    }

    /** Aggregates only. No member-level data is shown here. */
    @GetMapping("/admin/status")
    public Map<String, Object> status(@RequestAttribute(ApiKeyAuthFilter.TENANT_ATTR) String tenant) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tenant", tenant);
        body.put("counts", store.counts(tenant));
        body.put("source_member_rows_by_schema", store.memberRowsBySchema(tenant));
        body.put("last_merge", store.lastMergeRun(tenant).orElse(null));
        body.put("recent_ingest_runs", store.recentBatches(tenant, 10));
        body.put("dead_letters", store.deadLetters(tenant, 10));
        body.put("data_quality_flags", flagCounts(tenant));
        body.put("worklist_sizes", worklistSizes(tenant));
        return body;
    }

    private Map<String, Integer> flagCounts(String tenant) {
        Map<String, Integer> counts = new TreeMap<>();
        for (JsonNode g : goldens(tenant)) {
            g.path("data_quality_flags").forEach(f -> counts.merge(f.asText(), 1, Integer::sum));
            if (!g.path("conflicts").isEmpty()) {
                counts.merge("records_with_conflicts", 1, Integer::sum);
            }
        }
        return counts;
    }

    private Map<String, Long> worklistSizes(String tenant) {
        Map<String, Long> sizes = new TreeMap<>();
        for (JsonNode g : goldens(tenant)) {
            String cm = g.path("care_manager").asText(null);
            if (cm != null && !g.path("contactability").path("do_not_contact").asBoolean()) {
                sizes.merge(cm, 1L, Long::sum);
            }
        }
        return sizes;
    }

    private List<JsonNode> goldens(String tenant) {
        return store.allGoldenPayloads(tenant).stream().map(json -> {
            try {
                return mapper.readTree(json);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).toList();
    }
}
