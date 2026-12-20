# Cedar Ridge – golden member records

A backend service that ingests Cedar Ridge member exports and merges them into golden member records. Care-management agents and apps read those records through an API.

**Stack:** Java 21, Spring Boot 3.5, Spring JDBC, Flyway, H2 (or Postgres via `DATABASE_URL`), Micrometer/Prometheus.

## Run

```bash
mvn spring-boot:run                     # http://localhost:8080, bundled exports auto-load
mvn test                                # 63 tests: merge, idempotency, concurrency, priority, opt-out, claims, tenancy
docker build -t golden . && docker run -p 8080:8080 golden
```

Deploy (Fly.io): `fly launch --copy-config --no-deploy` (pick a unique app name), then `fly secrets set API_KEYS='<key>:cedar-ridge'` and `fly deploy`.

| Env var | Default | Purpose |
|---|---|---|
| `API_KEYS` | two demo keys | `key:tenant,key:tenant`; the key decides the tenant |
| `DATABASE_URL` | H2 file `./data/golden` | JDBC URL; Postgres works with the same migrations |
| `SEED_ON_STARTUP` / `SEED_TENANT` | `true` / `cedar-ridge` | load the bundled exports at boot (idempotent) |
| `V2_READER_ENABLED` | `true` | Northstar export v2 reader. `false` = v2 uploads get 400 and stored v2 rows are left out of the next recompute (rollback switch) |
| `SEED_INCLUDE_V2` | `true` | also seed `members_v2_overlap.json` at boot |
| `PUBLIC_STATUS_TENANT` | `cedar-ridge` | tenant shown at `GET /admin/status` without a key; blank requires a key |
| `PUBLIC_DEMO_KEY` | `demo-cedar-ridge-key` | demo key shown on `/`; blank hides it |

Demo keys guard synthetic data only. `demo-cedar-ridge-key` is the `cedar-ridge` tenant. `demo-other-tenant-key` is an empty tenant, there to demonstrate isolation.

## API

Public (open in a browser, no key): `GET /` (index with the demo key and example calls), `/healthz`, `/readyz` (includes the DB check), `GET /admin/status` (aggregates only), `/actuator/prometheus`.
Everything else needs the `X-API-Key` header.

| Endpoint | Purpose |
|---|---|
| `GET /v1/members/{member_id}` | Golden record. Any source ID, including a merged duplicate's ID, resolves to it |
| `GET /v1/worklist?care_manager=Dube%20N.&limit=50&offset=0` | Prioritised worklist for one care manager. Do-not-contact members never appear |
| `POST /v1/outcomes` | Record an outreach outcome (`reached`, `voicemail`, `no_answer`, `wrong_number`, `opted_out`). Optional `Idempotency-Key` header |
| `POST /v1/ingest/members` | One export page, exactly as `GET /v1/members?page=N` returns it |
| `POST /v1/ingest/claims` | Claims feed |
| `GET /admin/status` | Ingest counts, last merge, recent runs, dead letters, data-quality flag counts, worklist sizes. Aggregates only. Public for the demo tenant; with a key it shows the key's tenant |
| `POST /admin/replay-seed` | Re-ingest the bundled files to prove replays are no-ops |
| `POST /admin/recompute` | Rebuild the tenant's golden records from stored rows (run after flipping `V2_READER_ENABLED`). Idempotent |

```bash
H='X-API-Key: demo-cedar-ridge-key'
curl -H "$H" localhost:8080/admin/status
curl -H "$H" localhost:8080/v1/members/SYN-M-206419      # resolves to golden SYN-M-070894
curl -H "$H" "localhost:8080/v1/worklist?care_manager=Jackson%20D.&limit=5"
curl -H "$H" -H 'Content-Type: application/json' -H 'Idempotency-Key: call-123' \
  -d '{"member_id":"SYN-M-086789","contacted_at":"2026-12-09T10:00:00-05:00","outcome":"reached"}' localhost:8080/v1/outcomes
```

## How it works

**Idempotency, in three layers:**
1. A whole-file hash turns an exact replay into a no-op `DUPLICATE_FILE` run.
2. A per-row SHA-256 over canonical JSON (snapshot date + row) has a unique index per tenant. A re-ordered or re-formatted file still adds nothing.
3. Golden records are a pure function of the stored row set (`MergeEngine`) and are recomputed after new rows land. Replays and arrival order cannot change them, and a test shuffles the inputs 20 times to prove it.

Outcomes are deduplicated by `Idempotency-Key`, or by a hash of member + time + outcome when no key is sent.

