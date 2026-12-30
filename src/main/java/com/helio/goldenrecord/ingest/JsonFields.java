package com.helio.goldenrecord.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/** Field readers shared by the feed mappers. Errors name the field, never its value. */
final class JsonFields {
    private JsonFields() {}

    /** Null when absent, null, blank or not a plain value. */
    static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        if (v.isMissingNode() || v.isNull() || !v.isValueNode()) return null;
        // PostgreSQL text cannot hold NUL, so drop it before it reaches the store.
        String s = v.asText().replace("\u0000", "").strip();
        return s.isEmpty() ? null : s;
    }

    static String required(JsonNode n, String field) {
        String v = text(n, field);
        if (v == null) throw new BadRecordException("MISSING_" + field.toUpperCase(Locale.ROOT));
        return v;
    }

    static LocalDate date(JsonNode n, String field) {
        try {
            return LocalDate.parse(required(n, field));
        } catch (DateTimeException e) {
            throw new BadRecordException("INVALID_" + field.toUpperCase(Locale.ROOT));
        }
    }

    static Instant instant(JsonNode n, String field) {
        try {
            return Instant.parse(required(n, field));
        } catch (DateTimeException e) {
            throw new BadRecordException("INVALID_" + field.toUpperCase(Locale.ROOT));
        }
    }

    static int birthYear(JsonNode n, int latest) {
        JsonNode year = n.path("birth_year");
        if (!year.isInt() || year.intValue() < 1900 || year.intValue() > latest) {
            throw new BadRecordException("INVALID_BIRTH_YEAR");
        }
        return year.intValue();
    }

    /** A bad contact time is not worth losing the record for, so it is dropped and flagged. */
    static Instant contactTime(JsonNode n, String field, List<String> flags) {
        if (text(n, field) == null) return null;
        try {
            return Instant.parse(text(n, field));
        } catch (DateTimeException e) {
            flags.add("LAST_CONTACT_INVALID");
            return null;
        }
    }
}
