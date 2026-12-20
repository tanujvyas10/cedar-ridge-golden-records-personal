#!/usr/bin/env bash
# End-to-end check of the running service against the stage brief.
# Usage: e2e.sh <base_url> <seed_dir>
B="$1"; SEED="$2"
K='X-API-Key: demo-cedar-ridge-key'; O='X-API-Key: demo-other-tenant-key'
pass=0; fail=0
ok()  { if [ "$2" = "$3" ]; then echo "PASS  $1"; pass=$((pass+1)); else echo "FAIL  $1  (expected '$3', got '$2')"; fail=$((fail+1)); fi; }
code() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
j()   { curl -s "$@"; }

echo "== Health, readiness, admin/status (public)"
ok "GET /healthz 200 without key" "$(code $B/healthz)" 200
ok "GET /readyz 200 without key" "$(code $B/readyz)" 200
ok "GET / 200 without key" "$(code $B/)" 200
ok "GET /admin/status 200 without key" "$(code $B/admin/status)" 200
S=$(j $B/admin/status)
ok "status: 121 source rows (115 v1 + 6 v2)" "$(echo "$S" | jq .counts.source_member_rows)" 121
ok "status: 114 golden records (112 + 2 new in v2)" "$(echo "$S" | jq .counts.golden_records)" 114
ok "status: 15 do-not-contact (13 + 2 held)" "$(echo "$S" | jq .counts.do_not_contact)" 15
ok "status: 4 claims" "$(echo "$S" | jq .counts.claims)" 4
ok "status: last run present" "$(echo "$S" | jq '.last_merge != null and (.recent_ingest_runs|length) > 0')" true
ok "status: no member ids exposed" "$(echo "$S" | grep -c 'SYN-M-')" 0

echo "== Auth"
ok "member lookup without key -> 401" "$(code $B/v1/members/SYN-M-070894)" 401
ok "member lookup with wrong key -> 401" "$(code -H 'X-API-Key: nope' $B/v1/members/SYN-M-070894)" 401
ok "replay-seed without key -> 401" "$(code -X POST $B/admin/replay-seed)" 401

echo "== Idempotent ingest (replay must not double count)"
R=$(j -H "$K" -X POST $B/admin/replay-seed)
ok "replay: every file DUPLICATE_FILE" "$(echo "$R" | jq '[.[].status]|unique|join(",")' -r)" DUPLICATE_FILE
ok "replay: 0 new rows" "$(echo "$R" | jq '[.[].rows_new]|add')" 0
SHUF=$(jq -c '.data |= reverse' "$SEED/members_page_1.json")
R=$(j -H "$K" -H 'Content-Type: application/json' -d "$SHUF" "$B/v1/ingest/members?source=e2e-reordered")
ok "reordered page via API: 0 new, 100 duplicate" "$(echo "$R" | jq -r '"\(.rows_new)/\(.rows_duplicate)"')" "0/100"
ok "counts unchanged after replays" "$(j $B/admin/status | jq -r '"\(.counts.source_member_rows)/\(.counts.golden_records)"')" "121/114"

echo "== Golden-record merge"
A=$(j -H "$K" $B/v1/members/SYN-M-070894); Bm=$(j -H "$K" $B/v1/members/SYN-M-206419)
ok "Kate/Katherine: both ids -> same record" "$([ "$A" = "$Bm" ] && echo same)" same
ok "Kate/Katherine: gaps unioned" "$(echo "$A" | jq -c .open_gaps)" '["COL-E","EED","GSD"]'
ST=$(j -H "$K" $B/v1/members/SYN-M-371404)
ok "Stan/Stanley: golden id" "$(echo "$ST" | jq -r .golden_id)" SYN-M-064905
ok "Stan/Stanley: offsets compared as instants" "$(echo "$ST" | jq -r .last_contact_at)" 2026-09-27T22:34:00Z
ok "Stan/Stanley: care_manager conflict flagged" "$(echo "$ST" | jq '[.conflicts[].field]|index("care_manager") != null')" true
ok "Cliff/Clifford merged" "$(j -H "$K" $B/v1/members/SYN-M-822642 | jq -r .golden_id)" SYN-M-720469
ok "Escobedo siblings NOT merged" "$(j -H "$K" $B/v1/members/SYN-M-530524 | jq '.source_member_ids|length')" 1
ok "audit trail: provenance + row hashes" "$(echo "$A" | jq '(.provenance|length) > 0 and (.source_row_hashes|length) == 2')" true
ok "future-dated contact ignored" "$(j -H "$K" $B/v1/members/SYN-M-035597 | jq -r '.last_contact_at')" null
ok "unknown member -> 404" "$(code -H "$K" $B/v1/members/SYN-M-000000)" 404

