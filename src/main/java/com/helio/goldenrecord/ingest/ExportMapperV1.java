package com.helio.goldenrecord.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.helio.goldenrecord.match.Normalizer;
import com.helio.goldenrecord.match.Normalizer.Phone;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/** The only class that knows the v1 export field names. A new source schema gets its own mapper. */
@Component
public class ExportMapperV1 {
    public record Claim(String mbrId, String code, LocalDate serviceDate, LocalDate receivedDate, String note) {}

    public SourceMember member(JsonNode n, LocalDate snapshotDate) {
        if (!n.isObject()) throw new BadRecordException("NOT_AN_OBJECT");
        List<String> flags = new ArrayList<>();

        JsonNode year = n.path("birth_year");
        if (!year.isInt() || year.intValue() < 1900 || year.intValue() > snapshotDate.getYear()) {
            throw new BadRecordException("INVALID_BIRTH_YEAR");
        }
        JsonNode gaps = n.path("open_gaps");
        if (!gaps.isArray()) throw new BadRecordException("INVALID_OPEN_GAPS");
        var open = new TreeSet<String>();
        gaps.forEach(g -> open.add(g.asText().strip()));

        Phone phone = Normalizer.phone(text(n, "phone"));
        if (!phone.status().equals("VALID")) flags.add("PHONE_" + phone.status());
        var consent = Normalizer.consent(text(n, "outreach_opt_out"));
        if (consent == Normalizer.Consent.UNKNOWN) flags.add("CONSENT_UNKNOWN");

        Instant lastContact = null;
        if (text(n, "last_contact_at") != null) {
            try {
                lastContact = Instant.parse(text(n, "last_contact_at"));
            } catch (DateTimeException e) {
                flags.add("LAST_CONTACT_INVALID");
            }
        }
        return new SourceMember(required(n, "mbr_id"), snapshotDate, required(n, "first_name"),
                required(n, "last_name"), text(n, "sex"), year.intValue(), text(n, "preferred_language"), phone,
                text(n, "care_manager"), text(n, "risk_level"), List.copyOf(open), lastContact,
                text(n, "last_contact_outcome"), consent,
                // Any value here, even an unreadable date, means we must not call.
                text(n, "deceased_date") != null, List.copyOf(flags));
    }

    public Claim claim(JsonNode n) {
        if (!n.isObject()) throw new BadRecordException("NOT_AN_OBJECT");
        Claim c = new Claim(required(n, "mbr_id"), required(n, "code"), date(n, "service_date"),
                date(n, "received_date"), required(n, "note"));
        if (c.serviceDate().isAfter(c.receivedDate())) throw new BadRecordException("SERVICE_AFTER_RECEIVED");
        return c;
    }

    static LocalDate date(JsonNode n, String field) {
        try {
            return LocalDate.parse(required(n, field));
        } catch (DateTimeException e) {
            throw new BadRecordException("INVALID_" + field.toUpperCase(Locale.ROOT));
        }
    }

    private static String required(JsonNode n, String field) {
        String v = text(n, field);
        if (v == null) throw new BadRecordException("MISSING_" + field.toUpperCase(Locale.ROOT));
        return v;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        if (v.isMissingNode() || v.isNull() || !v.isValueNode()) return null;
        // PostgreSQL text cannot hold NUL, so drop it before it reaches the store.
        String s = v.asText().replace("\u0000", "").strip();
        return s.isEmpty() ? null : s;
    }
}
