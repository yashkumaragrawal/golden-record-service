package com.helio.goldenrecord.match;

import com.helio.goldenrecord.match.NameMatcher.Result;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.TreeSet;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * A matching key is not proof of the same person. When the other feed version uses a key we hold for
 * someone with a different surname, birth year or first name, the record is held instead of applied.
 */
@Component
public class IdentityGuard {
    public record Signals(boolean optOutSeen, boolean deceasedSeen) {}

    private record Known(String firstName, String lastNameKey, int birthYear) {}

    private final JdbcClient db;
    private final NameMatcher names;

    public IdentityGuard(JdbcClient db, NameMatcher names) {
        this.db = db;
        this.names = names;
    }

    /**
     * Names of the identity fields that disagree with what we hold; empty when it is the same person.
     * A v1 record is not compared with v1, so corrections inside that feed work as they always did.
     */
    public List<String> differences(String tenant, String source, int version, String mbrId, String firstName,
                                    String lastName, int birthYear) {
        var out = new TreeSet<String>();
        db.sql("""
                SELECT first_name, last_name_key, birth_year FROM source_member
                WHERE tenant_id = ? AND source_system = ? AND mbr_id = ? AND (? = 2 OR schema_version = 2)""")
                .params(tenant, source, mbrId, version).query(Known.class).list().forEach(k -> {
                    if (!k.lastNameKey().equals(Normalizer.key(lastName))) out.add("last_name");
                    if (k.birthYear() != birthYear) out.add("birth_year");
                    if (names.compare(k.firstName(), firstName) == Result.DIFFERENT) out.add("first_name");
                });
        return List.copyOf(out);
    }

    /** Keeps the newest held record per key and version. Do-not-contact signals only ever add up. */
    public void hold(String tenant, String source, int version, String mbrId, List<String> differs,
                     Instant effectiveAt, boolean optOut, boolean deceased, String raw) {
        db.sql("""
                INSERT INTO identity_hold AS h (tenant_id, source_system, mbr_id, schema_version, differs,
                    effective_at, opt_out_seen, deceased_seen, raw)
                VALUES (:t, :src, :mbr, :ver, :differs, :at, :optOut, :deceased, :raw::jsonb)
                ON CONFLICT (tenant_id, source_system, mbr_id, schema_version) DO UPDATE SET
                    differs = CASE WHEN excluded.effective_at >= h.effective_at THEN excluded.differs ELSE h.differs END,
                    raw = CASE WHEN excluded.effective_at >= h.effective_at THEN excluded.raw ELSE h.raw END,
                    effective_at = greatest(excluded.effective_at, h.effective_at),
                    opt_out_seen = h.opt_out_seen OR excluded.opt_out_seen,
                    deceased_seen = h.deceased_seen OR excluded.deceased_seen""")
                .param("t", tenant).param("src", source).param("mbr", mbrId).param("ver", version)
                .param("differs", differs.toArray(String[]::new)).param("at", Timestamp.from(effectiveAt))
                .param("optOut", optOut).param("deceased", deceased).param("raw", raw).update();
    }

    /** Ends a hold when the same feed later sends a record that does match. Null when nothing was held. */
    public Signals release(String tenant, String source, int version, String mbrId, Instant effectiveAt) {
        return db.sql("""
                DELETE FROM identity_hold WHERE tenant_id = ? AND source_system = ? AND mbr_id = ?
                    AND schema_version = ? AND effective_at <= ? RETURNING opt_out_seen, deceased_seen""")
                .params(tenant, source, mbrId, version, Timestamp.from(effectiveAt))
                .query(Signals.class).optional().orElse(null);
    }
}
