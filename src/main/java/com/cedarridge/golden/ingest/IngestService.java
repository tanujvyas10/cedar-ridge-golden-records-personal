package com.cedarridge.golden.ingest;

import com.cedarridge.golden.ingest.MemberNormalizer.Accepted;
import com.cedarridge.golden.ingest.MemberNormalizer.Rejected;
import com.cedarridge.golden.merge.ClaimRow;
import com.cedarridge.golden.merge.GoldenMember;
import com.cedarridge.golden.merge.MemberRow;
import com.cedarridge.golden.merge.MergeEngine;
import com.cedarridge.golden.merge.OutcomeEvent;
import com.cedarridge.golden.store.GoldenStore;
import com.cedarridge.golden.store.GoldenStore.StoredMemberRow;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Idempotency is layered: a whole-file hash short-circuits exact replays, a per-row content hash
 * (unique per tenant) drops rows already seen in any file, and golden records are recomputed
 * from the stored row set, so nothing is ever counted twice.
 *
 * Logs carry only tenant, batch ids and counts. Never member identifiers or attributes.
 */
@Service
public class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    public static final Set<String> OUTCOMES = Set.of("reached", "voicemail", "no_answer", "wrong_number", OutcomeEvent.OPTED_OUT);

    private final GoldenStore store;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;
    private final MergeEngine engine = new MergeEngine();
    private final Map<String, ReentrantLock> tenantLocks = new ConcurrentHashMap<>();

    private final boolean v2Enabled;

    public IngestService(GoldenStore store, TransactionTemplate tx, ObjectMapper mapper, MeterRegistry metrics,
                         @Value("${app.ingest.v2-enabled:true}") boolean v2Enabled) {
        this.v2Enabled = v2Enabled;
        this.store = store;
        this.tx = tx;
        this.mapper = mapper;
        this.metrics = metrics;
    }

    public record IngestResult(long batchId, String status, int rowsReceived, int rowsNew, int rowsDuplicate,
                               int rowsRejected) {
    }

    public static class InvalidPayloadException extends RuntimeException {
        public InvalidPayloadException(String message) {
            super(message);
        }
    }

    public static class UnknownMemberException extends RuntimeException {
    }

    // ---- members -----------------------------------------------------------------------

    /**
     * Accepts a page of either export version on the same endpoint:
     * v1 {snapshot_date, data[]} or v2 {schemaVersion "2.x", extractedAt, members[]}.
     * Rows are detected one by one, so a drop that mixes both versions is fine.
     */
    public IngestResult ingestMembers(String tenant, String sourceName, JsonNode envelope) {
        if (envelope == null || !envelope.isObject()) {
            throw new InvalidPayloadException("expected a member export object");
        }
        boolean v2File = envelope.has("members") || envelope.has("schemaVersion");
        JsonNode data = envelope.get(v2File ? "members" : "data");
        if (data == null || !data.isArray()) {
            throw new InvalidPayloadException(v2File ? "expected an object with a 'members' array"
                    : "expected an object with a 'data' array");
        }
        if (v2File) {
            String version = text(envelope, "schemaVersion");
            if (version == null || !version.startsWith("2.")) {
                throw new InvalidPayloadException("unsupported schemaVersion; this reader handles 2.x");
            }
        }
        LocalDate snapshot = v2File ? V2MemberAdapter.snapshotDate(envelope) : parseDate(envelope.get("snapshot_date"));
        if (snapshot == null) {
            throw new InvalidPayloadException(v2File ? "extractedAt (ISO-8601 with offset) is required"
                    : "snapshot_date (YYYY-MM-DD) is required");
        }
        if (!v2Enabled) {
            for (JsonNode row : data) {
                if (V2MemberAdapter.isV2Row(row)) {
                    throw new InvalidPayloadException("member export v2 reader is disabled (app.ingest.v2-enabled=false)");
                }
            }
        }
        return withTenantLock(tenant, () -> tx.execute(status -> {
            String fileHash = Hashing.rowHash("members", envelope);
            if (store.fileAlreadyIngested(tenant, fileHash)) {
                return duplicateFile(tenant, "members", sourceName, fileHash, data.size());
            }
            long batchId = store.createBatch(tenant, "members", sourceName, fileHash, "RUNNING");
            int fresh = 0, dup = 0, rejected = 0;
            for (JsonNode row : data) {
                String version = V2MemberAdapter.isV2Row(row) ? MemberRow.V2 : MemberRow.V1;
                // v1 keeps its original hash scope so rows stored before v2 existed still dedupe.
                String scope = MemberRow.V1.equals(version) ? "member|" : "member-v2|";
                String rowHash = Hashing.rowHash(scope + snapshot, row);
                String raw = Hashing.canonicalJson(row);
                switch (MemberNormalizer.normalize(row, snapshot, rowHash, version)) {
                    case Rejected r -> {
                        store.insertDeadLetter(tenant, rowHash, MemberRow.V1.equals(version) ? "member" : "member-v2", r.reason(), raw, batchId);
                        rejected++;
                    }
                    case Accepted a -> {
                        if (store.insertMemberRow(tenant, rowHash, a.row().memberId(), snapshot, raw, batchId, version)) {
                            fresh++;
                        } else {
                            dup++;
                        }
                    }
                }
            }
            store.finishBatch(tenant, batchId, "COMPLETED", data.size(), fresh, dup, rejected);
            if (fresh > 0) {
                recompute(tenant);
            }
            return finish(tenant, "members", new IngestResult(batchId, "COMPLETED", data.size(), fresh, dup, rejected));
        }));
    }

    /** Rebuilds golden records from stored rows; used after flipping the v2 reader flag. */
    public void recomputeNow(String tenant) {
        withTenantLock(tenant, () -> tx.execute(status -> {
            recompute(tenant);
            return null;
        }));
    }

    // ---- claims ------------------------------------------------------------------------

    public IngestResult ingestClaims(String tenant, String sourceName, JsonNode envelope) {
        JsonNode data = envelope == null ? null : envelope.get("data");
        if (data == null || !data.isArray()) {
            throw new InvalidPayloadException("expected an object with a 'data' array");
        }
        return withTenantLock(tenant, () -> tx.execute(status -> {
            String fileHash = Hashing.rowHash("claims", envelope);
            if (store.fileAlreadyIngested(tenant, fileHash)) {
                return duplicateFile(tenant, "claims", sourceName, fileHash, data.size());
            }
            long batchId = store.createBatch(tenant, "claims", sourceName, fileHash, "RUNNING");
            int fresh = 0, dup = 0, rejected = 0;
            for (JsonNode row : data) {
                String rowHash = Hashing.rowHash("claim", row);
                String memberId = text(row, "mbr_id");
                String code = text(row, "code");
                LocalDate service = parseDate(row.get("service_date"));
                if (memberId == null || code == null || service == null) {
                    store.insertDeadLetter(tenant, rowHash, "claim", "mbr_id, code and service_date are required",
                            Hashing.canonicalJson(row), batchId);
                    rejected++;
                    continue;
                }
                ClaimRow claim = new ClaimRow(memberId, code, service, parseDate(row.get("received_date")), text(row, "note"));
                if (store.insertClaim(tenant, rowHash, claim, batchId)) {
                    fresh++;
                } else {
                    dup++;
                }
            }
            store.finishBatch(tenant, batchId, "COMPLETED", data.size(), fresh, dup, rejected);
            if (fresh > 0) {
                recompute(tenant);
            }
            return finish(tenant, "claims", new IngestResult(batchId, "COMPLETED", data.size(), fresh, dup, rejected));
        }));
    }

    // ---- outcomes ----------------------------------------------------------------------

    /** Returns true if newly recorded, false if this idempotency key was already seen. */
    public boolean recordOutcome(String tenant, String memberId, Instant contactedAt, String outcome, String idempotencyKey) {
        if (!OUTCOMES.contains(outcome)) {
            throw new InvalidPayloadException("outcome must be one of " + OUTCOMES);
        }
        if (contactedAt == null) {
            throw new InvalidPayloadException("contacted_at (ISO-8601 with offset) is required");
        }
        Boolean created = withTenantLock(tenant, () -> tx.execute(status -> {
            if (store.goldenPayloadByMemberId(tenant, memberId).isEmpty()) {
                throw new UnknownMemberException();
            }
            String key = idempotencyKey != null ? idempotencyKey
                    : Hashing.sha256(Map.of("member_id", memberId, "contacted_at", contactedAt.toString(), "outcome", outcome));
            boolean isNew = store.insertOutcome(tenant, key, new OutcomeEvent(memberId, contactedAt, outcome));
            if (isNew) {
                recompute(tenant);
            }
            return isNew;
        }));
        metrics.counter("golden_outcomes_total", "tenant", tenant, "result", Boolean.TRUE.equals(created) ? "new" : "duplicate")
                .increment();
        return Boolean.TRUE.equals(created);
    }

    // ---- merge -------------------------------------------------------------------------

    private void recompute(String tenant) {
        long start = System.nanoTime();
        List<StoredMemberRow> stored = store.memberRows(tenant);
        List<MemberRow> rows = new ArrayList<>(stored.size());
        for (StoredMemberRow s : stored) {
            if (MemberRow.V2.equals(s.schemaVersion()) && !v2Enabled) {
                continue; // reader switched off: v2 rows stay stored but stop influencing golden records
            }
            if (MemberNormalizer.normalize(readTree(s.rawJson()), s.snapshotDate(), s.rowHash(), s.schemaVersion())
                    instanceof Accepted a) {
                rows.add(a.row());
            }
        }
        List<GoldenMember> goldens = engine.merge(rows, store.outcomes(tenant), store.claims(tenant));
        store.replaceGoldens(tenant, goldens);
        int merged = (int) goldens.stream().filter(g -> g.sourceMemberIds().size() > 1).count();
        int conflicts = goldens.stream().mapToInt(g -> g.conflicts().size()).sum();
        long ms = (System.nanoTime() - start) / 1_000_000;
        store.recordMergeRun(tenant, rows.size(), goldens.size(), merged, conflicts, ms);
        log.atInfo().setMessage("merge completed")
                .addKeyValue("tenant", tenant).addKeyValue("source_rows", rows.size())
                .addKeyValue("golden_records", goldens.size()).addKeyValue("merged_clusters", merged)
                .addKeyValue("conflicts", conflicts).addKeyValue("duration_ms", ms).log();
    }

    // ---- helpers -----------------------------------------------------------------------

    private IngestResult duplicateFile(String tenant, String kind, String sourceName, String fileHash, int size) {
        long batchId = store.createBatch(tenant, kind, sourceName, fileHash, "DUPLICATE_FILE");
        store.finishBatch(tenant, batchId, "DUPLICATE_FILE", size, 0, size, 0);
        return finish(tenant, kind, new IngestResult(batchId, "DUPLICATE_FILE", size, 0, size, 0));
    }

    private IngestResult finish(String tenant, String kind, IngestResult r) {
        metrics.counter("golden_ingest_rows_total", "tenant", tenant, "kind", kind, "result", "new").increment(r.rowsNew());
        metrics.counter("golden_ingest_rows_total", "tenant", tenant, "kind", kind, "result", "duplicate").increment(r.rowsDuplicate());
        metrics.counter("golden_ingest_rows_total", "tenant", tenant, "kind", kind, "result", "rejected").increment(r.rowsRejected());
        log.atInfo().setMessage("ingest batch finished")
                .addKeyValue("tenant", tenant).addKeyValue("kind", kind).addKeyValue("batch_id", r.batchId())
                .addKeyValue("status", r.status()).addKeyValue("rows_received", r.rowsReceived())
                .addKeyValue("rows_new", r.rowsNew()).addKeyValue("rows_duplicate", r.rowsDuplicate())
                .addKeyValue("rows_rejected", r.rowsRejected()).log();
        return r;
    }

    /** Single-instance serialization per tenant; the DB unique constraints are the backstop. */
    private <T> T withTenantLock(String tenant, Supplier<T> work) {
        ReentrantLock lock = tenantLocks.computeIfAbsent(tenant, t -> new ReentrantLock());
        lock.lock();
        try {
            return work.get();
        } finally {
            lock.unlock();
        }
    }

    private JsonNode readTree(String json) {
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored row is not valid JSON", e);
        }
    }

    private static LocalDate parseDate(JsonNode node) {
        if (node == null || node.isNull() || node.asText().isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(node.asText().trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() || v.asText().isBlank() ? null : v.asText().trim();
    }
}
