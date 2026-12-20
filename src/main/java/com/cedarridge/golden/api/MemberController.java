package com.cedarridge.golden.api;

import com.cedarridge.golden.auth.ApiKeyAuthFilter;
import com.cedarridge.golden.ingest.IngestService;
import com.cedarridge.golden.store.GoldenStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
public class MemberController {

    private static final int MAX_LIMIT = 200;

    private final GoldenStore store;
    private final IngestService ingest;
    private final ObjectMapper mapper;

    public MemberController(GoldenStore store, IngestService ingest, ObjectMapper mapper) {
        this.store = store;
        this.ingest = ingest;
        this.mapper = mapper;
    }

    /** Any source member id (including a merged duplicate's id) resolves to its golden record. */
    @GetMapping("/v1/members/{memberId}")
    public ResponseEntity<JsonNode> lookup(@RequestAttribute(ApiKeyAuthFilter.TENANT_ATTR) String tenant,
                                           @PathVariable String memberId) throws Exception {
        return store.goldenPayloadByMemberId(tenant, memberId)
                .map(this::read)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).build());
    }

    /** Prioritised worklist for one care manager. Do-not-contact members never appear here. */
    @GetMapping("/v1/worklist")
    public Map<String, Object> worklist(@RequestAttribute(ApiKeyAuthFilter.TENANT_ATTR) String tenant,
                                        @RequestParam("care_manager") String careManager,
                                        @RequestParam(value = "limit", defaultValue = "50") int limit,
                                        @RequestParam(value = "offset", defaultValue = "0") int offset) {
        if (careManager.isBlank() || limit < 1 || offset < 0) {
            throw new IngestService.InvalidPayloadException("care_manager is required; limit >= 1; offset >= 0");
        }
        int bounded = Math.min(limit, MAX_LIMIT);
        List<JsonNode> items = store.worklist(tenant, careManager, bounded, offset).stream().map(this::read).toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("care_manager", careManager);
        body.put("total", store.worklistSize(tenant, careManager));
        body.put("limit", bounded);
        body.put("offset", offset);
        body.put("items", items);
        return body;
    }

    public record OutcomeRequest(String memberId, String contactedAt, String outcome) {
    }

    /** Persists an outreach outcome. Merged by contacted_at (event time), so late arrivals never overwrite newer contacts. */
    @PostMapping("/v1/outcomes")
    public ResponseEntity<Map<String, Object>> recordOutcome(@RequestAttribute(ApiKeyAuthFilter.TENANT_ATTR) String tenant,
                                                             @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                                             @RequestBody OutcomeRequest req) {
        if (req.memberId() == null || req.memberId().isBlank()) {
            throw new IngestService.InvalidPayloadException("member_id is required");
        }
        Instant contactedAt = parseInstant(req.contactedAt());
        boolean created = ingest.recordOutcome(tenant, req.memberId(), contactedAt, req.outcome(), idempotencyKey);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("recorded", created);
        body.put("duplicate", !created);
        return ResponseEntity.status(created ? HttpStatus.CREATED : HttpStatus.OK).body(body);
    }

    private static Instant parseInstant(String value) {
        if (value == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException e) {
            throw new IngestService.InvalidPayloadException("contacted_at must be ISO-8601 with an offset");
        }
    }

    private JsonNode read(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
