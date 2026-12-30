package com.helio.goldenrecord.api;

import com.helio.goldenrecord.config.Caller;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

/** Admin views. The public page shows aggregate counts for one configured tenant and nothing else. */
@RestController
public class StatusController {
    private final JdbcClient db;
    private final String publicTenant;

    public StatusController(JdbcClient db, @Value("${app.public-status-tenant}") String publicTenant) {
        this.db = db;
        this.publicTenant = publicTenant;
    }

    @GetMapping("/v1/admin/status")
    Map<String, Object> status(Caller caller) {
        caller.requireAdmin();
        String t = caller.tenant();
        var out = new LinkedHashMap<String, Object>();
        out.put("tenant", t);
        out.put("counts", counts(t));
        out.put("dnc_reasons", db.sql("""
                SELECT reason, count(*) AS members FROM golden_member, unnest(dnc_reasons) reason
                WHERE tenant_id = ? GROUP BY reason ORDER BY reason""").param(t).query().listOfRows());
        out.put("quality_flags", db.sql("""
                SELECT flag, count(*) AS members FROM golden_member, unnest(quality_flags) flag
                WHERE tenant_id = ? GROUP BY flag ORDER BY flag""").param(t).query().listOfRows());
        out.put("snapshots", db.sql("""
                SELECT source_system, snapshot_date::text, count(DISTINCT page) AS pages_received,
                       max(total_pages) AS pages_expected
                FROM ingest_run WHERE tenant_id = ? AND kind = 'members'
                GROUP BY source_system, snapshot_date ORDER BY snapshot_date DESC LIMIT 10""")
                .param(t).query().listOfRows());
        out.put("recent_runs", db.sql("""
                SELECT run_id, kind, source_system, page, received, created, updated, unchanged, stale, held, rejected,
                       finished_at FROM ingest_run WHERE tenant_id = ? ORDER BY finished_at DESC LIMIT 10""")
                .param(t).query().listOfRows());
        return out;
    }

    @GetMapping("/v1/admin/dead-letters")
    List<Map<String, Object>> deadLetters(Caller caller) {
        caller.requireAdmin();
        return db.sql("""
                SELECT id, kind, source_system, reason, created_at FROM dead_letter WHERE tenant_id = ?
                ORDER BY created_at DESC LIMIT 100""").param(caller.tenant()).query().listOfRows();
    }

    @GetMapping("/v1/admin/reviews")
    List<Map<String, Object>> reviews(Caller caller) {
        caller.requireAdmin();
        return db.sql("""
                SELECT golden_a, golden_b, reason, created_at FROM match_review WHERE tenant_id = ?
                ORDER BY created_at LIMIT 100""").param(caller.tenant()).query().listOfRows();
    }

    @GetMapping("/v1/admin/merges")
    List<Map<String, Object>> merges(Caller caller) {
        caller.requireAdmin();
        return db.sql("""
                SELECT golden_id, source_system, mbr_id, rule, created_at FROM merge_audit
                WHERE tenant_id = ? AND action = 'MERGED' ORDER BY id DESC LIMIT 100""")
                .param(caller.tenant()).query().listOfRows();
    }

    @GetMapping(value = "/", produces = "text/html;charset=UTF-8")
    String page() {
        var rows = new StringBuilder();
        if (!publicTenant.isBlank()) {
            counts(publicTenant).forEach((k, v) -> rows.append("<tr><td>")
                    .append(HtmlUtils.htmlEscape(k.replace('_', ' '))).append("</td><td>").append(v)
                    .append("</td></tr>"));
        }
        return """
                <!doctype html><html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width"><title>Golden record service</title>
                <style>body{font:16px system-ui;max-width:40rem;margin:3rem auto;padding:0 1rem}
                td{padding:.35rem 1.5rem .35rem 0;border-bottom:1px solid #ddd}td+td{text-align:right}</style></head>
                <body><h1>Golden record service</h1><p>Status: up. Aggregate counts only, synthetic data.</p>
                <table>%s</table>
                <p><a href="/health/liveness">Health</a> &middot; <a href="/health/readiness">Readiness</a></p>
                <p>Everything under /v1 needs an X-API-Key header. See the README.</p></body></html>"""
                .formatted(rows);
    }

    private Map<String, Object> counts(String tenant) {
        return db.sql("""
                SELECT
                  (SELECT count(DISTINCT (source_system, mbr_id)) FROM source_member WHERE tenant_id = :t) AS source_records,
                  (SELECT count(*) FROM golden_member WHERE tenant_id = :t) AS golden_members,
                  (SELECT count(*) FROM golden_member WHERE tenant_id = :t AND do_not_contact) AS do_not_contact,
                  (SELECT count(*) FROM golden_member WHERE tenant_id = :t AND NOT do_not_contact
                     AND open_gaps <> '{}') AS on_worklist,
                  (SELECT coalesce(sum(cardinality(open_gaps)), 0) FROM golden_member WHERE tenant_id = :t) AS open_gaps,
                  (SELECT count(*) FROM golden_member g, unnest(g.closed_gaps) measure WHERE g.tenant_id = :t
                     AND EXISTS (SELECT 1 FROM source_member s JOIN claim c USING (tenant_id, source_system, mbr_id)
                       WHERE s.tenant_id = :t AND s.golden_id = g.golden_id AND c.code = measure
                         AND c.note = 'closes_gap')) AS gaps_closed_by_claims,
                  (SELECT count(*) FROM claim WHERE tenant_id = :t) AS claims,
                  (SELECT count(*) FROM claim c WHERE tenant_id = :t AND NOT EXISTS (SELECT 1 FROM source_member s
                     WHERE s.tenant_id = c.tenant_id AND s.source_system = c.source_system AND s.mbr_id = c.mbr_id))
                     AS claims_waiting_for_member,
                  (SELECT count(*) FROM outcome_log WHERE tenant_id = :t) AS outcomes_logged,
                  (SELECT count(*) FROM outcome_log WHERE tenant_id = :t AND contacted_while_dnc)
                     AS contacts_while_do_not_contact,
                  (SELECT count(*) FROM match_review WHERE tenant_id = :t) AS possible_duplicates_to_review,
                  (SELECT count(*) FROM identity_hold WHERE tenant_id = :t) AS identity_conflicts_held,
                  (SELECT count(*) FROM dead_letter WHERE tenant_id = :t) AS dead_letters""")
                .param("t", tenant).query().singleRow();
    }
}
