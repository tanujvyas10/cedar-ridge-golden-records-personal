package com.cedarridge.golden.api;

import com.cedarridge.golden.auth.ApiKeyAuthFilter;
import com.cedarridge.golden.ingest.IngestService;
import com.cedarridge.golden.ingest.IngestService.IngestResult;
import com.cedarridge.golden.ingest.SeedLoader;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;

@RestController
public class IngestController {

    private final IngestService ingest;
    private final SeedLoader seed;

    public IngestController(IngestService ingest, SeedLoader seed) {
        this.ingest = ingest;
        this.seed = seed;
    }

    /** Body is one page of the member export, v1 ({snapshot_date, data}) or v2 ({schemaVersion, extractedAt, members}). */
    @PostMapping("/v1/ingest/members")
    public IngestResult members(@RequestAttribute(ApiKeyAuthFilter.TENANT_ATTR) String tenant,
                                @RequestParam(value = "source", defaultValue = "api-upload") String source,
                                @RequestBody JsonNode body) {
        return ingest.ingestMembers(tenant, source, body);
    }

    @PostMapping("/v1/ingest/claims")
    public IngestResult claims(@RequestAttribute(ApiKeyAuthFilter.TENANT_ATTR) String tenant,
                               @RequestParam(value = "source", defaultValue = "api-upload") String source,
                               @RequestBody JsonNode body) {
        return ingest.ingestClaims(tenant, source, body);
    }

    /**
     * Rebuilds the caller's golden records from stored rows. Run after flipping
     * V2_READER_ENABLED so v2 rows are included again or excluded (rollback). Idempotent.
     */
    @PostMapping("/admin/recompute")
    public java.util.Map<String, String> recompute(@RequestAttribute(ApiKeyAuthFilter.TENANT_ATTR) String tenant) {
        ingest.recomputeNow(tenant);
        return java.util.Map.of("status", "recomputed");
    }

    /** Replays the bundled export files into the caller's tenant. Safe to call repeatedly. */
    @PostMapping("/admin/replay-seed")
    public List<IngestResult> replaySeed(@RequestAttribute(ApiKeyAuthFilter.TENANT_ATTR) String tenant) throws IOException {
        return seed.load(tenant);
    }
}
