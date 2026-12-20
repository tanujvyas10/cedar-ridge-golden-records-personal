package com.cedarridge.golden.ingest;

import com.cedarridge.golden.merge.MemberRow;
import com.cedarridge.golden.merge.MemberRow.OptOut;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Turns one raw export row into a {@link MemberRow}, or a rejection reason for the dead-letter table.
 * Only structural problems reject a row; fixable field problems become data-quality flags so the
 * member still reaches a care manager.
 */
public final class MemberNormalizer {

    private static final Set<String> OPT_OUT_TRUE = Set.of("1", "y", "yes", "true");
    private static final Set<String> OPT_OUT_FALSE = Set.of("0", "n", "no", "false");

    private MemberNormalizer() {
    }

    public sealed interface Result permits Accepted, Rejected {
    }

    public record Accepted(MemberRow row) implements Result {
    }

    public record Rejected(String reason) implements Result {
    }

    /** Normalizes a stored row of the given schema version; v2 rows are mapped to the v1 shape first. */
    public static Result normalize(JsonNode raw, LocalDate snapshotDate, String rowHash, String schemaVersion) {
        if (MemberRow.V2.equals(schemaVersion)) {
            Result r = normalize(V2MemberAdapter.toV1Shape(raw), snapshotDate, rowHash);
            return r instanceof Accepted a ? new Accepted(a.row().withSchemaVersion(MemberRow.V2)) : r;
        }
        return normalize(raw, snapshotDate, rowHash);
    }

    public static Result normalize(JsonNode raw, LocalDate snapshotDate, String rowHash) {
        String memberId = text(raw, "mbr_id");
        if (memberId == null) {
            return new Rejected("missing mbr_id");
        }
        JsonNode risk = raw.get("risk_score");
        if (risk == null || !risk.isNumber() || risk.asDouble() < 0) {
            return new Rejected("risk_score missing, non-numeric or negative");
        }
        JsonNode gapsNode = raw.get("open_gaps");
        if (gapsNode != null && !gapsNode.isNull() && !gapsNode.isArray()) {
            return new Rejected("open_gaps is not an array");
        }

        Set<String> flags = new TreeSet<>();

        List<String> gaps = new ArrayList<>();
        if (gapsNode != null && gapsNode.isArray()) {
            gapsNode.forEach(g -> {
                if (g.isTextual() && !g.asText().isBlank()) {
                    gaps.add(g.asText().trim().toUpperCase(Locale.ROOT));
                }
            });
        }

        String phone = normalizePhone(text(raw, "phone"));
        if (phone == null) {
            flags.add("phone_missing_or_invalid");
        }

        Instant lastContactAt = null;
        String lastContactRaw = text(raw, "last_contact_at");
        if (lastContactRaw != null) {
            try {
                OffsetDateTime parsed = OffsetDateTime.parse(lastContactRaw);
                // Compare in the timestamp's own offset so a late-evening local contact on the
                // snapshot day is not misread as "after the snapshot" once converted to UTC.
                if (parsed.toLocalDate().isAfter(snapshotDate)) {
                    flags.add("last_contact_after_snapshot_ignored");
                } else {
                    lastContactAt = parsed.toInstant();
                }
            } catch (DateTimeParseException e) {
                flags.add("last_contact_unparseable_ignored");
            }
        }
        String outcome = lastContactAt == null ? null : text(raw, "last_contact_outcome");

        OptOut optOut = parseOptOut(text(raw, "outreach_opt_out"), flags);

        LocalDate deceased = null;
        String deceasedRaw = text(raw, "deceased_date");
        if (deceasedRaw != null) {
            try {
                deceased = LocalDate.parse(deceasedRaw.substring(0, Math.min(10, deceasedRaw.length())));
            } catch (DateTimeParseException e) {
                // A malformed value still says "reported deceased"; never let a parse error make someone contactable.
                deceased = snapshotDate;
                flags.add("deceased_date_unparseable_treated_as_deceased");
            }
        }

        JsonNode birthYear = raw.get("birth_year");
        return new Accepted(new MemberRow(
                memberId,
                snapshotDate,
                text(raw, "first_name"),
                text(raw, "last_name"),
                text(raw, "sex"),
                birthYear != null && birthYear.canConvertToInt() ? birthYear.asInt() : null,
                lower(text(raw, "preferred_language")),
                phone,
                text(raw, "care_manager"),
                risk.asDouble(),
                gaps,
                lastContactAt,
                outcome,
                optOut,
                deceased,
                flags,
                rowHash));
    }

    /**
     * Blank means no preference was recorded, which is not an opt-out. Any non-blank value we
     * cannot interpret is treated as an opt-out: wrongly suppressing a call is recoverable,
     * wrongly calling someone who opted out is not.
     */
    static OptOut parseOptOut(String raw, Set<String> flags) {
        if (raw == null) {
            flags.add("opt_out_unrecorded");
            return OptOut.UNRECORDED;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if (OPT_OUT_TRUE.contains(v)) {
            return OptOut.OPTED_OUT;
        }
        if (OPT_OUT_FALSE.contains(v)) {
            return OptOut.NOT_OPTED_OUT;
        }
        flags.add("opt_out_unrecognized_treated_as_opted_out");
        return OptOut.OPTED_OUT;
    }

    /** US numbers only; returns E.164 or null. Does not guess a missing area code. */
    static String normalizePhone(String raw) {
        if (raw == null) {
            return null;
        }
        String digits = raw.replaceAll("\\D", "");
        if (digits.length() == 11 && digits.startsWith("1")) {
            digits = digits.substring(1);
        }
        if (digits.length() != 10 || digits.charAt(0) == '0' || digits.charAt(0) == '1' || digits.chars().allMatch(c -> c == '0')) {
            return null;
        }
        return "+1" + digits;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        String s = v.asText().trim();
        return s.isEmpty() ? null : s;
    }

    private static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }
}
