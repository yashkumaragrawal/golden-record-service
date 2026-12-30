package com.helio.goldenrecord.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.helio.goldenrecord.match.IdentityGuard;
import com.helio.goldenrecord.match.IdentityResolver;
import com.helio.goldenrecord.match.Normalizer;
import com.helio.goldenrecord.match.Normalizer.Consent;
import com.helio.goldenrecord.merge.GoldenMerger;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ingests one export page in one transaction, so a failure leaves nothing half applied and the
 * caller can simply send the page again.
 */
@Service
public class IngestService {
    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    private static final int MAX_RECORDS = 1000;

    /** What happened to each record. Replaying a page yields only "unchanged" (and the same rejects). */
    public static final class Summary {
        public UUID runId = UUID.randomUUID();
        public int received;
        public int created;
        public int updated;
        public int unchanged;
        public int stale;
        public int held;
        public int rejected;
    }

    private record Existing(Instant effectiveAt, String contentHash, boolean optOutSeen, boolean deceasedSeen,
                            String gaps) {}

    private final JdbcClient db;
    private final ExportMapperV1 v1;
    private final ExportMapperV2 v2;
    private final IdentityGuard guard;
    private final IdentityResolver resolver;
    private final GoldenMerger merger;

    public IngestService(JdbcClient db, ExportMapperV1 v1, ExportMapperV2 v2, IdentityGuard guard,
                         IdentityResolver resolver, GoldenMerger merger) {
        this.db = db;
        this.v1 = v1;
        this.v2 = v2;
        this.guard = guard;
        this.resolver = resolver;
        this.merger = merger;
    }

    /** Accepts v1 and v2 pages side by side. v2 pages name their schema; v1 pages never did. */
    @Transactional
    public Summary ingestMembers(String tenant, String source, JsonNode page) {
        String schema = JsonFields.text(page, "schema");
        if (schema == null || schema.equals("v1")) {
            LocalDate snapshot = JsonFields.date(page, "snapshot_date");
            return ingestMembers(tenant, source, page, "members", snapshot, records(page, "data"),
                    n -> v1.member(n, snapshot));
        }
        if (schema.equals("v2")) {
            return ingestMembers(tenant, source, page, "members-v2", null, records(page, "records"), v2::member);
        }
        throw new BadRecordException("UNSUPPORTED_SCHEMA");
    }

    private Summary ingestMembers(String tenant, String source, JsonNode page, String kind, LocalDate snapshot,
                                  JsonNode records, Function<JsonNode, SourceMember> mapper) {
        lockTenant(db, tenant);
        Summary sum = new Summary();
        Set<UUID> touched = new LinkedHashSet<>();
        for (JsonNode n : records) {
            sum.received++;
            try {
                upsertMember(tenant, source, mapper.apply(n), n, sum, touched);
            } catch (BadRecordException e) {
                deadLetter(tenant, "member", source, e.getMessage(), n);
                sum.rejected++;
            }
        }
        merger.recompute(tenant, touched);
        recordRun(tenant, kind, source, snapshot, page, sum);
        return sum;
    }

    @Transactional
    public Summary ingestClaims(String tenant, String source, JsonNode page) {
        JsonNode records = records(page, "data");
        lockTenant(db, tenant);
        Summary sum = new Summary();
        Set<UUID> touched = new LinkedHashSet<>();
        for (JsonNode n : records) {
            sum.received++;
            try {
                upsertClaim(tenant, source, v1.claim(n), sum, touched);
            } catch (BadRecordException e) {
                deadLetter(tenant, "claim", source, e.getMessage(), n);
                sum.rejected++;
            }
        }
        merger.recompute(tenant, touched);
        recordRun(tenant, "claims", source, null, page, sum);
        return sum;
    }

