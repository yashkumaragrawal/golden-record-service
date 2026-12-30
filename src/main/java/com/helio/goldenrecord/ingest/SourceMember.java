package com.helio.goldenrecord.ingest;

import com.helio.goldenrecord.match.Normalizer.Consent;
import com.helio.goldenrecord.match.Normalizer.Phone;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** One validated, normalised source record. Independent of the export's JSON shape. */
public record SourceMember(
        String mbrId, LocalDate snapshotDate, String firstName, String lastName, String sex, int birthYear,
        String preferredLanguage, Phone phone, String careManager, String riskLevel, List<String> openGaps,
        Instant lastContactAt, String lastContactOutcome, Consent consent, boolean deceased,
        List<String> qualityFlags) {

    /** Hash of the normalised content, so a cosmetic change in the export is not a real change. */
    String contentHash() {
        return Hashes.sha256(String.join("\u001f", firstName, lastName, String.valueOf(sex),
                String.valueOf(birthYear), String.valueOf(preferredLanguage), String.valueOf(phone),
                String.valueOf(careManager), String.valueOf(riskLevel), openGaps.toString(),
                String.valueOf(lastContactAt), String.valueOf(lastContactOutcome), consent.name(),
                String.valueOf(deceased), qualityFlags.toString()));
    }
}
