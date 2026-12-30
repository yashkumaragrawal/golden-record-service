package com.helio.goldenrecord.ingest;

import com.helio.goldenrecord.match.Normalizer.Consent;
import com.helio.goldenrecord.match.Normalizer.Phone;
import java.time.Instant;
import java.util.List;

/**
 * One validated, normalised source record. Every feed version is mapped to this shape.
 * effectiveAt orders records: the snapshot date for v1, record_updated_at for v2.
 */
public record SourceMember(
        int schemaVersion, String mbrId, Instant effectiveAt, String firstName, String lastName, String sex,
        int birthYear, String preferredLanguage, Phone phone, String careManager, String riskLevel,
        List<String> openGaps, List<String> closedGaps, Instant lastContactAt, String lastContactOutcome,
        Consent consent, boolean deceased, List<String> qualityFlags) {

    /**
     * Hash of the normalised content, so a cosmetic change in the export is not a real change.
     * Closed gaps are added only when present, which keeps the hashes of stored v1 rows valid.
     */
    String contentHash() {
        String content = String.join("\u001f", firstName, lastName, String.valueOf(sex),
                String.valueOf(birthYear), String.valueOf(preferredLanguage), String.valueOf(phone),
                String.valueOf(careManager), String.valueOf(riskLevel), openGaps.toString(),
                String.valueOf(lastContactAt), String.valueOf(lastContactOutcome), consent.name(),
                String.valueOf(deceased), qualityFlags.toString());
        return Hashes.sha256(closedGaps.isEmpty() ? content : content + "\u001f" + closedGaps);
    }
}
