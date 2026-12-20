package com.cedarridge.golden.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * Northstar CareOS member export v2 -> the v1 field shape, so both versions go through one
 * normalizer and one merge. Pure and stateless; the stored row keeps the original v2 JSON and is
 * mapped again on every recompute, so a mapping fix applies retroactively.
 */
public final class V2MemberAdapter {

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private V2MemberAdapter() {
    }

    /** A row is v2 when it carries the v2 key and not the v1 one (drops may mix both). */
    public static boolean isV2Row(JsonNode row) {
        return row != null && row.has("memberId") && !row.has("mbr_id");
    }

    /** v2 files carry extractedAt instead of snapshot_date; the UTC calendar date is the snapshot. */
    public static LocalDate snapshotDate(JsonNode envelope) {
        JsonNode at = envelope.get("extractedAt");
        if (at == null || at.isNull() || at.asText().isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(at.asText().trim()).withOffsetSameInstant(ZoneOffset.UTC).toLocalDate();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    public static ObjectNode toV1Shape(JsonNode v2) {
        ObjectNode out = F.objectNode();
        copy(out, "mbr_id", v2.get("memberId"));
        copy(out, "first_name", v2.path("name").get("given"));
        copy(out, "last_name", v2.path("name").get("family"));
        copy(out, "birth_year", v2.get("birthYear"));
        copy(out, "preferred_language", v2.get("lang"));
        copy(out, "phone", v2.path("contact").get("phone"));
        copy(out, "care_manager", v2.get("assignedCareManager"));
        out.set("risk_score", riskScore(v2.get("riskScore")));
        copy(out, "open_gaps", v2.get("gaps"));
        copy(out, "last_contact_at", v2.path("lastContact").get("at"));
        copy(out, "last_contact_outcome", v2.path("lastContact").get("outcome"));
        out.set("outreach_opt_out", consent(v2.path("consent").get("outreach")));
        copy(out, "deceased_date", v2.get("deceasedOn"));
        return out;
    }

    /** v2 sends a decimal string. Anything that is not a plain decimal stays textual and is dead-lettered downstream. */
    private static JsonNode riskScore(JsonNode v) {
        if (v == null || v.isNull()) {
            return F.nullNode();
        }
        if (v.isNumber()) {
            return v;
        }
        try {
            return F.numberNode(new BigDecimal(v.asText().trim()));
        } catch (NumberFormatException e) {
            return F.textNode(v.asText());
        }
    }

    /**
     * consent.outreach "revoked" is an opt-out, "granted" is not, missing is unrecorded. Any other
     * value is passed on in a form the normalizer cannot read, so it fails safe to opted-out.
     */
    private static JsonNode consent(JsonNode v) {
        if (v == null || v.isNull() || v.asText().isBlank()) {
            return F.nullNode();
        }
        return switch (v.asText().trim().toLowerCase(Locale.ROOT)) {
            case "revoked" -> F.textNode("Y");
            case "granted" -> F.textNode("N");
            default -> F.textNode("v2-consent:" + v.asText().trim());
        };
    }

    private static void copy(ObjectNode out, String field, JsonNode v) {
        if (v != null && !v.isMissingNode()) {
            out.set(field, v);
        }
    }
}
