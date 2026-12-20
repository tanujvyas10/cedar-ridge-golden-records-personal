package com.cedarridge.golden.store;

import com.cedarridge.golden.merge.ClaimRow;
import com.cedarridge.golden.merge.GoldenMember;
import com.cedarridge.golden.merge.OutcomeEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** All queries take tenantId as the first argument; there is no cross-tenant read path. */
@Repository
public class GoldenStore {

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public GoldenStore(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public record StoredMemberRow(String rowHash, String memberId, LocalDate snapshotDate, String rawJson, String schemaVersion) {
    }

    public record BatchSummary(long id, String kind, String sourceName, String status, int rowsReceived,
                               int rowsNew, int rowsDuplicate, int rowsRejected, OffsetDateTime receivedAt) {
    }

    // ---- batches -----------------------------------------------------------------------

    public long createBatch(String tenant, String kind, String sourceName, String fileHash, String status) {
        jdbc.sql("""
                        INSERT INTO ingest_batch (tenant_id, kind, source_name, file_hash, status,
                            rows_received, rows_new, rows_duplicate, rows_rejected, received_at)
                        VALUES (?, ?, ?, ?, ?, 0, 0, 0, 0, ?)""")
                .params(tenant, kind, sourceName, fileHash, status, now())
                .update();
        return jdbc.sql("SELECT MAX(id) FROM ingest_batch WHERE tenant_id = ? AND file_hash = ?")
                .params(tenant, fileHash).query(Long.class).single();
    }

    public void finishBatch(String tenant, long batchId, String status, int received, int fresh, int dup, int rejected) {
        jdbc.sql("""
                        UPDATE ingest_batch SET status = ?, rows_received = ?, rows_new = ?, rows_duplicate = ?,
                            rows_rejected = ? WHERE tenant_id = ? AND id = ?""")
                .params(status, received, fresh, dup, rejected, tenant, batchId)
                .update();
    }

    public boolean fileAlreadyIngested(String tenant, String fileHash) {
        return jdbc.sql("SELECT COUNT(*) FROM ingest_batch WHERE tenant_id = ? AND file_hash = ? AND status = 'COMPLETED'")
                .params(tenant, fileHash).query(Long.class).single() > 0;
    }

    public List<BatchSummary> recentBatches(String tenant, int limit) {
        return jdbc.sql("""
                        SELECT id, kind, source_name, status, rows_received, rows_new, rows_duplicate, rows_rejected, received_at
                        FROM ingest_batch WHERE tenant_id = ? ORDER BY id DESC LIMIT ?""")
                .params(tenant, limit)
                .query((rs, i) -> new BatchSummary(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getInt(8), rs.getObject(9, OffsetDateTime.class)))
                .list();
    }

    // ---- idempotent inserts: insert-if-absent, with the unique constraint as backstop ----

    public boolean insertMemberRow(String tenant, String rowHash, String memberId, LocalDate snapshot, String raw,
                                   long batchId, String schemaVersion) {
        return jdbc.sql("""
                        INSERT INTO source_member_row (tenant_id, row_hash, member_id, snapshot_date, raw_json, batch_id,
                                                       ingested_at, schema_version)
                        SELECT ?, ?, ?, ?, ?, ?, ?, ? WHERE NOT EXISTS
                            (SELECT 1 FROM source_member_row WHERE tenant_id = ? AND row_hash = ?)""")
                .params(tenant, rowHash, memberId, snapshot, raw, batchId, now(), schemaVersion, tenant, rowHash)
                .update() == 1;
    }

    public boolean insertClaim(String tenant, String rowHash, ClaimRow c, long batchId) {
        return jdbc.sql("""
                        INSERT INTO source_claim (tenant_id, row_hash, member_id, code, service_date, received_date, note, batch_id, ingested_at)
                        SELECT ?, ?, ?, ?, ?, ?, ?, ?, ? WHERE NOT EXISTS
                            (SELECT 1 FROM source_claim WHERE tenant_id = ? AND row_hash = ?)""")
                .params(tenant, rowHash, c.memberId(), c.code(), c.serviceDate(), c.receivedDate(), c.note(), batchId, now(),
                        tenant, rowHash)
                .update() == 1;
    }

    public boolean insertDeadLetter(String tenant, String rowHash, String kind, String reason, String raw, long batchId) {
        return jdbc.sql("""
                        INSERT INTO dead_letter (tenant_id, row_hash, kind, reason, raw_json, batch_id, created_at)
                        SELECT ?, ?, ?, ?, ?, ?, ? WHERE NOT EXISTS
                            (SELECT 1 FROM dead_letter WHERE tenant_id = ? AND row_hash = ?)""")
                .params(tenant, rowHash, kind, reason, raw, batchId, now(), tenant, rowHash)
                .update() == 1;
    }

    public boolean insertOutcome(String tenant, String idempotencyKey, OutcomeEvent o) {
        return jdbc.sql("""
                        INSERT INTO outreach_outcome (tenant_id, idempotency_key, member_id, contacted_at, outcome, recorded_at)
                        SELECT ?, ?, ?, ?, ?, ? WHERE NOT EXISTS
                            (SELECT 1 FROM outreach_outcome WHERE tenant_id = ? AND idempotency_key = ?)""")
                .params(tenant, idempotencyKey, o.memberId(), o.contactedAt().atOffset(ZoneOffset.UTC), o.outcome(), now(),
                        tenant, idempotencyKey)
                .update() == 1;
    }

    // ---- merge inputs ------------------------------------------------------------------

    public List<StoredMemberRow> memberRows(String tenant) {
        return jdbc.sql("SELECT row_hash, member_id, snapshot_date, raw_json, schema_version FROM source_member_row WHERE tenant_id = ?")
                .param(tenant)
                .query((rs, i) -> new StoredMemberRow(rs.getString(1), rs.getString(2),
                        rs.getObject(3, LocalDate.class), rs.getString(4), rs.getString(5)))
                .list();
    }

    public Map<String, Integer> memberRowsBySchema(String tenant) {
        Map<String, Integer> out = new java.util.TreeMap<>();
        jdbc.sql("SELECT schema_version, COUNT(*) FROM source_member_row WHERE tenant_id = ? GROUP BY schema_version")
                .param(tenant)
                .query((rs, i) -> out.put(rs.getString(1), rs.getInt(2)))
                .list();
        return out;
    }

    public List<ClaimRow> claims(String tenant) {
        return jdbc.sql("SELECT member_id, code, service_date, received_date, note FROM source_claim WHERE tenant_id = ?")
                .param(tenant)
                .query((rs, i) -> new ClaimRow(rs.getString(1), rs.getString(2), rs.getObject(3, LocalDate.class),
                        rs.getObject(4, LocalDate.class), rs.getString(5)))
                .list();
    }

    public List<OutcomeEvent> outcomes(String tenant) {
        return jdbc.sql("SELECT member_id, contacted_at, outcome FROM outreach_outcome WHERE tenant_id = ?")
                .param(tenant)
                .query((rs, i) -> new OutcomeEvent(rs.getString(1), rs.getObject(2, OffsetDateTime.class).toInstant(),
                        rs.getString(3)))
                .list();
    }

    // ---- golden records ----------------------------------------------------------------

    /** Replaces a tenant's golden records wholesale; called inside the ingest transaction. */
    public void replaceGoldens(String tenant, List<GoldenMember> goldens) {
        jdbc.sql("DELETE FROM member_alias WHERE tenant_id = ?").param(tenant).update();
        jdbc.sql("DELETE FROM golden_member WHERE tenant_id = ?").param(tenant).update();
        for (GoldenMember g : goldens) {
            jdbc.sql("""
                            INSERT INTO golden_member (tenant_id, golden_id, care_manager, do_not_contact, priority_score, payload)
                            VALUES (?, ?, ?, ?, ?, ?)""")
                    .params(tenant, g.goldenId(), g.careManager(), g.contactability().doNotContact(),
                            g.priority().score(), toJson(g))
                    .update();
            for (String memberId : g.sourceMemberIds()) {
                jdbc.sql("INSERT INTO member_alias (tenant_id, member_id, golden_id) VALUES (?, ?, ?)")
                        .params(tenant, memberId, g.goldenId()).update();
            }
        }
    }

    public Optional<String> goldenPayloadByMemberId(String tenant, String memberId) {
        return jdbc.sql("""
                        SELECT g.payload FROM member_alias a
                        JOIN golden_member g ON g.tenant_id = a.tenant_id AND g.golden_id = a.golden_id
                        WHERE a.tenant_id = ? AND a.member_id = ?""")
                .params(tenant, memberId).query(String.class).optional();
    }

    public List<String> worklist(String tenant, String careManager, int limit, int offset) {
        return jdbc.sql("""
                        SELECT payload FROM golden_member
                        WHERE tenant_id = ? AND care_manager = ? AND do_not_contact = FALSE
                        ORDER BY priority_score DESC, golden_id ASC LIMIT ? OFFSET ?""")
                .params(tenant, careManager, limit, offset).query(String.class).list();
    }

    public long worklistSize(String tenant, String careManager) {
        return jdbc.sql("SELECT COUNT(*) FROM golden_member WHERE tenant_id = ? AND care_manager = ? AND do_not_contact = FALSE")
                .params(tenant, careManager).query(Long.class).single();
    }

    public List<String> allGoldenPayloads(String tenant) {
        return jdbc.sql("SELECT payload FROM golden_member WHERE tenant_id = ? ORDER BY golden_id")
                .param(tenant).query(String.class).list();
    }

    public void recordMergeRun(String tenant, int sourceRows, int goldens, int merged, int conflicts, long durationMs) {
        jdbc.sql("""
                        INSERT INTO merge_run (tenant_id, finished_at, source_rows, golden_records, merged_clusters, conflicts, duration_ms)
                        VALUES (?, ?, ?, ?, ?, ?, ?)""")
                .params(tenant, now(), sourceRows, goldens, merged, conflicts, durationMs).update();
    }

    // ---- status ------------------------------------------------------------------------

    public Map<String, Object> counts(String tenant) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("source_member_rows", count("SELECT COUNT(*) FROM source_member_row WHERE tenant_id = ?", tenant));
        m.put("distinct_source_member_ids", count("SELECT COUNT(DISTINCT member_id) FROM source_member_row WHERE tenant_id = ?", tenant));
        m.put("golden_records", count("SELECT COUNT(*) FROM golden_member WHERE tenant_id = ?", tenant));
        m.put("do_not_contact", count("SELECT COUNT(*) FROM golden_member WHERE tenant_id = ? AND do_not_contact = TRUE", tenant));
        m.put("claims", count("SELECT COUNT(*) FROM source_claim WHERE tenant_id = ?", tenant));
        m.put("outcomes", count("SELECT COUNT(*) FROM outreach_outcome WHERE tenant_id = ?", tenant));
        m.put("dead_letters", count("SELECT COUNT(*) FROM dead_letter WHERE tenant_id = ?", tenant));
        m.put("ingest_runs", count("SELECT COUNT(*) FROM ingest_batch WHERE tenant_id = ?", tenant));
        return m;
    }

