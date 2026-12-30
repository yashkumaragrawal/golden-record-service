package com.helio.goldenrecord.merge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helio.goldenrecord.match.NameMatcher;
import com.helio.goldenrecord.match.Normalizer;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Rebuilds a golden record from everything linked to it: source records, claims and outcomes.
 * It never patches the previous result, so replays cannot change the answer.
 */
@Component
public class GoldenMerger {
    private static final Map<String, Integer> RISK =
            Map.of("VERY HIGH", 40, "HIGH", 30, "MODERATE", 20, "LOW", 10);
    private static final int POINTS_PER_GAP = 15;
    private static final int COL_E_MAX_AGE = 75;

    private record Src(int version, String source, String mbrId, Instant effectiveAt, String firstName, String lastName,
                       String sex, int birthYear, String language, String phone, String phoneStatus,
                       String careManager, String risk, Map<String, Gap> gaps, Instant contactAt, String contactOutcome,
                       String consent, boolean optOutSeen, boolean deceased, List<String> flags) {
        String ref() {
            return source + "/" + mbrId + (version == 1 ? "" : "@v" + version);
        }
    }

    /** What a feed last said about one measure, and when. */
    public record Gap(boolean open, Instant asOf) {}

    private record Holds(boolean any, boolean optOut, boolean deceased) {}

    private record Contact(Instant at, String outcome) {}

    private final JdbcClient db;
    private final NameMatcher names;
    private final ObjectMapper json;

    public GoldenMerger(JdbcClient db, NameMatcher names, ObjectMapper json) {
        this.db = db;
        this.names = names;
        this.json = json;
    }

    /** Recomputes the given goldens plus their open-review partners, whose do-not-contact hold may change. */
    public void recompute(String tenant, Collection<UUID> goldenIds) {
        Set<UUID> all = new TreeSet<>(goldenIds);
        for (UUID id : goldenIds) {
            all.addAll(db.sql("""
                    SELECT CASE WHEN golden_a = :g THEN golden_b ELSE golden_a END FROM match_review
                    WHERE tenant_id = :t AND :g IN (golden_a, golden_b)""")
                    .param("t", tenant).param("g", id).query(UUID.class).list());
        }
        boolean serveV2 = servesV2(db, tenant);
        all.forEach(id -> recomputeOne(tenant, id, serveV2));
        // Second pass: a possible duplicate is blocked by its partner's reasons, which pass one just settled.
        for (UUID id : all) {
            if (hasReview(tenant, id)) recomputeOne(tenant, id, serveV2);
        }
    }

    public static boolean servesV2(JdbcClient db, String tenant) {
        return db.sql("SELECT serve_v2 FROM feed_setting WHERE tenant_id = ?").param(tenant)
                .query(Boolean.class).optional().orElse(true);
    }

    private boolean hasReview(String tenant, UUID id) {
        return db.sql("SELECT EXISTS (SELECT 1 FROM match_review WHERE tenant_id = :t AND :g IN (golden_a, golden_b))")
                .param("t", tenant).param("g", id).query(Boolean.class).single();
    }

