package com.helio.goldenrecord.match;

import com.helio.goldenrecord.match.NameMatcher.Result;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Links a source record to a golden record.
 *
 * Auto-merge needs all of: surname, birth year, a valid equal phone, a compatible first name and no
 * conflicting sex. Near misses stay separate and go to match_review. Links are never broken
 * automatically, so a member who changes phone number keeps their golden id.
 */
@Component
public class IdentityResolver {
    private record Candidate(UUID goldenId, String firstName, String sex, String phone) {}

    private enum Verdict { MERGE, REVIEW, NONE }

    private record Decision(Verdict verdict, String rule) {}

    private static final Decision NONE = new Decision(Verdict.NONE, "");
    private static final String MATCH_RULE = "SURNAME+BIRTH_YEAR+PHONE+FIRST_NAME";

    private final JdbcClient db;
    private final NameMatcher names;

    public IdentityResolver(JdbcClient db, NameMatcher names) {
        this.db = db;
        this.names = names;
    }

    /** A new record starts as its own golden; resolve() then merges it if it matches someone. */
    public UUID createGolden(String tenant) {
        UUID id = UUID.randomUUID();   // random, so the id itself reveals nothing about the member
        db.sql("INSERT INTO golden_member (tenant_id, golden_id) VALUES (?, ?)").params(tenant, id).update();
        return id;
    }

    /** Compares one stored record with its surname + birth year block. Returns every golden id touched. */
    public Set<UUID> resolve(String tenant, String source, String mbrId, UUID own, String firstName,
                             String lastNameKey, int birthYear, String sex, String phone) {
        Set<UUID> touched = new TreeSet<>(Set.of(own));
        var others = db.sql("""
                SELECT golden_id, first_name, sex, phone FROM source_member
                WHERE tenant_id = ? AND last_name_key = ? AND birth_year = ? AND golden_id <> ?""")
                .params(tenant, lastNameKey, birthYear, own)
                .query(Candidate.class).list().stream()
                .collect(Collectors.groupingBy(Candidate::goldenId));

        var mergeable = new TreeSet<UUID>();
        for (var e : others.entrySet()) {
            Decision d = decide(new Candidate(own, firstName, sex, phone), e.getValue());
            if (d.verdict() == Verdict.MERGE) mergeable.add(e.getKey());
            if (d.verdict() == Verdict.REVIEW) {
                review(tenant, own, e.getKey(), d.rule());
                touched.add(e.getKey());
            }
        }
        if (mergeable.size() == 1) {
            UUID other = mergeable.first();
            UUID survivor = mergeGoldens(tenant, own, other);
            touched.remove(own);
            touched.add(survivor);
            audit(tenant, survivor, source, mbrId, "MERGED", MATCH_RULE);
        } else {
            // Matching two different people at once means the evidence is not good enough.
            for (UUID other : mergeable) {
                review(tenant, own, other, "MATCHES_SEVERAL");
                touched.add(other);
            }
        }
        return touched;
    }

    private Decision decide(Candidate r, List<Candidate> group) {
        boolean anyDifferent = false;
        boolean anyDoubt = false;
        boolean sexConflict = false;
        boolean samePhone = false;
        boolean phoneUnknown = r.phone() == null;
        for (Candidate g : group) {
            Result name = names.compare(r.firstName(), g.firstName());
            anyDifferent |= name == Result.DIFFERENT;
            anyDoubt |= name == Result.DOUBTFUL;
            sexConflict |= r.sex() != null && g.sex() != null && !r.sex().equalsIgnoreCase(g.sex());
            samePhone |= r.phone() != null && Objects.equals(r.phone(), g.phone());
            phoneUnknown |= g.phone() == null;
        }
        if (anyDifferent) return NONE;   // must be compatible with every linked record, not just one
        if (samePhone) {
            if (anyDoubt) return new Decision(Verdict.REVIEW, "FIRST_NAME_DOUBTFUL");
            if (sexConflict) return new Decision(Verdict.REVIEW, "SEX_CONFLICT");
            return new Decision(Verdict.MERGE, MATCH_RULE);
        }
        if (anyDoubt) return NONE;       // weak name and no phone match: noise, keep the queue small
        return new Decision(Verdict.REVIEW, phoneUnknown ? "PHONE_UNVERIFIED" : "PHONE_DIFFERS");
    }

    /** The older golden id survives and the other becomes an alias. Outcomes move with it. */
    private UUID mergeGoldens(String tenant, UUID a, UUID b) {
        UUID survivor = db.sql("""
                SELECT golden_id FROM golden_member WHERE tenant_id = ? AND golden_id IN (?, ?)
                ORDER BY created_at, golden_id LIMIT 1""").params(tenant, a, b).query(UUID.class).single();
        UUID loser = survivor.equals(a) ? b : a;
        for (String table : List.of("source_member", "outcome_log", "golden_alias", "merge_audit")) {
            db.sql("UPDATE " + table + " SET golden_id = ? WHERE tenant_id = ? AND golden_id = ?")
                    .params(survivor, tenant, loser).update();
        }
        // Keep the loser's open reviews, pointed at the survivor.
        db.sql("""
                INSERT INTO match_review (tenant_id, golden_a, golden_b, reason)
                SELECT tenant_id, least(o, :s), greatest(o, :s), reason FROM (
                    SELECT tenant_id, reason, CASE WHEN golden_a = :l THEN golden_b ELSE golden_a END AS o
                    FROM match_review WHERE tenant_id = :t AND :l IN (golden_a, golden_b)) r
                WHERE o <> :s ON CONFLICT DO NOTHING""")
                .param("s", survivor).param("l", loser).param("t", tenant).update();
        db.sql("DELETE FROM golden_member WHERE tenant_id = ? AND golden_id = ?").params(tenant, loser).update();
        db.sql("INSERT INTO golden_alias (tenant_id, old_id, golden_id) VALUES (?, ?, ?)")
                .params(tenant, loser, survivor).update();
        return survivor;
    }

    private void review(String tenant, UUID a, UUID b, String reason) {
        db.sql("""
                INSERT INTO match_review (tenant_id, golden_a, golden_b, reason)
                VALUES (:t, least(:a, :b), greatest(:a, :b), :r) ON CONFLICT DO NOTHING""")
                .param("t", tenant).param("a", a).param("b", b).param("r", reason).update();
    }

    public void audit(String tenant, UUID golden, String source, String mbrId, String action, String rule) {
        db.sql("""
                INSERT INTO merge_audit (tenant_id, golden_id, source_system, mbr_id, action, rule)
                VALUES (?, ?, ?, ?, ?, ?)""").params(tenant, golden, source, mbrId, action, rule).update();
    }
}
