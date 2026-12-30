package com.helio.goldenrecord.ingest;

import static com.helio.goldenrecord.ingest.JsonFields.date;
import static com.helio.goldenrecord.ingest.JsonFields.required;
import static com.helio.goldenrecord.ingest.JsonFields.text;

import com.fasterxml.jackson.databind.JsonNode;
import com.helio.goldenrecord.match.Normalizer;
import com.helio.goldenrecord.match.Normalizer.Phone;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/** The only class that knows the v1 export field names. */
@Component
public class ExportMapperV1 {
    public record Claim(String mbrId, String code, LocalDate serviceDate, LocalDate receivedDate, String note) {}

    public SourceMember member(JsonNode n, LocalDate snapshotDate) {
        if (!n.isObject()) throw new BadRecordException("NOT_AN_OBJECT");
        List<String> flags = new ArrayList<>();
        int birthYear = JsonFields.birthYear(n, snapshotDate.getYear());
        JsonNode gaps = n.path("open_gaps");
        if (!gaps.isArray()) throw new BadRecordException("INVALID_OPEN_GAPS");
        var open = new TreeSet<String>();
        gaps.forEach(g -> open.add(g.asText().strip()));

        Phone phone = Normalizer.phone(text(n, "phone"));
        if (!phone.status().equals("VALID")) flags.add("PHONE_" + phone.status());
        var consent = Normalizer.consent(text(n, "outreach_opt_out"));
        if (consent == Normalizer.Consent.UNKNOWN) flags.add("CONSENT_UNKNOWN");
        Instant lastContact = JsonFields.contactTime(n, "last_contact_at", flags);

        return new SourceMember(1, required(n, "mbr_id"), snapshotDate.atStartOfDay(ZoneOffset.UTC).toInstant(),
                required(n, "first_name"), required(n, "last_name"), text(n, "sex"), birthYear,
                text(n, "preferred_language"), phone, text(n, "care_manager"), text(n, "risk_level"),
                List.copyOf(open), List.of(), lastContact, text(n, "last_contact_outcome"), consent,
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
}
