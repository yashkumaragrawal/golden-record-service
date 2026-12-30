package com.helio.goldenrecord.api;

import com.helio.goldenrecord.config.ApiException;
import com.helio.goldenrecord.config.Caller;
import com.helio.goldenrecord.ingest.IngestService;
import com.helio.goldenrecord.merge.GoldenMerger;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Append-only outreach log. There is no free-text field, because notes would collect health details. */
@RestController
@RequestMapping("/v1/members/{goldenId}/outcomes")
public class OutcomeController {
    private static final Set<String> OUTCOMES =
            Set.of("reached", "voicemail", "no_answer", "wrong_number", "opted_out");

    public record OutcomeRequest(String outcome, Instant occurredAt) {}

    private record Logged(UUID outcomeId, UUID goldenId, String outcome, Instant occurredAt,
                          boolean contactedWhileDnc) {}

    private final JdbcClient db;
    private final GoldenMerger merger;
    private final Clock clock;

    public OutcomeController(JdbcClient db, GoldenMerger merger, Clock clock) {
        this.db = db;
        this.merger = merger;
        this.clock = clock;
    }

    @PostMapping
    @Transactional
    public ResponseEntity<Map<String, Object>> log(Caller caller, @PathVariable UUID goldenId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody OutcomeRequest req) {
        if (key.isBlank() || key.length() > 100) throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY");
        if (req.outcome() == null || !OUTCOMES.contains(req.outcome())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "UNKNOWN_OUTCOME");
        }
        // Microseconds is what PostgreSQL keeps, so a retry compares equal to the stored value.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant at = req.occurredAt() == null ? now : req.occurredAt().truncatedTo(ChronoUnit.MICROS);
        if (at.isAfter(now.plus(Duration.ofMinutes(5)))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "OCCURRED_AT_IN_FUTURE");
        }
        String tenant = caller.tenant();
        IngestService.lockTenant(db, tenant);   // so a merge cannot move this member half way through
        UUID id = MemberController.canonicalId(db, tenant, goldenId);

        Logged earlier = db.sql("""
                SELECT outcome_id, golden_id, outcome, occurred_at, contacted_while_dnc FROM outcome_log
                WHERE tenant_id = ? AND idempotency_key = ?""").params(tenant, key)
                .query((rs, i) -> new Logged((UUID) rs.getObject(1), (UUID) rs.getObject(2), rs.getString(3),
                        rs.getTimestamp(4).toInstant(), rs.getBoolean(5))).optional().orElse(null);
        if (earlier != null) {
            boolean same = earlier.goldenId().equals(id) && earlier.outcome().equals(req.outcome())
                    && (req.occurredAt() == null || earlier.occurredAt().equals(at));
            if (!same) throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED");
            return ResponseEntity.ok(view(earlier));
        }

        boolean dnc = db.sql("SELECT do_not_contact FROM golden_member WHERE tenant_id = ? AND golden_id = ?")
                .params(tenant, id).query(Boolean.class).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND"));
        // A call to a blocked member is still recorded: hiding it would hide the compliance problem.
        Logged entry = new Logged(UUID.randomUUID(), id, req.outcome(), at, dnc);
        db.sql("""
                INSERT INTO outcome_log (tenant_id, outcome_id, golden_id, idempotency_key, outcome, occurred_at,
                    contacted_while_dnc) VALUES (?, ?, ?, ?, ?, ?, ?)""")
                .params(tenant, entry.outcomeId(), id, key, entry.outcome(), Timestamp.from(at), dnc).update();
        merger.recompute(tenant, List.of(id));
        return ResponseEntity.status(HttpStatus.CREATED).body(view(entry));
    }

    @GetMapping
    Map<String, Object> list(Caller caller, @PathVariable UUID goldenId) {
        UUID id = MemberController.canonicalId(db, caller.tenant(), goldenId);
        return Map.of("data", db.sql("""
                SELECT outcome_id, outcome, occurred_at, contacted_while_dnc, logged_at FROM outcome_log
                WHERE tenant_id = ? AND golden_id = ? ORDER BY occurred_at DESC, outcome_id LIMIT 200""")
                .params(caller.tenant(), id).query().listOfRows());
    }

    private static Map<String, Object> view(Logged l) {
        var v = new LinkedHashMap<String, Object>();
        v.put("outcome_id", l.outcomeId());
        v.put("golden_id", l.goldenId());
        v.put("outcome", l.outcome());
        v.put("occurred_at", l.occurredAt());
        v.put("contacted_while_dnc", l.contactedWhileDnc());
        return v;
    }
}