echo "== Event time, not arrival order (outcomes)"
post() { curl -s -o /dev/null -w '%{http_code}' -H "$K" -H 'Content-Type: application/json' "$@" $B/v1/outcomes; }
ok "newer outcome recorded" "$(post -H 'Idempotency-Key: e2e-1' -d '{"member_id":"SYN-M-086789","contacted_at":"2026-12-09T10:00:00-05:00","outcome":"no_answer"}')" 201
ok "same Idempotency-Key replay -> 200 duplicate" "$(post -H 'Idempotency-Key: e2e-1' -d '{"member_id":"SYN-M-086789","contacted_at":"2026-12-09T10:00:00-05:00","outcome":"no_answer"}')" 200
ok "older outcome arriving later recorded" "$(post -d '{"member_id":"SYN-M-086789","contacted_at":"2026-11-01T10:00:00Z","outcome":"wrong_number"}')" 201
M=$(j -H "$K" $B/v1/members/SYN-M-086789)
ok "last contact = newest event, not latest arrival" "$(echo "$M" | jq -r '"\(.last_contact_at) \(.last_contact_outcome)"')" "2026-12-09T15:00:00Z no_answer"

echo "== Prioritised worklist + do-not-contact"
CMS=$(j $B/admin/status | jq -r '.worklist_sizes|keys[]')
ALL_IDS=""; TOTAL=0; SORTED=true; ONE_CM=true
while IFS= read -r cm; do
  W=$(curl -s -G -H "$K" --data-urlencode "care_manager=$cm" --data-urlencode limit=200 $B/v1/worklist)
  TOTAL=$((TOTAL + $(echo "$W" | jq .total)))
  ALL_IDS="$ALL_IDS $(echo "$W" | jq -r '.items[].golden_id')"
  [ "$(echo "$W" | jq '[.items[].priority.score] as $s | $s == ($s|sort|reverse)')" = true ] || SORTED=false
  [ "$(echo "$W" | jq --arg cm "$cm" '[.items[].care_manager]|all(. == $cm)')" = true ] || ONE_CM=false
done <<< "$CMS"
ok "worklists sorted by priority desc" "$SORTED" true
ok "worklists filtered by care manager" "$ONE_CM" true
ok "worklist totals + DNC = all golden records" "$((TOTAL + 15))" 114
DNC_IDS=$(jq -r -s '[.[].data[] | select(.outreach_opt_out|ascii_downcase|IN("1","y","yes","true")) | .mbr_id] | .[]' "$SEED/members_page_1.json" "$SEED/members_page_2.json")
LEAK=0; FLAGGED=0
for id in $DNC_IDS; do
  echo "$ALL_IDS" | grep -qw "$id" && LEAK=$((LEAK+1))
  [ "$(j -H "$K" $B/v1/members/$id | jq .contactability.do_not_contact)" = true ] && FLAGGED=$((FLAGGED+1))
done
ok "13 opted-out members flagged do_not_contact" "$FLAGGED" 13
ok "0 opted-out members on any worklist" "$LEAK" 0
ok "worklist items explain priority" "$(curl -s -G -H "$K" --data-urlencode 'care_manager=Dube N.' $B/v1/worklist | jq '.items[0].priority.reasons|length')" 3

echo "== Tenant isolation"
ok "other tenant: member -> 404" "$(code -H "$O" $B/v1/members/SYN-M-070894)" 404
ok "other tenant: worklist empty" "$(curl -s -G -H "$O" --data-urlencode 'care_manager=Dube N.' $B/v1/worklist | jq .total)" 0
ok "other tenant: status shows 0 records" "$(j -H "$O" $B/admin/status | jq .counts.golden_records)" 0
ok "other tenant cannot write outcomes" "$(curl -s -o /dev/null -w '%{http_code}' -H "$O" -H 'Content-Type: application/json' -d '{"member_id":"SYN-M-086789","contacted_at":"2026-12-09T10:00:00Z","outcome":"opted_out"}' $B/v1/outcomes)" 404

