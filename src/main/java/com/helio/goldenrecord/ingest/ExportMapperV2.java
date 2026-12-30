package com.helio.goldenrecord.ingest;

import static com.helio.goldenrecord.ingest.JsonFields.required;
import static com.helio.goldenrecord.ingest.JsonFields.text;

import com.fasterxml.jackson.databind.JsonNode;
import com.helio.goldenrecord.match.Normalizer;
import com.helio.goldenrecord.match.Normalizer.Consent;
import com.helio.goldenrecord.match.Normalizer.Phone;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/** The only class that knows the v2 feed field names. See schema_v2.md for the v1 to v2 mapping. */
@Component
public class ExportMapperV2 {
    /** Assumption until Helio confirms: tier 4 is the highest risk. */
    private static final List<String> RISK_BY_TIER = List.of("Low", "Moderate", "High", "Very High");

    public SourceMember member(JsonNode n) {
        if (!n.isObject()) throw new BadRecordException("NOT_AN_OBJECT");
        List<String> flags = new ArrayList<>();
        Instant updatedAt = JsonFields.instant(n, "record_updated_at");

        var open = new TreeSet<String>();
        var closed = new TreeSet<String>();
        if (!n.path("care_gaps").isArray()) throw new BadRecordException("INVALID_CARE_GAPS");
        for (JsonNode g : n.path("care_gaps")) {
            // Only an explicit "closed" closes a gap. Anything unreadable stays open.
            ("closed".equalsIgnoreCase(text(g, "status")) ? closed : open).add(required(g, "measure"));
        }
        closed.removeAll(open);

        Phone phone = Normalizer.phone(text(n.path("contact"), "phone"));
        if (!phone.status().equals("VALID")) flags.add("PHONE_" + phone.status());
        Consent consent = consent(text(n.path("consent"), "outreach"));
        if (consent == Consent.UNKNOWN) flags.add("CONSENT_UNKNOWN");
        int tier = n.path("risk_tier").isInt() ? n.path("risk_tier").intValue() : 0;
        boolean knownTier = tier >= 1 && tier <= RISK_BY_TIER.size();
        if (!knownTier) flags.add("RISK_TIER_INVALID");
        Instant lastContact = JsonFields.contactTime(n.path("last_contact"), "at", flags);

        return new SourceMember(2, required(n, "member_key"), updatedAt, required(n.path("name"), "given"),
                required(n.path("name"), "family"), text(n, "sex"),
                JsonFields.birthYear(n, updatedAt.atZone(ZoneOffset.UTC).getYear()), text(n, "language"), phone,
                text(n, "assigned_cm"), knownTier ? RISK_BY_TIER.get(tier - 1) : null, List.copyOf(open),
                List.copyOf(closed), lastContact, text(n.path("last_contact"), "outcome"), consent,
                text(n, "deceased_on") != null, List.copyOf(flags));
    }

    /** The meaning is flipped from v1: "granted" allows contact, where v1 "Y" forbade it. */
    private static Consent consent(String raw) {
        if ("revoked".equalsIgnoreCase(raw)) return Consent.OPTED_OUT;
        if ("granted".equalsIgnoreCase(raw)) return Consent.OPTED_IN;
        return Consent.UNKNOWN;
    }
}