    private void recomputeOne(String tenant, UUID id, boolean serveV2) {
        // Best source first: newest record, then the formal name over a nickname, then a stable tie-break.
        List<Src> all = db.sql("SELECT * FROM source_member WHERE tenant_id = ? AND golden_id = ?")
                .params(tenant, id).query((rs, i) -> src(rs)).list().stream()
                .sorted(Comparator.comparing(Src::effectiveAt).reversed()
                        .thenComparing(s -> names.isNickname(s.firstName()))
                        .thenComparing(Src::mbrId).thenComparing(Src::source)
                        .thenComparing(Comparator.comparing(Src::version).reversed()))
                .toList();
        if (all.isEmpty()) return;   // merged into another golden earlier in this batch

        // Falling back to v1 hides v2 values. Its do-not-contact signals still count: see dncReasons.
        List<Src> v1Only = all.stream().filter(s -> s.version() == 1).toList();
        boolean unknownToV1 = !serveV2 && v1Only.isEmpty();
        List<Src> sources = serveV2 || unknownToV1 ? all : v1Only;

        Map<String, String> from = new LinkedHashMap<>();
        Src best = sources.getFirst();
        from.put("identity", best.ref());
        String sex = pick(sources, Src::sex, "sex", from);   // v2 can leave it out
        String language = pick(sources, Src::language, "preferred_language", from);
        String manager = pick(sources, Src::careManager, "care_manager", from);
        String risk = pick(sources, Src::risk, "risk_level", from);
        String phone = pick(sources, Src::phone, "phone", from);

        Set<String> flags = new TreeSet<>();
        newestPerKey(sources).forEach(s -> flags.addAll(s.flags()));
        if (newestPerKey(sources).stream().map(Src::careManager).filter(Objects::nonNull).distinct().count() > 1) {
            flags.add("CARE_MANAGER_CONFLICT");
        }

        // Contact fields are the one place with a true event time, so the latest contact wins.
        Contact contact = sources.stream().filter(s -> s.contactAt() != null)
                .max(Comparator.comparing(Src::contactAt).thenComparing(Src::mbrId))
                .map(s -> {
                    from.put("last_contact", s.ref());
                    return new Contact(s.contactAt(), s.contactOutcome());
                }).orElse(null);
        Contact logged = db.sql("""
                SELECT occurred_at, outcome FROM outcome_log WHERE tenant_id = ? AND golden_id = ?
                ORDER BY occurred_at DESC, outcome_id LIMIT 1""").params(tenant, id)
                .query((rs, i) -> new Contact(rs.getTimestamp(1).toInstant(), rs.getString(2)))
                .optional().orElse(null);
        if (logged != null && (contact == null || !logged.at().isBefore(contact.at()))) {
            contact = logged;
            from.put("last_contact", "outcome_log");
        }

        String phoneStatus = phone != null ? "VALID" : best.phoneStatus();
        if (phone != null && contact != null && "wrong_number".equals(contact.outcome())) {
            phoneStatus = "REPORTED_WRONG";
        }

        Set<String> open = new TreeSet<>();
        Set<String> closed = new TreeSet<>();
        splitGaps(tenant, id, sources, open, closed);
        if (open.contains("COL-E") && best.effectiveAt().atZone(ZoneOffset.UTC).getYear() - best.birthYear() > COL_E_MAX_AGE) {
            flags.add("COL-E_AGE_CHECK");
        }

        List<String> dnc = dncReasons(tenant, id, all, sources);
        if (dnc.contains("IDENTITY_CONFLICT")) flags.add("IDENTITY_CONFLICT");
        if (unknownToV1) dnc.add("ONLY_IN_SWITCHED_OFF_FEED");
        int score = RISK.getOrDefault(String.valueOf(risk).toUpperCase(Locale.ROOT), 0)
                + POINTS_PER_GAP * open.size();

        db.sql("""
                UPDATE golden_member SET first_name = :first, last_name = :last, sex = :sex, birth_year = :born,
                    preferred_language = :lang, phone = :phone, phone_status = :phoneStatus, care_manager = :cm,
                    care_manager_key = :cmKey, risk_level = :risk, open_gaps = :open, closed_gaps = :closed,
                    last_contact_at = :contactAt, last_contact_outcome = :contactOutcome, do_not_contact = :dnc,
                    dnc_reasons = :reasons, quality_flags = :flags, provenance = :prov::jsonb,
                    base_score = :score, updated_at = now()
                WHERE tenant_id = :t AND golden_id = :g""")
                .param("first", best.firstName()).param("last", best.lastName()).param("sex", sex)
                .param("born", best.birthYear()).param("lang", language).param("phone", phone)
                .param("phoneStatus", phoneStatus).param("cm", manager).param("cmKey", Normalizer.key(manager))
                .param("risk", risk).param("open", array(open)).param("closed", array(closed))
                .param("contactAt", contact == null ? null : Timestamp.from(contact.at()))
                .param("contactOutcome", contact == null ? null : contact.outcome())
                .param("dnc", !dnc.isEmpty()).param("reasons", array(dnc)).param("flags", array(flags))
                .param("prov", toJson(from)).param("score", score).param("t", tenant).param("g", id)
                .update();
    }

    /**
     * Per measure, the newest statement from any feed wins. A record that does not mention a measure says
     * nothing about it. An open gap is closed by a closes_gap claim received on or after that statement.
     */
    private void splitGaps(String tenant, UUID id, List<Src> sources, Set<String> open, Set<String> closed) {
        Map<String, Gap> latest = new LinkedHashMap<>();
        sources.forEach(s -> s.gaps().forEach((measure, gap) -> latest.merge(measure, gap, GoldenMerger::newer)));
        Map<String, LocalDate> closingClaims = new LinkedHashMap<>();
        db.sql("""
                SELECT c.code, max(c.received_date) AS received FROM claim c
                JOIN source_member s USING (tenant_id, source_system, mbr_id)
                WHERE tenant_id = ? AND s.golden_id = ? AND c.note = 'closes_gap' GROUP BY c.code""")
                .params(tenant, id)
                .query(rs -> { closingClaims.put(rs.getString(1), rs.getObject(2, LocalDate.class)); });
        latest.forEach((measure, gap) -> {
            LocalDate received = closingClaims.get(measure);
            boolean claimed = received != null
                    && !received.isBefore(gap.asOf().atZone(ZoneOffset.UTC).toLocalDate());
            (gap.open() && !claimed ? open : closed).add(measure);
        });
    }

    /** On a tie the gap stays open: an extra call is better than a missed screening. */
    private static Gap newer(Gap a, Gap b) {
        int order = a.asOf().compareTo(b.asOf());
        if (order == 0) return a.open() ? a : b;
        return order > 0 ? a : b;
    }