echo "== Northstar v2 overlap (Stage 3)"
ok "rows by schema: v1 115, v2 6" "$(echo "$S" | jq -c .source_member_rows_by_schema)" '{"v1":115,"v2":6}'
ok "4 IDs flagged v2 identity mismatch" "$(echo "$S" | jq '.data_quality_flags.v2_row_identity_mismatch_quarantined')" 4
m() { j -H "$K" $B/v1/members/$1; }
ok "720246 still v1 person (Thanh Mayfield 1964)" "$(m SYN-M-720246 | jq -r '"\(.first_name) \(.last_name) \(.birth_year)"')" "Thanh Mayfield 1964"
ok "316610 still v1 person (Rosa Kimura 1968)" "$(m SYN-M-316610 | jq -r '"\(.first_name) \(.last_name) \(.birth_year)"')" "Rosa Kimura 1968"
ok "431684 stays with Jackson D. (v2 said Brooks T.)" "$(m SYN-M-431684 | jq -r .care_manager)" "Jackson D."
ok "316610 held: v2 conflicting row has consent revoked" "$(m SYN-M-316610 | jq -r '.contactability.reasons|join(",")')" "v2_restriction_held_pending_identity_review"
ok "530524 held: v2 conflicting row has death notice" "$(m SYN-M-530524 | jq -r '.contactability.reasons|join(",")')" "v2_restriction_held_pending_identity_review"
JW=$(curl -s -G -H "$K" --data-urlencode 'care_manager=Jackson D.' --data-urlencode limit=200 $B/v1/worklist | jq -r '.items[].golden_id')
ok "held IDs not on Jackson D. worklist" "$(echo "$JW" | grep -cE 'SYN-M-(316610|530524)')" 0
ok "720246 and 431684 still on Jackson D. worklist" "$(echo "$JW" | grep -cE 'SYN-M-(720246|431684)')" 2
ok "v2-only 900417 is a golden on Dube N." "$(m SYN-M-900417 | jq -r '"\(.golden_id) \(.care_manager)"')" "SYN-M-900417 Dube N."
ok "v2-only 900418 mapped (lang so, riskScore string -> number)" "$(m SYN-M-900418 | jq -r '"\(.preferred_language) \(.risk_score|type)"')" "so number"
ok "v2 file replay is DUPLICATE_FILE" "$(j -H "$K" -H 'Content-Type: application/json' --data-binary @"$SEED/members_v2_overlap.json" $B/v1/ingest/members | jq -r .status)" DUPLICATE_FILE
ok "unsupported schemaVersion -> 400" "$(code -H "$K" -H 'Content-Type: application/json' -d '{"schemaVersion":"3.0","extractedAt":"2026-12-15T23:00:00Z","members":[]}' $B/v1/ingest/members)" 400
ok "v2 upload without key -> 401" "$(code -H 'Content-Type: application/json' --data-binary @"$SEED/members_v2_overlap.json" $B/v1/ingest/members)" 401
ok "recompute is idempotent" "$(j -X POST -H "$K" $B/admin/recompute >/dev/null; j $B/admin/status | jq -r '"\(.counts.golden_records)/\(.counts.do_not_contact)"')" "114/15"

echo "== Dead letters"
BAD='{"snapshot_date":"2026-12-11","data":[{"first_name":"NoId","risk_score":1}]}'
ok "invalid row dead-lettered, batch still 200" "$(j -H "$K" -H 'Content-Type: application/json' -d "$BAD" $B/v1/ingest/members | jq -r '"\(.status) \(.rows_rejected)"')" "COMPLETED 1"
ok "same bad row again not duplicated" "$(j -H "$K" -H 'Content-Type: application/json' -d "$BAD" $B/v1/ingest/members >/dev/null; j $B/admin/status | jq .counts.dead_letters)" 1

echo "== Metrics"
ok "prometheus exposes ingest counters" "$(curl -s $B/actuator/prometheus | grep -c '^golden_ingest_rows_total' | awk '{print ($1>0)}')" 1

echo
echo "RESULT: $pass passed, $fail failed"
