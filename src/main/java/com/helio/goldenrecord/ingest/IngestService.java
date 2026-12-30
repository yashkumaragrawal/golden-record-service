package com.helio.goldenrecord.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.helio.goldenrecord.match.IdentityResolver;
import com.helio.goldenrecord.match.Normalizer;
import com.helio.goldenrecord.match.Normalizer.Consent;
import com.helio.goldenrecord.merge.GoldenMerger;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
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
        public int rejected;
    }

    private record Existing(UUID goldenId, LocalDate snapshotDate, String contentHash,
                            boolean optOutSeen, boolean deceasedSeen) {}

    private final JdbcClient db;
    private final ExportMapperV1 mapper;
    private final IdentityResolver resolver;
    private final GoldenMerger merger;

    public IngestService(JdbcClient db, ExportMapperV1 mapper, IdentityResolver resolver, GoldenMerger merger) {
        this.db = db;
        this.mapper = mapper;
        this.resolver = resolver;
        this.merger = merger;
    }

    @Transactional
    public Summary ingestMembers(String tenant, String source, JsonNode page) {
        LocalDate snapshot = ExportMapperV1.date(page, "snapshot_date");
        JsonNode records = records(page);
        lockTenant(db, tenant);
        Summary sum = new Summary();
        Set<UUID> touched = new LinkedHashSet<>();
        for (JsonNode n : records) {
            sum.received++;
            try {
                upsertMember(tenant, source, mapper.member(n, snapshot), n, sum, touched);
            } catch (BadRecordException e) {
                deadLetter(tenant, "member", source, e.getMessage(), n);
                sum.rejected++;
            }
        }
        merger.recompute(tenant, touched);
        recordRun(tenant, "members", source, snapshot, page, sum);
        return sum;
    }

    @Transactional
    public Summary ingestClaims(String tenant, String source, JsonNode page) {
        JsonNode records = records(page);
        lockTenant(db, tenant);
        Summary sum = new Summary();
        Set<UUID> touched = new LinkedHashSet<>();
        for (JsonNode n : records) {
            sum.received++;
            try {
                upsertClaim(tenant, source, mapper.claim(n), sum, touched);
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
        Existing old = db.sql("""
                SELECT golden_id, snapshot_date, content_hash, opt_out_seen, deceased_seen FROM source_member
                WHERE tenant_id = ? AND source_system = ? AND mbr_id = ?""")
                .params(tenant, source, m.mbrId()).query(Existing.class).optional().orElse(null);
        String hash = m.contentHash();
        boolean optOut = m.consent() == Consent.OPTED_OUT;

        if (old != null && m.snapshotDate().isBefore(old.snapshotDate())) {
            sum.stale++;
            // Older data must not overwrite newer fields, but a do-not-contact signal still counts.
            if ((optOut && !old.optOutSeen()) || (m.deceased() && !old.deceasedSeen())) {
                db.sql("""
                        UPDATE source_member SET opt_out_seen = opt_out_seen OR ?, deceased_seen = deceased_seen OR ?,
                            updated_at = now()
                        WHERE tenant_id = ? AND source_system = ? AND mbr_id = ?""")
                        .params(optOut, m.deceased(), tenant, source, m.mbrId()).update();
                touched.add(old.goldenId());
            }
            return;
        }
        if (old != null && old.snapshotDate().equals(m.snapshotDate()) && old.contentHash().equals(hash)) {
            sum.unchanged++;
            return;
        }

        UUID golden = old == null ? resolver.createGolden(tenant) : old.goldenId();
        String nameKey = Normalizer.key(m.lastName());
        db.sql("""
                INSERT INTO source_member (tenant_id, source_system, mbr_id, golden_id, snapshot_date, first_name,
                    last_name, last_name_key, sex, birth_year, preferred_language, phone, phone_status, care_manager,
                    risk_level, open_gaps, last_contact_at, last_contact_outcome, consent, opt_out_seen,
                    deceased_seen, quality_flags, raw, content_hash)
                VALUES (:t, :src, :mbr, :golden, :snap, :first, :last, :lastKey, :sex, :born, :lang, :phone,
                    :phoneStatus, :cm, :risk, :gaps, :contactAt, :contactOutcome, :consent, :optOut, :deceased,
                    :flags, :raw::jsonb, :hash)
                ON CONFLICT (tenant_id, source_system, mbr_id) DO UPDATE SET
                    snapshot_date = excluded.snapshot_date, first_name = excluded.first_name,
                    last_name = excluded.last_name, last_name_key = excluded.last_name_key, sex = excluded.sex,
                    birth_year = excluded.birth_year, preferred_language = excluded.preferred_language,
                    phone = excluded.phone, phone_status = excluded.phone_status,
                    care_manager = excluded.care_manager, risk_level = excluded.risk_level,
                    open_gaps = excluded.open_gaps, last_contact_at = excluded.last_contact_at,
                    last_contact_outcome = excluded.last_contact_outcome, consent = excluded.consent,
                    opt_out_seen = source_member.opt_out_seen OR excluded.opt_out_seen,
                    deceased_seen = source_member.deceased_seen OR excluded.deceased_seen,
                    quality_flags = excluded.quality_flags, raw = excluded.raw,
                    content_hash = excluded.content_hash, updated_at = now()""")
                .param("t", tenant).param("src", source).param("mbr", m.mbrId()).param("golden", golden)
                .param("snap", m.snapshotDate()).param("first", m.firstName()).param("last", m.lastName())
                .param("lastKey", nameKey).param("sex", m.sex()).param("born", m.birthYear())
                .param("lang", m.preferredLanguage()).param("phone", m.phone().digits())
                .param("phoneStatus", m.phone().status()).param("cm", m.careManager()).param("risk", m.riskLevel())
                .param("gaps", GoldenMerger.array(m.openGaps()))
                .param("contactAt", m.lastContactAt() == null ? null : Timestamp.from(m.lastContactAt()))
                .param("contactOutcome", m.lastContactOutcome()).param("consent", m.consent().name())
                .param("optOut", optOut).param("deceased", m.deceased())
                .param("flags", GoldenMerger.array(m.qualityFlags()))
                .param("raw", withoutNul(raw)).param("hash", hash).update();
        if (old == null) {
            sum.created++;
            resolver.audit(tenant, golden, source, m.mbrId(), "CREATED", "NEW_SOURCE_RECORD");
        } else {
            sum.updated++;
        }
        touched.addAll(resolver.resolve(tenant, source, m.mbrId(), golden, m.firstName(), nameKey, m.birthYear(),
                m.sex(), m.phone().digits()));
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
        db.sql("SELECT golden_id FROM source_member WHERE tenant_id = ? AND source_system = ? AND mbr_id = ?")
                .params(tenant, source, c.mbrId()).query(UUID.class).optional().ifPresent(touched::add);
    }

    private static JsonNode records(JsonNode page) {
        JsonNode data = page.path("data");
        if (!data.isArray()) throw new BadRecordException("MISSING_DATA_ARRAY");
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
                    received, created, updated, unchanged, stale, rejected)
                VALUES (:t, :run, :kind, :src, :snap, :page, :total, :rec, :cre, :upd, :unc, :sta, :rej)""")
                .param("t", tenant).param("run", s.runId).param("kind", kind).param("src", source)
                .param("snap", snapshot).param("page", page.path("page").isInt() ? page.path("page").intValue() : null)
                .param("total", page.path("total_pages").isInt() ? page.path("total_pages").intValue() : null)
                .param("rec", s.received).param("cre", s.created).param("upd", s.updated)
                .param("unc", s.unchanged).param("sta", s.stale).param("rej", s.rejected).update();
        log.atInfo().addKeyValue("event", "ingest_completed").addKeyValue("run_id", s.runId)
                .addKeyValue("tenant", tenant).addKeyValue("kind", kind).addKeyValue("received", s.received)
                .addKeyValue("created", s.created).addKeyValue("updated", s.updated)
                .addKeyValue("unchanged", s.unchanged).addKeyValue("stale", s.stale)
                .addKeyValue("rejected", s.rejected).log("ingest completed");
    }
}
