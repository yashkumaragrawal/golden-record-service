package com.helio.goldenrecord.api;

import com.helio.goldenrecord.config.ApiException;
import com.helio.goldenrecord.config.Caller;
import com.helio.goldenrecord.ingest.IngestService;
import com.helio.goldenrecord.merge.GoldenMerger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The v1 to v2 cutover: how the two feeds compare, and the switch back to v1 values. */
@RestController
@RequestMapping("/v1/admin/feed")
public class FeedController {
    private static final Logger log = LoggerFactory.getLogger(FeedController.class);

    public record FeedRequest(Boolean serveV2) {}

    private final JdbcClient db;
    private final GoldenMerger merger;

    public FeedController(JdbcClient db, GoldenMerger merger) {
        this.db = db;
        this.merger = merger;
    }

    @GetMapping
    Map<String, Object> feed(Caller caller) {
        caller.requireAdmin();
        String t = caller.tenant();
        var out = new LinkedHashMap<String, Object>();
        out.put("serving_v2", GoldenMerger.servesV2(db, t));
        out.put("reconciliation", db.sql("""
                WITH keys AS (
                    SELECT source_system, mbr_id, max(effective_at) FILTER (WHERE schema_version = 1) AS v1,
                           max(effective_at) FILTER (WHERE schema_version = 2) AS v2
                    FROM source_member WHERE tenant_id = :t GROUP BY source_system, mbr_id)
                SELECT count(v1) AS v1_members, count(v2) AS v2_members_applied,
                       (SELECT count(*) FROM identity_hold WHERE tenant_id = :t) AS held_for_review,
                       count(*) FILTER (WHERE v1 IS NOT NULL AND v2 IS NOT NULL) AS in_both,
                       count(*) FILTER (WHERE v2 > v1) AS in_both_v2_newer,
                       count(*) FILTER (WHERE v2 <= v1) AS in_both_v1_newer,
                       count(*) FILTER (WHERE v2 IS NULL) AS only_v1,
                       count(*) FILTER (WHERE v1 IS NULL) AS only_v2
                FROM keys""").param("t", t).query().singleRow());
        out.put("held", db.sql("""
                SELECT mbr_id, source_system, schema_version, differs, effective_at, created_at FROM identity_hold
                WHERE tenant_id = ? ORDER BY mbr_id LIMIT 200""").param(t)
                .query((rs, i) -> {
                    var h = new LinkedHashMap<String, Object>();
                    h.put("mbr_id", rs.getString("mbr_id"));
                    h.put("source_system", rs.getString("source_system"));
                    h.put("schema_version", rs.getInt("schema_version"));
                    h.put("differs", GoldenMerger.list(rs.getArray("differs")));
                    h.put("effective_at", rs.getTimestamp("effective_at").toInstant());
                    h.put("held_since", rs.getTimestamp("created_at").toInstant());
                    return h;
                }).list());
        return out;
    }

    /**
     * false serves v1 values only. v2 pages are still accepted and v2 opt-outs still block outreach,
     * so switching back loses nothing. Readers see the old state until the rebuild commits.
     */
    @PutMapping
    @Transactional
    public Map<String, Object> change(Caller caller, @RequestBody FeedRequest req) {
        caller.requireAdmin();
        if (req.serveV2() == null) throw new ApiException(HttpStatus.BAD_REQUEST, "SERVE_V2_REQUIRED");
        String t = caller.tenant();
        IngestService.lockTenant(db, t);
        db.sql("""
                INSERT INTO feed_setting (tenant_id, serve_v2) VALUES (?, ?)
                ON CONFLICT (tenant_id) DO UPDATE SET serve_v2 = excluded.serve_v2, changed_at = now()""")
                .params(t, req.serveV2()).update();
        List<UUID> affected = db.sql("""
                SELECT DISTINCT golden_id FROM source_member WHERE tenant_id = ? AND schema_version = 2""")
                .param(t).query(UUID.class).list();
        merger.recompute(t, affected);
        log.atWarn().addKeyValue("event", "feed_switched").addKeyValue("tenant", t)
                .addKeyValue("serving_v2", req.serveV2()).addKeyValue("members_rebuilt", affected.size())
                .log("feed switched");
        return feed(caller);
    }
}
