package com.helio.goldenrecord.api;

import com.helio.goldenrecord.config.ApiException;
import com.helio.goldenrecord.config.Caller;
import com.helio.goldenrecord.match.Normalizer;
import com.helio.goldenrecord.merge.GoldenMerger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Read side. Source member ids travel in request bodies only; URLs carry just the random golden id. */
@RestController
@RequestMapping("/v1")
public class MemberController {
    private static final String COLUMNS = """
            g.*, ARRAY(SELECT DISTINCT s.mbr_id FROM source_member s
                 WHERE s.tenant_id = g.tenant_id AND s.golden_id = g.golden_id ORDER BY s.mbr_id) AS mbr_ids""";
    private static final int UNREACHABLE_PENALTY = 25;

    public record LookupRequest(String mbrId, String sourceSystem) {}

    private final JdbcClient db;
    private final Clock clock;

    public MemberController(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    @PostMapping("/members/lookup")
    Map<String, Object> lookup(Caller caller, @RequestBody LookupRequest req) {
        if (req.mbrId() == null || req.mbrId().isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MBR_ID_REQUIRED");
        }
        List<UUID> ids = db.sql("""
                SELECT DISTINCT golden_id FROM source_member
                WHERE tenant_id = :t AND mbr_id = :m AND (:s::text IS NULL OR source_system = :s)""")
                .param("t", caller.tenant()).param("m", req.mbrId().strip()).param("s", req.sourceSystem())
                .query(UUID.class).list();
        if (ids.size() > 1) throw new ApiException(HttpStatus.CONFLICT, "SOURCE_SYSTEM_REQUIRED");
        return find(caller.tenant(), ids.isEmpty() ? null : ids.getFirst());
    }

    @GetMapping("/members/{goldenId}")
    Map<String, Object> get(Caller caller, @PathVariable UUID goldenId) {
        return find(caller.tenant(), canonicalId(db, caller.tenant(), goldenId));
    }

    /** Search. Do-not-contact members are included but clearly flagged and have no phone number. */
    @GetMapping("/members")
    Map<String, Object> search(Caller caller, @RequestParam(name = "care_manager", required = false) String manager,
            @RequestParam(name = "risk_level", required = false) String risk,
            @RequestParam(required = false) String gap, @RequestParam(required = false) Boolean contactable,
            @RequestParam(required = false) UUID after, @RequestParam(defaultValue = "50") int limit) {
        int size = clamp(limit);
        var where = new StringBuilder("g.tenant_id = :t");
        var p = new LinkedHashMap<String, Object>(Map.of("t", caller.tenant(), "limit", size + 1));
        if (manager != null) add(where, p, " AND g.care_manager_key = :cm", "cm", Normalizer.key(manager));
        if (risk != null) add(where, p, " AND lower(g.risk_level) = lower(:risk)", "risk", risk);
        if (gap != null) add(where, p, " AND :gap = ANY (g.open_gaps)", "gap", gap);
        if (contactable != null) add(where, p, " AND g.do_not_contact = :dnc", "dnc", !contactable);
        if (after != null) add(where, p, " AND g.golden_id > :after", "after", after);
        List<Map<String, Object>> rows = new ArrayList<>(db.sql("SELECT " + COLUMNS + " FROM golden_member g WHERE "
                + where + " ORDER BY g.golden_id LIMIT :limit").params(p).query((rs, i) -> view(rs)).list());
        boolean more = rows.size() > size;
        if (more) rows.removeLast();
        var out = new LinkedHashMap<String, Object>();
        out.put("data", rows);
        out.put("next_after", more ? rows.getLast().get("golden_id") : null);
        return out;
    }

    /** Ranked call list for one care manager. Do-not-contact members never appear here. */
    @GetMapping("/worklist")
    Map<String, Object> worklist(Caller caller, @RequestParam("care_manager") String manager,
            @RequestParam(defaultValue = "50") int limit, @RequestParam(defaultValue = "0") int offset) {
        Instant now = clock.instant();
        List<Map<String, Object>> rows = db.sql("SELECT " + COLUMNS + """
                , g.base_score
                  + CASE WHEN g.last_contact_at IS NULL THEN 15
                         WHEN g.last_contact_at < :now::timestamptz - interval '30 days' THEN 10
                         WHEN g.last_contact_at < :now::timestamptz - interval '14 days' THEN 5
                         WHEN g.last_contact_at < :now::timestamptz - interval '3 days' THEN 0
                         ELSE -20 END
                  - CASE WHEN g.phone_status = 'VALID' THEN 0 ELSE :penalty END AS score
                FROM golden_member g
                WHERE g.tenant_id = :t AND g.care_manager_key = :cm
                  AND NOT g.do_not_contact AND g.open_gaps <> '{}'
                ORDER BY score DESC, g.last_contact_at ASC NULLS FIRST, g.golden_id
                LIMIT :limit OFFSET :offset""")
                .param("now", Timestamp.from(now)).param("penalty", UNREACHABLE_PENALTY)
                .param("t", caller.tenant()).param("cm", Normalizer.key(manager))
                .param("limit", clamp(limit)).param("offset", Math.max(0, offset))
                .query((rs, i) -> {
                    Map<String, Object> v = view(rs);
                    v.put("priority_score", rs.getInt("score"));
                    v.put("priority_reasons", reasons(v, now));
                    return v;
                }).list();
        var out = new LinkedHashMap<String, Object>();
        out.put("care_manager", manager);
        out.put("as_of", now);
        out.put("data", rows);
        return out;
    }

    @GetMapping("/care-managers")
    List<Map<String, Object>> managers(Caller caller) {
        return db.sql("""
                SELECT min(care_manager) AS care_manager, count(*) AS members,
                       count(*) FILTER (WHERE NOT do_not_contact AND open_gaps <> '{}') AS on_worklist,
                       count(*) FILTER (WHERE do_not_contact) AS do_not_contact
                FROM golden_member WHERE tenant_id = ? AND care_manager IS NOT NULL
                GROUP BY care_manager_key ORDER BY care_manager_key""")
                .param(caller.tenant()).query().listOfRows();
    }

    /** Follows the alias left behind when two golden records were merged. */
    static UUID canonicalId(JdbcClient db, String tenant, UUID id) {
        return db.sql("SELECT golden_id FROM golden_alias WHERE tenant_id = ? AND old_id = ?")
                .params(tenant, id).query(UUID.class).optional().orElse(id);
    }

    private Map<String, Object> find(String tenant, UUID id) {
        return db.sql("SELECT " + COLUMNS + ", g.provenance::text AS prov FROM golden_member g"
                        + " WHERE g.tenant_id = ? AND g.golden_id = ?")
                .params(tenant, id).query((rs, i) -> {
                    Map<String, Object> v = view(rs);
                    v.put("provenance", new com.fasterxml.jackson.databind.util.RawValue(rs.getString("prov")));
                    return v;
                }).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND"));
    }

    private static Map<String, Object> view(ResultSet rs) throws SQLException {
        boolean dnc = rs.getBoolean("do_not_contact");
        Timestamp contact = rs.getTimestamp("last_contact_at");
        var v = new LinkedHashMap<String, Object>();
        v.put("golden_id", rs.getObject("golden_id"));
        v.put("mbr_ids", GoldenMerger.list(rs.getArray("mbr_ids")));
        v.put("do_not_contact", dnc);
        v.put("dnc_reasons", GoldenMerger.list(rs.getArray("dnc_reasons")));
        v.put("first_name", rs.getString("first_name"));
        v.put("last_name", rs.getString("last_name"));
        v.put("sex", rs.getString("sex"));
        v.put("birth_year", rs.getInt("birth_year"));
        v.put("preferred_language", rs.getString("preferred_language"));
        v.put("phone", dnc ? null : rs.getString("phone"));   // nothing to dial, even by mistake
        v.put("phone_status", rs.getString("phone_status"));
        v.put("care_manager", rs.getString("care_manager"));
        v.put("risk_level", rs.getString("risk_level"));
        v.put("open_gaps", GoldenMerger.list(rs.getArray("open_gaps")));
        v.put("closed_gaps", GoldenMerger.list(rs.getArray("closed_gaps")));
        v.put("last_contact_at", contact == null ? null : contact.toInstant());
        v.put("last_contact_outcome", rs.getString("last_contact_outcome"));
        v.put("quality_flags", GoldenMerger.list(rs.getArray("quality_flags")));
        return v;
    }

    private static List<String> reasons(Map<String, Object> v, Instant now) {
        var out = new ArrayList<String>();
        out.add("Risk: " + v.get("risk_level"));
        out.add("Open gaps: " + String.join(", ", castList(v.get("open_gaps"))));
        Instant contact = (Instant) v.get("last_contact_at");
        out.add(contact == null ? "Never contacted"
                : "Last contact " + Math.max(0, Duration.between(contact, now).toDays()) + " days ago");
        if (!"VALID".equals(v.get("phone_status"))) out.add("Phone needs checking: " + v.get("phone_status"));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<String> castList(Object o) {
        return (List<String>) o;
    }

    private static void add(StringBuilder where, Map<String, Object> p, String sql, String name, Object value) {
        where.append(sql);
        p.put(name, value);
    }

    private static int clamp(int limit) {
        return Math.max(1, Math.min(200, limit));
    }
}