**Merge (event time, not arrival order):**
- **Same person:** same last name + birth year + a valid phone, *and* compatible first names (nickname map, or a prefix of 3+ characters). The golden ID is the lowest source ID.
- **Attributes:** come from the highest-ranked source: newest `snapshot_date`, then newest contact event, then lowest member ID. That ordering is deterministic.
- **Last contact:** the max *instant* across export rows and recorded outcomes, with mixed offsets compared in UTC. A late-arriving older outcome never overwrites a newer one.
- **Open gaps:** the union across duplicates. A gap open in any source stays open.
- **Risk:** the max, which is conservative for prioritisation.
- **Name:** the longest first name wins (full name over nickname).
- **Do-not-contact:** "most restrictive wins". Any opted-out source row, any `opted_out` outcome, or any `deceased_date` excludes the member.
- **Audit:** every golden record carries `source_member_ids`, `source_row_hashes`, per-field `provenance`, and `conflicts` showing each source's value and how it was resolved.

**Priority:** `risk_score × 10 + open_gaps × 8 + min(days since last contact, 90) / 3`. A member with no valid contact gets the full 30 recency points. Recency is measured against the export's `as_of` date, not the wall clock, so ranking is reproducible. Each item returns its `reasons` and a `suggested_action`:
- `call`
- `verify_phone` (last outcome was `wrong_number`)
- `find_contact_info` (no dialable phone)

**Auth (why API keys):** callers are care-management agents and apps, i.e. machine-to-machine, so a per-tenant API key in `X-API-Key` is the simplest scheme that also carries the tenant. Keys are compared in constant time, and a missing or wrong key gets `401`. Only aggregate, non-identifying views are public, so reviewers can open the deployed link without signing in. OAuth/JWT with scopes and per-user identity is the production path.

**Tenancy:** the tenant comes only from the API key. Every table has `tenant_id` in its keys and unique constraints, and every query is tenant-scoped. There is no endpoint that takes a tenant parameter.

**Logs:** structured JSON (logstash format) with only tenant, batch IDs and counts. Error responses never echo payloads. Rows that fail validation go to `dead_letter` (idempotent) instead of failing the batch.

## Northstar export v2 (Stage 3)

`POST /v1/ingest/members` now takes either export version, unchanged URL and response:

- v1: `{snapshot_date, data: [...]}`
- v2: `{schemaVersion: "2.x", extractedAt, members: [...]}`

Each row is detected on its own (`memberId` vs `mbr_id`), so one drop can mix both. v2 rows are stored as received, with `schema_version = 'v2'` (Flyway `V2`). On every recompute they are mapped to the v1 field shape by `V2MemberAdapter`, then go through the same normalizer and merge. The mapping is:

- `riskScore` (a string) becomes a number. A non-decimal value is dead-lettered.
- `consent.outreach`: `revoked` → opted out, `granted` → not opted out, missing → unrecorded. Any other value is treated as opted out.
- `deceasedOn` → deceased.
- `extractedAt` → snapshot date, taken as the UTC calendar date.

v1 row hashes keep their old scope, so rows stored before v2 existed still dedupe. Nothing already stored was rewritten.

**ID collision found in the sample.** All 4 IDs that appear in both versions (720246, 316610, 431684, 530524) name a different person in v2: last name and birth year both differ. "Newest extract wins" would have replaced 4 people on Jackson D.'s list with strangers, and moved one of them to Brooks T. So during the overlap, **v1 is the identity anchor for an ID**:

- A v2 row that agrees with v1 on last name, birth year and a compatible first name merges into the same golden record. It does not create a duplicate, and its newer values win.
- A v2 row that names someone else is quarantined. It is not merged and overrides nothing, and the golden record gets the flag `v2_row_identity_mismatch_quarantined`, which is counted on `/admin/status`.
- If a quarantined row carries revoked consent or a death notice, the ID is held from outreach. The reason is `v2_restriction_held_pending_identity_review`. We cannot tell whose signal it is, and holding a call can be undone, while calling a deceased member's family cannot. This affects 316610 and 530524.
- The two v2-only members (900417, 900418) become new golden records.

Net effect on Monday's lists:

- Jackson D. loses the 2 held members.
- Dube N. and Farouk S. each gain 1 new member.
- Every other entry, score and order is unchanged. This is asserted in `V2MigrationIntegrationTest`.

### Runbook: v1 shut-off and rollback

1. **Overlap (now).** Both versions are accepted, with `V2_READER_ENABLED=true`. Each day, check `/admin/status` → `data_quality_flags.v2_row_identity_mismatch_quarantined` and send any IDs flagged there to Northstar.
2. **v1 endpoint retired.** No code change is needed. v1 uploads simply stop. Existing v1 rows stay stored and stay the identity anchor. `source_member_rows_by_schema` should show only `v2` growing.
3. **Before trusting v2 alone,** resolve every quarantined ID with Northstar (reissued or re-keyed IDs?). Until that is done, those IDs keep their v1 data and do not pick up v2 updates.
4. **Rollback.**
   1. Set `fly secrets set V2_READER_ENABLED=false`; the app restarts.
   2. Run `POST /admin/recompute` for each tenant. Golden records return to exactly the v1-only state, with v2 rows kept but ignored. This was verified: 112 goldens and 13 do-not-contact, back from 114 and 15.
   3. To re-enable, set the flag back to `true` and recompute. Nothing is deleted, so it is reversible both ways.

