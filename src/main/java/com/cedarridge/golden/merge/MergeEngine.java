package com.cedarridge.golden.merge;

import com.cedarridge.golden.merge.GoldenMember.Conflict;
import com.cedarridge.golden.merge.GoldenMember.Contactability;
import com.cedarridge.golden.merge.MemberRow.OptOut;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

import static java.util.Map.entry;

/**
 * Pure function: (source rows, outcomes, claims) -> golden records.
 * Output depends only on the set of inputs, never on their order, which is what makes
 * replays and out-of-order arrival safe.
 */
public final class MergeEngine {

    private static final Map<String, String> NICKNAMES = Map.ofEntries(
            entry("kate", "katherine"), entry("katie", "katherine"), entry("kathy", "katherine"),
            entry("cliff", "clifford"), entry("stan", "stanley"), entry("bill", "william"),
            entry("will", "william"), entry("mike", "michael"), entry("pat", "patricia"),
            entry("peggy", "margaret"), entry("maggie", "margaret"), entry("ray", "raymond"),
            entry("hal", "harold"), entry("walt", "walter"), entry("jon", "jonathan"),
            entry("liz", "elizabeth"), entry("beth", "elizabeth"), entry("lupe", "guadalupe"));

    /** Highest rank first: newest snapshot, then newest contact event, then lowest member id. */
    private static final Comparator<MemberRow> RANK = Comparator
            .comparing(MemberRow::snapshotDate, Comparator.reverseOrder())
            .thenComparing(MemberRow::lastContactAt, Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(MemberRow::memberId)
            .thenComparing(MemberRow::rowHash);

    /** Data-quality flag on a golden record whose ID arrived in v2 describing a different person. */
    public static final String V2_IDENTITY_MISMATCH = "v2_row_identity_mismatch_quarantined";
    /** Do-not-contact reason: a quarantined v2 row for this ID says consent revoked or deceased. */
    public static final String V2_RESTRICTION_HELD = "v2_restriction_held_pending_identity_review";

    public List<GoldenMember> merge(Collection<MemberRow> rows, Collection<OutcomeEvent> outcomes,
                                    Collection<ClaimRow> claims) {
        Map<String, List<MemberRow>> rowsById = rows.stream()
                .collect(Collectors.groupingBy(MemberRow::memberId, TreeMap::new, Collectors.toList()));
        Map<String, List<MemberRow>> quarantinedIds = quarantineV2IdentityMismatches(rowsById);
        Map<String, MemberRow> representative = new TreeMap<>();
        rowsById.forEach((id, idRows) -> representative.put(id, idRows.stream().sorted(RANK).findFirst().orElseThrow()));

        Map<String, List<OutcomeEvent>> outcomesById = outcomes.stream()
                .collect(Collectors.groupingBy(OutcomeEvent::memberId));
        Map<String, List<ClaimRow>> claimsById = claims.stream()
                .collect(Collectors.groupingBy(ClaimRow::memberId));

        List<GoldenMember> result = new ArrayList<>();
        for (List<String> cluster : cluster(representative)) {
            result.add(buildGolden(cluster, rowsById, representative, outcomesById, claimsById, quarantinedIds));
        }
        result.sort(Comparator.comparing(GoldenMember::goldenId));
        return result;
    }

    // ---- v1 -> v2 overlap guard ------------------------------------------------------------

    /**
     * During the v1 -> v2 overlap the v1 rows are the identity anchor for a member ID. A v2 row for
     * the same ID that names a different person (last name, birth year or first name disagree) is
     * not merged and does not override anything: it is dropped from the merge input and the golden
     * record is flagged for review. Depends only on the row set, so arrival order is irrelevant.
     * Mutates {@code rowsById}; returns the quarantined rows by ID.
     */
    private static Map<String, List<MemberRow>> quarantineV2IdentityMismatches(Map<String, List<MemberRow>> rowsById) {
        Map<String, List<MemberRow>> quarantined = new TreeMap<>();
        rowsById.replaceAll((id, idRows) -> {
            List<MemberRow> anchors = idRows.stream().filter(r -> !MemberRow.V2.equals(r.schemaVersion())).toList();
            if (anchors.isEmpty() || anchors.size() == idRows.size()) {
                return idRows;
            }
            List<MemberRow> kept = idRows.stream()
                    .filter(r -> !MemberRow.V2.equals(r.schemaVersion())
                            || anchors.stream().anyMatch(a -> samePerson(a, r)))
                    .toList();
            if (kept.size() != idRows.size()) {
                quarantined.put(id, idRows.stream().filter(r -> !kept.contains(r)).toList());
            }
            return kept;
        });
        return quarantined;
    }

    static boolean samePerson(MemberRow a, MemberRow b) {
        return a.lastName() != null && b.lastName() != null
                && a.lastName().trim().equalsIgnoreCase(b.lastName().trim())
                && Objects.equals(a.birthYear(), b.birthYear())
                && firstNamesCompatible(a.firstName(), b.firstName());
    }

    // ---- matching -------------------------------------------------------------------------

    /**
     * Two IDs are the same person when last name, birth year and a valid phone match exactly
     * AND the first names are compatible. The first-name check matters: siblings share a
     * household phone and sometimes a birth year (e.g. twins).
     */
    List<List<String>> cluster(Map<String, MemberRow> representative) {
        UnionFind uf = new UnionFind(representative.keySet());
        Map<String, List<MemberRow>> blocks = representative.values().stream()
                .filter(r -> r.phoneE164() != null && r.lastName() != null && r.birthYear() != null)
                .collect(Collectors.groupingBy(r -> r.lastName().trim().toLowerCase() + "|" + r.birthYear() + "|" + r.phoneE164()));
        for (List<MemberRow> block : blocks.values()) {
            for (int i = 0; i < block.size(); i++) {
                for (int j = i + 1; j < block.size(); j++) {
                    if (firstNamesCompatible(block.get(i).firstName(), block.get(j).firstName())) {
                        uf.union(block.get(i).memberId(), block.get(j).memberId());
                    }
                }
            }
        }
        return uf.groups();
    }

    static boolean firstNamesCompatible(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        String x = a.toLowerCase().replaceAll("[^a-z]", "");
        String y = b.toLowerCase().replaceAll("[^a-z]", "");
        if (x.isEmpty() || y.isEmpty()) {
            return false;
        }
        if (NICKNAMES.getOrDefault(x, x).equals(NICKNAMES.getOrDefault(y, y))) {
            return true;
        }
        String shorter = x.length() <= y.length() ? x : y;
        String longer = shorter == x ? y : x;
        return shorter.length() >= 3 && longer.startsWith(shorter);
    }

    // ---- survivorship ---------------------------------------------------------------------

    private GoldenMember buildGolden(List<String> clusterIds, Map<String, List<MemberRow>> rowsById,
                                     Map<String, MemberRow> representative,
                                     Map<String, List<OutcomeEvent>> outcomesById,
                                     Map<String, List<ClaimRow>> claimsById,
                                     Map<String, List<MemberRow>> quarantinedIds) {
        List<MemberRow> ranked = clusterIds.stream().map(representative::get).sorted(RANK).toList();
        LocalDate asOf = ranked.getFirst().snapshotDate();
        List<MemberRow> current = ranked.stream().filter(r -> r.snapshotDate().equals(asOf)).toList();
        List<MemberRow> allRows = clusterIds.stream().flatMap(id -> rowsById.get(id).stream()).toList();
        List<OutcomeEvent> outcomes = clusterIds.stream()
                .flatMap(id -> outcomesById.getOrDefault(id, List.of()).stream()).toList();

        Map<String, String> provenance = new TreeMap<>();
        String firstName = current.stream().map(MemberRow::firstName).filter(Objects::nonNull)
                .max(Comparator.comparingInt(String::length)).orElse(null);
        provenance.put("first_name", sourceOf(current, r -> r.firstName(), firstName));
        String lastName = pick(ranked, MemberRow::lastName, "last_name", provenance);
        String sex = pick(ranked, MemberRow::sex, "sex", provenance);
        Integer birthYear = pick(ranked, MemberRow::birthYear, "birth_year", provenance);
        String language = pick(ranked, MemberRow::preferredLanguage, "preferred_language", provenance);
        String phone = pick(ranked, MemberRow::phoneE164, "phone", provenance);
        String careManager = pick(ranked, MemberRow::careManager, "care_manager", provenance);

        double riskScore = current.stream().mapToDouble(MemberRow::riskScore).max().orElse(0);
        provenance.put("risk_score", sourceOf(current, MemberRow::riskScore, riskScore));
        List<String> openGaps = List.copyOf(current.stream().flatMap(r -> r.openGaps().stream())
                .collect(Collectors.toCollection(TreeSet::new)));
        provenance.put("open_gaps", "union of " + current.stream().map(MemberRow::memberId).toList());

        ContactEvent lastContact = latestContact(allRows, outcomes);
        provenance.put("last_contact", lastContact == null ? null : lastContact.source());

        List<String> dncReasons = new ArrayList<>();
        boolean optedOut = current.stream().anyMatch(r -> r.optOut() == OptOut.OPTED_OUT)
                || outcomes.stream().anyMatch(o -> OutcomeEvent.OPTED_OUT.equals(o.outcome()));
        if (optedOut) {
            dncReasons.add("outreach_opt_out");
        }
        if (allRows.stream().anyMatch(r -> r.deceasedDate() != null)) {
            dncReasons.add("deceased");
        }
        // We cannot tell which person a conflicting v2 row is about; a revoked consent or death
        // notice is never silently dropped. Wrongly holding a call is recoverable, the reverse is not.
        if (clusterIds.stream().flatMap(id -> quarantinedIds.getOrDefault(id, List.of()).stream())
                .anyMatch(r -> r.optOut() == OptOut.OPTED_OUT || r.deceasedDate() != null)) {
            dncReasons.add(V2_RESTRICTION_HELD);
        }
        boolean doNotContact = !dncReasons.isEmpty();
        boolean phoneDialable = phone != null;
        Instant lastContactAt = lastContact == null ? null : lastContact.at();
        String lastOutcome = lastContact == null ? null : lastContact.outcome();

        Set<String> flags = new TreeSet<>();
        allRows.forEach(r -> flags.addAll(r.dataQualityFlags()));
        if (clusterIds.size() > 1) {
            flags.add("merged_duplicate_member_ids");
        }
        if (clusterIds.stream().anyMatch(quarantinedIds::containsKey)) {
            flags.add(V2_IDENTITY_MISMATCH);
        }

        List<Conflict> conflicts = conflicts(current);
        List<ClaimRow> claims = clusterIds.stream().flatMap(id -> claimsById.getOrDefault(id, List.of()).stream())
                .sorted(Comparator.comparing(ClaimRow::serviceDate, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(ClaimRow::code))
                .toList();

        return new GoldenMember(
                clusterIds.getFirst(),
                clusterIds,
                asOf,
                firstName, lastName, sex, birthYear, language,
                phone,
                careManager,
                riskScore,
                openGaps,
                lastContactAt,
                lastOutcome,
                new Contactability(doNotContact, dncReasons, phoneDialable),
                PriorityScorer.score(doNotContact, dncReasons, riskScore, openGaps.size(), lastContactAt,
                        lastOutcome, phoneDialable, asOf),
                claims,
                conflicts,
                flags,
                provenance,
                allRows.stream().map(MemberRow::rowHash).sorted().toList());
    }

    private static <T> T pick(List<MemberRow> ranked, Function<MemberRow, T> field, String name,
                              Map<String, String> provenance) {
        for (MemberRow r : ranked) {
            T value = field.apply(r);
            if (value != null) {
                provenance.put(name, r.memberId());
                return value;
            }
        }
        provenance.put(name, null);
        return null;
    }

    private static String sourceOf(List<MemberRow> rows, Function<MemberRow, Object> field, Object value) {
        return rows.stream().filter(r -> Objects.equals(field.apply(r), value))
                .map(MemberRow::memberId).findFirst().orElse(null);
    }

    private record ContactEvent(Instant at, String outcome, String source) {
    }

    /** Latest by event time across export rows and recorded outcomes; arrival order is irrelevant. */
    private static ContactEvent latestContact(List<MemberRow> rows, List<OutcomeEvent> outcomes) {
        List<ContactEvent> events = new ArrayList<>();
        rows.stream().filter(r -> r.lastContactAt() != null)
                .forEach(r -> events.add(new ContactEvent(r.lastContactAt(), r.lastContactOutcome(), "export:" + r.memberId())));
        outcomes.forEach(o -> events.add(new ContactEvent(o.contactedAt(), o.outcome(), "outcome:" + o.memberId())));
        return events.stream()
                .max(Comparator.comparing(ContactEvent::at)
                        .thenComparing(ContactEvent::source, Comparator.reverseOrder())
                        .thenComparing(e -> Objects.toString(e.outcome(), "")))
                .orElse(null);
    }

    private static List<Conflict> conflicts(List<MemberRow> current) {
        if (current.size() < 2) {
            return List.of();
        }
        Map<String, Function<MemberRow, Object>> fields = new LinkedHashMap<>();
        fields.put("first_name", MemberRow::firstName);
        fields.put("sex", MemberRow::sex);
        fields.put("preferred_language", MemberRow::preferredLanguage);
        fields.put("phone", MemberRow::phoneE164);
        fields.put("care_manager", MemberRow::careManager);
        fields.put("risk_score", MemberRow::riskScore);
        fields.put("open_gaps", r -> new TreeSet<>(r.openGaps()));
        fields.put("outreach_opt_out", MemberRow::optOut);

        Map<String, String> resolutions = Map.of(
                "first_name", "longest name kept (nickname vs full name)",
                "care_manager", "kept highest-ranked source (latest snapshot, then latest contact, then lowest member id); review assignment",
                "risk_score", "max kept (conservative for prioritisation)",
                "open_gaps", "union kept (a gap open in any source stays open)",
                "outreach_opt_out", "most restrictive wins");

        List<Conflict> out = new ArrayList<>();
        fields.forEach((name, fn) -> {
            Map<String, Object> values = new TreeMap<>();
            current.forEach(r -> values.put(r.memberId(), fn.apply(r)));
            if (values.values().stream().distinct().count() > 1) {
                out.add(new Conflict(name, values, resolutions.getOrDefault(name, "kept highest-ranked source")));
            }
        });
        return out;
    }

    private static final class UnionFind {
        private final Map<String, String> parent = new TreeMap<>();

        UnionFind(Collection<String> ids) {
            ids.forEach(id -> parent.put(id, id));
        }

        String find(String x) {
            String p = parent.get(x);
            if (!p.equals(x)) {
                p = find(p);
                parent.put(x, p);
            }
            return p;
        }

        void union(String a, String b) {
            String ra = find(a);
            String rb = find(b);
            if (!ra.equals(rb)) {
                // lowest id is always the root, so the golden id is stable
                if (ra.compareTo(rb) < 0) {
                    parent.put(rb, ra);
                } else {
                    parent.put(ra, rb);
                }
            }
        }

        List<List<String>> groups() {
            Map<String, List<String>> groups = new TreeMap<>();
            for (String id : parent.keySet()) {
                groups.computeIfAbsent(find(id), k -> new ArrayList<>()).add(id);
            }
            groups.values().forEach(g -> g.sort(Comparator.naturalOrder()));
            return List.copyOf(groups.values());
        }
    }
}