    public Optional<Map<String, Object>> lastMergeRun(String tenant) {
        return jdbc.sql("""
                        SELECT finished_at, source_rows, golden_records, merged_clusters, conflicts, duration_ms
                        FROM merge_run WHERE tenant_id = ? ORDER BY id DESC LIMIT 1""")
                .param(tenant)
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("finished_at", rs.getObject(1, OffsetDateTime.class));
                    m.put("source_rows", rs.getInt(2));
                    m.put("golden_records", rs.getInt(3));
                    m.put("merged_clusters", rs.getInt(4));
                    m.put("conflicts", rs.getInt(5));
                    m.put("duration_ms", rs.getLong(6));
                    return m;
                }).optional();
    }

    public List<Map<String, Object>> deadLetters(String tenant, int limit) {
        return jdbc.sql("SELECT id, kind, reason, batch_id, created_at FROM dead_letter WHERE tenant_id = ? ORDER BY id DESC LIMIT ?")
                .params(tenant, limit)
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong(1));
                    m.put("kind", rs.getString(2));
                    m.put("reason", rs.getString(3));
                    m.put("batch_id", rs.getLong(4));
                    m.put("created_at", rs.getObject(5, OffsetDateTime.class));
                    return m;
                }).list();
    }

    private long count(String sql, String tenant) {
        return jdbc.sql(sql).param(tenant).query(Long.class).single();
    }

    private String toJson(GoldenMember g) {
        try {
            return mapper.writeValueAsString(g);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }
}