## Data issues found

1. **3 people under 6 IDs:**
   - Kate/Katherine Ibarra (`070894`/`206419`)
   - Stan/Stanley Juarez (`371404`/`064905`)
   - Cliff/Clifford Zamora (`822642`/`720469`)

   Two of the pairs disagree on care manager, so they would land on two worklists or be double-called. Kate/Katherine also disagree on open gaps (GSD).
2. **A false-merge trap:** Rosa and Imani Escobedo share a last name, phone and birth year but are different people. First-name compatibility keeps them apart.
3. **`outreach_opt_out` has 8 encodings:** `1/Y/yes/TRUE` (13 rows), `0/N/no` (84), blank (18).
4. **Mixed timezone offsets:** 25 of 115 timestamps use `-05:00`/`-06:00`. Stan/Stanley's contacts are the *same instant* written differently, so string comparison would order them wrongly.
5. **2 contacts dated after the snapshot:** `035597` and `830645`. Both are `06:00:00Z`, which looks like date-only defaulting. They are ignored and flagged.
6. **5 unusable phones:** blank, `N/A`, `5550100` (no area code), `000-000-0000`, and the truncated `(404) 555-01`.
7. **Phones shared by unrelated members:** for example, `(404) 555-0155` is on 6 members, 2 of them opted out. Phone alone is not an identity key.
8. **`sex` often contradicts the first name.** It is treated as unreliable and not used for matching.
9. **Claims are marked `informational`** and carry no result values. An A1C lab cannot close GSD without the result, so claims are attached to the record and never close gaps.
10. **No `deceased_date` values in this export.** The exclusion logic is still covered by tests.

## Assumptions

- **Blank opt-out:** no preference recorded, so the member is contactable and flagged `opt_out_unrecorded`.
- **Unrecognised non-blank opt-out value:** treated as opted out (fail-safe).
- **An `opted_out` outcome is permanent** here. Opting back in needs an explicit process (cut).
- **Higher `risk_score` means riskier**, per the metadata.
- **Phones are US-only.** A missing area code is never guessed.
- **Conflicting care managers:** the member is assigned to the top-ranked source's manager, and the conflict is flagged for review.

## What is not tested

- Restart persistence of the H2 file, and running the migrations on real Postgres.
- Readiness returning 503 while the database is down.
- Prometheus metric values (the endpoint is exposed, the numbers are not asserted).
- An automated check that logs never contain member data (verified by grepping test and runtime logs, not enforced by a test).
- Concurrency across multiple instances: the per-tenant lock is in-process, so this relies on the unique constraints.

## What I cut

- A pull client for `GET /v1/members?page=N` that follows `next_page` and honours `429 Retry-After`. Files are pushed to the ingest endpoints instead.
- A k8s manifest.
- Incremental merge (full recompute per tenant is fine at this size).
- Hashed and rotatable API keys, and roles (any valid key can currently call admin endpoints).
- Workflows for reassigning care managers and for opting back in.
- Managed Postgres in the deployed demo.

## Architecture note (scaling to 5M records per tenant)

At 5M rows the full recompute becomes the bottleneck, so merging becomes incremental and queue-driven. The ingest API only validates, hashes and stages rows (Postgres `COPY` into staging, with an `ON CONFLICT DO NOTHING` upsert). It then publishes row IDs to a partitioned queue (Kafka or Pub/Sub) keyed by `tenant + blocking key` (last name | birth year | phone). Every candidate duplicate lands in the same partition, so a single consumer owns each cluster. That consumer recomputes only the affected golden record without distributed locks, and commits its offset after the DB transaction. At-least-once delivery plus idempotent writes gives effectively-once results.

Backpressure:
- Consumer concurrency is bounded per tenant.
- When queue lag or DB latency crosses a threshold, the ingest API returns `429` with `Retry-After`, the same contract the upstream API uses. The pull client slows its page rate to match.
- Per-tenant quotas stop one tenant's bulk load from starving another tenant's worklist reads.

Reads stay on the indexed golden table `(tenant, care_manager, do_not_contact, priority)`, partitioned by tenant (or one schema per tenant for hard isolation), with hot worklists cached.

**What the chosen store gives up.** I chose embedded H2 (file mode) for zero-ops delivery in 140 minutes. It gives up:
- Horizontal scaling: it is a single writer, and the per-tenant lock is in-process, so multiple instances would need Postgres advisory locks.
- Durability on ephemeral hosts: a redeploy loses data, and that is only tolerable here because the seed replays idempotently.
- JSON indexing (payloads are stored as text), row-level security, and point-in-time recovery.

The SQL is portable: pointing `DATABASE_URL` at Postgres runs the same Flyway migrations, and that is the production path.
