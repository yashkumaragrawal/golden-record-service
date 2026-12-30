package com.helio.goldenrecord.match;

import java.text.Normalizer.Form;
import java.util.Locale;
import java.util.Set;

/** Turns messy source values into one agreed form. Pure functions, no I/O. */
public final class Normalizer {
    public enum Consent { OPTED_OUT, OPTED_IN, UNKNOWN }

    public record Phone(String digits, String status) {}

    private static final Set<String> YES = Set.of("y", "yes", "true", "t", "1");
    private static final Set<String> NO = Set.of("n", "no", "false", "f", "0");

    private Normalizer() {}

    /** Blank or unrecognised values are UNKNOWN, which callers must treat as do-not-contact. */
    public static Consent consent(String raw) {
        String v = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (YES.contains(v)) return Consent.OPTED_OUT;
        if (NO.contains(v)) return Consent.OPTED_IN;
        return Consent.UNKNOWN;
    }

    /** Only a plausible 10 digit US number is VALID. Anything else must not drive matching. */
    public static Phone phone(String raw) {
        String d = raw == null ? "" : raw.replaceAll("\\D", "");
        if (d.length() == 11 && d.startsWith("1")) d = d.substring(1);
        if (d.isEmpty()) return new Phone(null, "MISSING");
        boolean ok = d.matches("[2-9]\\d{2}[2-9]\\d{6}") && d.chars().distinct().count() > 1;
        return ok ? new Phone(d, "VALID") : new Phone(null, "INVALID");
    }

    /** Case, accent, space and punctuation insensitive key. */
    public static String key(String raw) {
        if (raw == null) return "";
        return java.text.Normalizer.normalize(raw, Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]", "");
    }
}