    /** Stored form of one record's gaps, on top of what the same feed said earlier (null to start fresh). */
    public String gapsJson(Collection<String> open, Collection<String> closed, Instant asOf, String earlier) {
        Map<String, Gap> gaps = new TreeMap<>(earlier == null ? Map.of() : readGaps(earlier));
        closed.forEach(m -> gaps.put(m, new Gap(false, asOf)));
        open.forEach(m -> gaps.put(m, new Gap(true, asOf)));
        return toJson(gaps);
    }

    private Map<String, Gap> readGaps(String value) {
        try {
            return json.readValue(value, new TypeReference<Map<String, Gap>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored gaps not readable");
        }
    }

    /** The current record for each source key, whichever feed version it came from. */
    private static Collection<Src> newestPerKey(List<Src> newestFirst) {
        Map<String, Src> out = new LinkedHashMap<>();
        newestFirst.forEach(s -> out.putIfAbsent(s.source() + "/" + s.mbrId(), s));
        return out.values();
    }

    /**
     * Strictest signal wins, from either feed version, even one that is older or switched off.
     * Only a blank consent can be settled by a newer explicit answer. An opt-out cannot.
     */
    private List<String> dncReasons(String tenant, UUID id, List<Src> all, List<Src> served) {
        List<String> reasons = new ArrayList<>();
        Holds holds = db.sql("""
                SELECT count(*) > 0, coalesce(bool_or(opt_out_seen), false), coalesce(bool_or(deceased_seen), false)
                FROM identity_hold h WHERE h.tenant_id = :t AND EXISTS (SELECT 1 FROM source_member s
                    WHERE s.tenant_id = h.tenant_id AND s.source_system = h.source_system AND s.mbr_id = h.mbr_id
                      AND s.golden_id = :g)""").param("t", tenant).param("g", id)
                .query((rs, i) -> new Holds(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3))).single();
        if (holds.any()) reasons.add("IDENTITY_CONFLICT");
        if (holds.deceased() || all.stream().anyMatch(Src::deceased)) reasons.add("DECEASED");
        boolean toldUs = db.sql("""
                SELECT EXISTS (SELECT 1 FROM outcome_log
                WHERE tenant_id = ? AND golden_id = ? AND outcome = 'opted_out')""")
                .params(tenant, id).query(Boolean.class).single();
        if (toldUs || holds.optOut() || all.stream().anyMatch(Src::optOutSeen)) reasons.add("OPTED_OUT");
        if (Stream.of(all, served).flatMap(l -> newestPerKey(l).stream())
                .anyMatch(s -> s.consent().equals("UNKNOWN"))) reasons.add("CONSENT_UNKNOWN");
        boolean blockedTwin = db.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM match_review r
                    JOIN golden_member p ON p.tenant_id = r.tenant_id
                        AND p.golden_id = CASE WHEN r.golden_a = :g THEN r.golden_b ELSE r.golden_a END
                    WHERE r.tenant_id = :t AND :g IN (r.golden_a, r.golden_b)
                      AND p.dnc_reasons && ARRAY['DECEASED', 'OPTED_OUT', 'CONSENT_UNKNOWN', 'IDENTITY_CONFLICT'])""")
                .param("t", tenant).param("g", id).query(Boolean.class).single();
        if (blockedTwin) reasons.add("POSSIBLE_DUPLICATE_OF_DNC_MEMBER");
        return reasons;
    }

    private static String pick(List<Src> sources, Function<Src, String> field, String name, Map<String, String> from) {
        for (Src s : sources) {
            if (field.apply(s) != null) {
                from.put(name, s.ref());
                return field.apply(s);
            }
        }
        return null;
    }

    private Src src(ResultSet rs) throws SQLException {
        Timestamp at = rs.getTimestamp("last_contact_at");
        return new Src(rs.getInt("schema_version"), rs.getString("source_system"), rs.getString("mbr_id"),
                rs.getTimestamp("effective_at").toInstant(), rs.getString("first_name"),
                rs.getString("last_name"), rs.getString("sex"), rs.getInt("birth_year"),
                rs.getString("preferred_language"), rs.getString("phone"), rs.getString("phone_status"),
                rs.getString("care_manager"), rs.getString("risk_level"), readGaps(rs.getString("gaps")),
                at == null ? null : at.toInstant(), rs.getString("last_contact_outcome"), rs.getString("consent"),
                rs.getBoolean("opt_out_seen"), rs.getBoolean("deceased_seen"), list(rs.getArray("quality_flags")));
    }

    public static List<String> list(Array a) throws SQLException {
        return List.of((String[]) a.getArray());
    }

    public static String[] array(Collection<String> values) {
        return values.toArray(String[]::new);
    }

    private String toJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("value not serialisable");
        }
    }
}