    private void upsertMember(String tenant, String source, SourceMember m, JsonNode raw, Summary sum,
                              Set<UUID> touched) {
        // Both feed versions of a key belong to the same golden record.
        UUID known = db.sql("""
                SELECT DISTINCT golden_id FROM source_member
                WHERE tenant_id = ? AND source_system = ? AND mbr_id = ?""")
                .params(tenant, source, m.mbrId()).query(UUID.class).optional().orElse(null);
        boolean optOut = m.consent() == Consent.OPTED_OUT;

        List<String> differs = known == null ? List.of() : guard.differences(tenant, source, m.schemaVersion(),
                m.mbrId(), m.firstName(), m.lastName(), m.birthYear());
        if (!differs.isEmpty()) {
            guard.hold(tenant, source, m.schemaVersion(), m.mbrId(), differs, m.effectiveAt(), optOut, m.deceased(),
                    withoutNul(raw));
            sum.held++;
            touched.add(known);
            return;
        }
        if (known != null) {
            // A corrected record ends the hold, but a do-not-contact signal seen meanwhile is kept.
            IdentityGuard.Signals kept =
                    guard.release(tenant, source, m.schemaVersion(), m.mbrId(), m.effectiveAt());
            if (kept != null) {
                markDoNotContact(tenant, source, m.mbrId(), kept.optOutSeen(), kept.deceasedSeen());
                touched.add(known);
            }
        }

        Existing old = db.sql("""
                SELECT effective_at, content_hash, opt_out_seen, deceased_seen, gaps::text AS gaps FROM source_member
                WHERE tenant_id = ? AND source_system = ? AND mbr_id = ? AND schema_version = ?""")
                .params(tenant, source, m.mbrId(), m.schemaVersion())
                .query((rs, i) -> new Existing(rs.getTimestamp(1).toInstant(), rs.getString(2), rs.getBoolean(3),
                        rs.getBoolean(4), rs.getString(5))).optional().orElse(null);
        String hash = m.contentHash();

        if (old != null && m.effectiveAt().isBefore(old.effectiveAt())) {
            sum.stale++;
            // Older data must not overwrite newer fields, but a do-not-contact signal still counts.
            if ((optOut && !old.optOutSeen()) || (m.deceased() && !old.deceasedSeen())) {
                markDoNotContact(tenant, source, m.mbrId(), optOut, m.deceased());
                touched.add(known);
            }
            return;
        }
        if (old != null && old.effectiveAt().equals(m.effectiveAt()) && old.contentHash().equals(hash)) {
            sum.unchanged++;
            return;
        }

        UUID golden = known == null ? resolver.createGolden(tenant) : known;
        String nameKey = Normalizer.key(m.lastName());
        db.sql("""
                INSERT INTO source_member (tenant_id, source_system, mbr_id, schema_version, golden_id, snapshot_date,
                    effective_at, first_name,
                    last_name, last_name_key, sex, birth_year, preferred_language, phone, phone_status, care_manager,
                    risk_level, gaps, last_contact_at, last_contact_outcome, consent, opt_out_seen,
                    deceased_seen, quality_flags, raw, content_hash)
                VALUES (:t, :src, :mbr, :ver, :golden, :snap, :effective, :first, :last, :lastKey, :sex, :born, :lang, :phone,
                    :phoneStatus, :cm, :risk, :gaps::jsonb, :contactAt, :contactOutcome, :consent, :optOut, :deceased,
                    :flags, :raw::jsonb, :hash)
                ON CONFLICT (tenant_id, source_system, mbr_id, schema_version) DO UPDATE SET
                    snapshot_date = excluded.snapshot_date, effective_at = excluded.effective_at,
                    first_name = excluded.first_name,
                    last_name = excluded.last_name, last_name_key = excluded.last_name_key, sex = excluded.sex,
                    birth_year = excluded.birth_year, preferred_language = excluded.preferred_language,
                    phone = excluded.phone, phone_status = excluded.phone_status,
                    care_manager = excluded.care_manager, risk_level = excluded.risk_level,
                    gaps = excluded.gaps, last_contact_at = excluded.last_contact_at,
                    last_contact_outcome = excluded.last_contact_outcome, consent = excluded.consent,
                    opt_out_seen = source_member.opt_out_seen OR excluded.opt_out_seen,
                    deceased_seen = source_member.deceased_seen OR excluded.deceased_seen,
                    quality_flags = excluded.quality_flags, raw = excluded.raw,
                    content_hash = excluded.content_hash, updated_at = now()""")
                .param("t", tenant).param("src", source).param("mbr", m.mbrId()).param("golden", golden)
                .param("ver", m.schemaVersion())
                .param("snap", m.effectiveAt().atZone(ZoneOffset.UTC).toLocalDate())
                .param("effective", Timestamp.from(m.effectiveAt())).param("first", m.firstName()).param("last", m.lastName())
                .param("lastKey", nameKey).param("sex", m.sex()).param("born", m.birthYear())
                .param("lang", m.preferredLanguage()).param("phone", m.phone().digits())
                .param("phoneStatus", m.phone().status()).param("cm", m.careManager()).param("risk", m.riskLevel())
                .param("gaps", merger.gapsJson(m.openGaps(), m.closedGaps(), m.effectiveAt(),
                        // v1 always lists every open gap. v2 may leave a measure out, so keep what it said before.
                        old != null && m.schemaVersion() == 2 ? old.gaps() : null))
                .param("contactAt", m.lastContactAt() == null ? null : Timestamp.from(m.lastContactAt()))
                .param("contactOutcome", m.lastContactOutcome()).param("consent", m.consent().name())
                .param("optOut", optOut).param("deceased", m.deceased())
                .param("flags", GoldenMerger.array(m.qualityFlags()))
                .param("raw", withoutNul(raw)).param("hash", hash).update();
        if (old == null) {
            sum.created++;
            resolver.audit(tenant, golden, source, m.mbrId(), "CREATED", "NEW_SOURCE_RECORD_V" + m.schemaVersion());
        } else {
            sum.updated++;
        }
        touched.addAll(resolver.resolve(tenant, source, m.mbrId(), golden, m.firstName(), nameKey, m.birthYear(),
                m.sex(), m.phone().digits()));
    }

    /** Sticky, and applied to every feed version of the key. */
    private void markDoNotContact(String tenant, String source, String mbrId, boolean optOut, boolean deceased) {
        db.sql("""
                UPDATE source_member SET opt_out_seen = opt_out_seen OR ?, deceased_seen = deceased_seen OR ?,
                    updated_at = now()
                WHERE tenant_id = ? AND source_system = ? AND mbr_id = ?""")
                .params(optOut, deceased, tenant, source, mbrId).update();
    }

    private void upsertClaim(String tenant, String source, ExportMapperV1.Claim c, Summary sum, Set<UUID> touched) {
        // xmax = 0 only for a fresh insert. No row comes back when the claim was already known.
        Boolean inserted = db.sql("""
                INSERT INTO claim (tenant_id, source_system, mbr_id, code, service_date, received_date, note)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, source_system, mbr_id, code, service_date) DO UPDATE
                    SET received_date = excluded.received_date, note = excluded.note
                    WHERE (excluded.received_date, excluded.note) > (claim.received_date, claim.note)
                RETURNING xmax = 0""")
                .params(tenant, source, c.mbrId(), c.code(), c.serviceDate(), c.receivedDate(), c.note())
                .query(Boolean.class).optional().orElse(null);
        if (inserted == null) {
            sum.unchanged++;
            return;
        }
        if (inserted) sum.created++;
        else sum.updated++;
        // An unknown member is fine: the claim waits here and is applied when the member arrives.
        db.sql("SELECT DISTINCT golden_id FROM source_member WHERE tenant_id = ? AND source_system = ? AND mbr_id = ?")
                .params(tenant, source, c.mbrId()).query(UUID.class).optional().ifPresent(touched::add);
    }

    private static JsonNode records(JsonNode page, String field) {
        JsonNode data = page.path(field);
        if (!data.isArray()) throw new BadRecordException("MISSING_" + field.toUpperCase(Locale.ROOT) + "_ARRAY");
        if (data.size() > MAX_RECORDS) throw new BadRecordException("PAGE_TOO_LARGE");
        return data;
    }

    /** Writes for one tenant run one at a time, so two pages cannot create the same person twice. */
    public static void lockTenant(JdbcClient db, String tenant) {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))").param(tenant)
                .query((rs, i) -> 0).list();
    }

    private static String withoutNul(JsonNode n) {
        return n.toString().replace("\\u0000", "");
    }

    private void deadLetter(String tenant, String kind, String source, String reason, JsonNode n) {
        String payload = withoutNul(n);
        db.sql("""
                INSERT INTO dead_letter (tenant_id, id, kind, source_system, reason, payload_hash, payload)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb) ON CONFLICT DO NOTHING""")
                .params(tenant, UUID.randomUUID(), kind, source, reason, Hashes.sha256(payload), payload).update();
    }

    private void recordRun(String tenant, String kind, String source, LocalDate snapshot, JsonNode page, Summary s) {
        db.sql("""
                INSERT INTO ingest_run (tenant_id, run_id, kind, source_system, snapshot_date, page, total_pages,
                    received, created, updated, unchanged, stale, held, rejected)
                VALUES (:t, :run, :kind, :src, :snap, :page, :total, :rec, :cre, :upd, :unc, :sta, :held, :rej)""")
                .param("t", tenant).param("run", s.runId).param("kind", kind).param("src", source)
                .param("snap", snapshot).param("page", page.path("page").isInt() ? page.path("page").intValue() : null)
                .param("total", page.path("total_pages").isInt() ? page.path("total_pages").intValue() : null)
                .param("rec", s.received).param("cre", s.created).param("upd", s.updated)
                .param("unc", s.unchanged).param("sta", s.stale).param("held", s.held).param("rej", s.rejected).update();
        log.atInfo().addKeyValue("event", "ingest_completed").addKeyValue("run_id", s.runId)
                .addKeyValue("tenant", tenant).addKeyValue("kind", kind).addKeyValue("received", s.received)
                .addKeyValue("created", s.created).addKeyValue("updated", s.updated)
                .addKeyValue("unchanged", s.unchanged).addKeyValue("stale", s.stale).addKeyValue("held", s.held)
                .addKeyValue("rejected", s.rejected).log("ingest completed");
    }
}
