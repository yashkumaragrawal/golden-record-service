package com.helio.goldenrecord;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** End-to-end tests over HTTP against a real PostgreSQL. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class ServiceTest {
    private static final String ADMIN = "plan-a-admin-key-000";
    private static final String AGENT = "plan-a-agent-key-000";
    private static final String OTHER = "plan-b-admin-key-000";

    private static EmbeddedPostgres pg;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) throws Exception {
        pg = EmbeddedPostgres.start();
        r.add("spring.datasource.url", () -> pg.getJdbcUrl("postgres", "postgres") + "&logServerErrorDetail=false");
        r.add("spring.datasource.username", () -> "postgres");
        r.add("spring.datasource.password", () -> "postgres");
        r.add("app.public-status-tenant", () -> "plan-a");
        r.add("app.api-keys", () -> "plan-a:ADMIN:" + ADMIN + ",plan-a:AGENT:" + AGENT + ",plan-b:ADMIN:" + OTHER);
    }

    @Autowired TestRestTemplate http;
    @Autowired JdbcClient db;
    @Autowired ObjectMapper json;

    @BeforeEach
    void clean() {
        db.sql("TRUNCATE golden_member, golden_alias, source_member, claim, outcome_log, match_review, merge_audit,"
                + " dead_letter, ingest_run, identity_hold, feed_setting CASCADE").update();
    }

    // ---- idempotency ----

    @Test
    void ingestingTheSameFilesAgainChangesNothing() throws Exception {
        ingestAllFiles(ADMIN);
        JsonNode counts = status(ADMIN);
        String records = goldenSnapshot();

        assertThat(counts.path("source_records").asInt()).isEqualTo(115);
        assertThat(counts.path("golden_members").asInt()).isEqualTo(112);
        assertThat(counts.path("do_not_contact").asInt()).isEqualTo(33);
        assertThat(counts.path("on_worklist").asInt()).isEqualTo(79);
        assertThat(counts.path("open_gaps").asInt()).isEqualTo(143);
        assertThat(counts.path("gaps_closed_by_claims").asInt()).isEqualTo(4);
        assertThat(counts.path("claims").asInt()).isEqualTo(8);

        for (JsonNode run : ingestAllFiles(ADMIN)) {
            assertThat(run.path("unchanged").asInt()).isEqualTo(run.path("received").asInt());
            assertThat(run.path("created").asInt() + run.path("updated").asInt()).isZero();
        }
        assertThat(status(ADMIN)).isEqualTo(counts);
        assertThat(goldenSnapshot()).isEqualTo(records);
        assertThat(db.sql("SELECT count(*) FROM merge_audit WHERE action = 'MERGED'").query(Integer.class).single())
                .isEqualTo(3);
    }

    @Test
    void fileOrderDoesNotMatter() throws Exception {
        ingestAllFiles(ADMIN);
        String inOrder = mergedContent();
        clean();
        post(ADMIN, "/v1/ingest/claims", file("recent_claims.json"));   // claims before their members
        assertThat(status(ADMIN).path("claims_waiting_for_member").asInt()).isEqualTo(8);
        for (int p : new int[] {3, 1, 2}) post(ADMIN, "/v1/ingest/members", file("members_page_" + p + ".json"));
        assertThat(mergedContent()).isEqualTo(inOrder);
    }

    @Test
    void concurrentIngestOfTheSamePageCreatesEachMemberOnce() throws Exception {
        String page = file("members_page_1.json");
        var calls = new ArrayList<CompletableFuture<ResponseEntity<JsonNode>>>();
        for (int i = 0; i < 4; i++) {
            calls.add(CompletableFuture.supplyAsync(() -> post(ADMIN, "/v1/ingest/members", page)));
        }
        for (var c : calls) assertThat(c.get().getStatusCode().value()).isEqualTo(200);
        assertThat(status(ADMIN).path("golden_members").asInt()).isEqualTo(50);
    }

    // ---- merging ----

    @Test
    void mergesNicknamePairAndFlagsTheCareManagerConflict() throws Exception {
        ingestAllFiles(ADMIN);
        JsonNode william = lookup(ADMIN, "SYN-M-870368").getBody();
        JsonNode bill = lookup(ADMIN, "SYN-M-555016").getBody();
        assertThat(bill).isEqualTo(william);
        assertThat(william.path("first_name").asText()).isEqualTo("William");
        assertThat(william.path("mbr_ids")).hasSize(2);
        assertThat(william.path("open_gaps")).hasSize(2);
        assertThat(texts(william.path("quality_flags"))).contains("CARE_MANAGER_CONFLICT");
    }

    @Test
    void sharedPhoneAndSurnameWithDifferentFirstNamesIsNotMerged() {
        ingest(member("SYN-M-000001", "Tina", "N"), member("SYN-M-000002", "Harold", "N"));
        assertThat(status(ADMIN).path("golden_members").asInt()).isEqualTo(2);
        assertThat(status(ADMIN).path("possible_duplicates_to_review").asInt()).isZero();
    }

    @Test
    void doubtfulPairStaysSeparateAndIsBlockedWhenOneSideOptedOut() {
        ingest(member("SYN-M-000001", "Tina", "N"), member("SYN-M-000002", "Gina", "Y"));
        JsonNode s = status(ADMIN);
        assertThat(s.path("golden_members").asInt()).isEqualTo(2);
        assertThat(s.path("possible_duplicates_to_review").asInt()).isEqualTo(1);
        assertThat(texts(lookup(ADMIN, "SYN-M-000001").getBody().path("dnc_reasons")))
                .containsExactly("POSSIBLE_DUPLICATE_OF_DNC_MEMBER");
    }

    @Test
    void oldGoldenIdStillWorksAfterALaterMergeAndKeepsItsOutcomes() {
        ingest(member("SYN-M-000001", "William", "N"));
        ObjectNode bill = member("SYN-M-000002", "Bill", "N");
        ingest(bill.put("phone", "(216) 555-0999"));   // different phone: review, not merge
        String billId = goldenId("SYN-M-000002");
        assertThat(billId).isNotEqualTo(goldenId("SYN-M-000001"));
        assertThat(outcome(billId, "k1", "voicemail").getStatusCode().value()).isEqualTo(201);

        ingest(bill.put("phone", "(216) 555-0147"));   // phone corrected
        assertThat(goldenId("SYN-M-000002")).isEqualTo(goldenId("SYN-M-000001"));
        assertThat(get(ADMIN, "/v1/members/" + billId).getBody().path("mbr_ids")).hasSize(2);
        assertThat(get(ADMIN, "/v1/members/" + billId + "/outcomes").getBody().path("data")).hasSize(1);
        assertThat(status(ADMIN).path("possible_duplicates_to_review").asInt()).isZero();
    }

    // ---- do not contact ----

    @Test
    void worklistNeverContainsBlockedMembersAndSearchFlagsThem() throws Exception {
        ingestAllFiles(ADMIN);
        int listed = 0;
        for (JsonNode cm : get(AGENT, "/v1/care-managers").getBody()) {
            JsonNode data = ok(http.exchange("/v1/worklist?care_manager={cm}&limit=200", HttpMethod.GET,
                    entity(AGENT, null), JsonNode.class, cm.path("care_manager").asText())).path("data");
            int previous = Integer.MAX_VALUE;
            for (JsonNode m : data) {
                assertThat(m.path("do_not_contact").asBoolean()).isFalse();
                assertThat(m.path("priority_score").asInt()).isLessThanOrEqualTo(previous);
                previous = m.path("priority_score").asInt();
                listed++;
            }
        }
        assertThat(listed).isEqualTo(79);

        JsonNode blocked = get(AGENT, "/v1/members?contactable=false&limit=200").getBody().path("data");
        assertThat(blocked).hasSize(33);
        blocked.forEach(m -> {
            assertThat(m.path("dnc_reasons")).isNotEmpty();
            assertThat(m.path("phone").isNull()).isTrue();
        });
    }

    @Test
    void anOptOutSurvivesALaterOptInAndCountsEvenWhenItArrivesLate() {
        ingest("2026-12-21", member("SYN-M-000001", "William", "Y"));
        ingest("2026-12-28", member("SYN-M-000001", "William", "N"));
        assertThat(texts(lookup(ADMIN, "SYN-M-000001").getBody().path("dnc_reasons"))).containsExactly("OPTED_OUT");

        ingest("2026-12-21", member("SYN-M-000002", "Harold", "N").put("care_manager", "New"));
        ingest("2026-12-01", member("SYN-M-000002", "Harold", "yes").put("care_manager", "Old"));
        JsonNode harold = lookup(ADMIN, "SYN-M-000002").getBody();
        assertThat(harold.path("do_not_contact").asBoolean()).isTrue();
        assertThat(harold.path("care_manager").asText()).isEqualTo("New");   // stale fields do not win
    }

    @Test
    void anyDeceasedValueBlocksContact() {
        ingest(member("SYN-M-000001", "William", "N").put("deceased_date", "unknown date"));
        assertThat(texts(lookup(ADMIN, "SYN-M-000001").getBody().path("dnc_reasons"))).containsExactly("DECEASED");
    }

    // ---- claims ----

    @Test
    void aClaimClosesOnlyItsOwnGapAndANewerSnapshotCanReopenIt() {
        ingest(member("SYN-M-000001", "William", "N"));
        String claim = """
                {"data":[{"mbr_id":"SYN-M-000001","code":"EED","service_date":"2026-12-23",
                "received_date":"2026-12-25","note":"closes_gap"}]}""";
        post(ADMIN, "/v1/ingest/claims", claim);
        JsonNode m = lookup(ADMIN, "SYN-M-000001").getBody();
        assertThat(texts(m.path("open_gaps"))).containsExactly("COL-E");
        assertThat(texts(m.path("closed_gaps"))).containsExactly("EED");

        ingest(member("SYN-M-000001", "William", "N"));   // replaying the old snapshot must not reopen it
        assertThat(texts(lookup(ADMIN, "SYN-M-000001").getBody().path("open_gaps"))).containsExactly("COL-E");
        ingest("2027-01-05", member("SYN-M-000001", "William", "N"));
        assertThat(lookup(ADMIN, "SYN-M-000001").getBody().path("open_gaps")).hasSize(2);
    }

    // ---- outcomes ----

    @Test
    void outcomeRetryIsLoggedOnceAndOptOutOnACallBlocksTheMember() {
        ingest(member("SYN-M-000001", "William", "N"));
        String id = goldenId("SYN-M-000001");
        assertThat(outcome(id, "call-1", "reached").getStatusCode().value()).isEqualTo(201);
        assertThat(outcome(id, "call-1", "reached").getStatusCode().value()).isEqualTo(200);
        assertThat(outcome(id, "call-1", "voicemail").getStatusCode().value()).isEqualTo(409);
        assertThat(status(ADMIN).path("outcomes_logged").asInt()).isEqualTo(1);
        assertThat(lookup(ADMIN, "SYN-M-000001").getBody().path("last_contact_outcome").asText()).isEqualTo("reached");

        outcome(id, "call-2", "opted_out");
        assertThat(lookup(ADMIN, "SYN-M-000001").getBody().path("do_not_contact").asBoolean()).isTrue();
        assertThat(outcome(id, "call-3", "reached").getBody().path("contacted_while_dnc").asBoolean()).isTrue();
    }

    // ---- feed v2 cutover ----

    @Test
    void v2SampleAddsOneMemberHoldsFourAndIsSafeToReplay() throws Exception {
        ingestAllFiles(ADMIN);
        String haroldBefore = goldenId("SYN-M-188941");
        JsonNode run = ok(post(ADMIN, "/v1/ingest/members", file("members_v2_delta.json")));
        assertThat(run.path("created").asInt()).isEqualTo(1);
        assertThat(run.path("held").asInt()).isEqualTo(4);

        JsonNode counts = status(ADMIN);
        assertThat(counts.path("source_records").asInt()).isEqualTo(116);
        assertThat(counts.path("golden_members").asInt()).isEqualTo(113);
        assertThat(counts.path("do_not_contact").asInt()).isEqualTo(37);
        assertThat(counts.path("on_worklist").asInt()).isEqualTo(76);

        JsonNode harold = lookup(ADMIN, "SYN-M-188941").getBody();
        assertThat(harold.path("golden_id").asText()).isEqualTo(haroldBefore);
        assertThat(harold.path("last_name").asText()).isEqualTo("Ortega");   // not overwritten by "Delacroix"
        assertThat(texts(harold.path("dnc_reasons"))).containsExactly("IDENTITY_CONFLICT");
        assertThat(texts(lookup(ADMIN, "SYN-M-883991").getBody().path("dnc_reasons")))
                .containsExactly("IDENTITY_CONFLICT", "OPTED_OUT");

        String records = mergedContent();
        JsonNode again = ok(post(ADMIN, "/v1/ingest/members", file("members_v2_delta.json")));
        assertThat(again.path("created").asInt() + again.path("updated").asInt()).isZero();
        for (JsonNode v1 : ingestAllFiles(ADMIN)) {
            assertThat(v1.path("unchanged").asInt()).isEqualTo(v1.path("received").asInt());
        }
        assertThat(status(ADMIN)).isEqualTo(counts);
        assertThat(mergedContent()).isEqualTo(records);

        JsonNode feed = ok(get(ADMIN, "/v1/admin/feed"));
        assertThat(feed.path("reconciliation").path("v1_members").asInt()).isEqualTo(115);
        assertThat(feed.path("reconciliation").path("v2_members_applied").asInt()).isEqualTo(1);
        assertThat(feed.path("held")).hasSize(4);
    }

    @Test
    void newerV2UpdatesTheSameGoldenRecordInEitherArrivalOrder() {
        ObjectNode v1 = member("SYN-M-000001", "William", "N");
        ObjectNode v2 = memberV2("SYN-M-000001", "2026-12-26T10:00:00Z", "granted");
        ingest(v1);
        String id = goldenId("SYN-M-000001");
        ingestV2(v2);
        String v1First = mergedContent();
        JsonNode m = lookup(ADMIN, "SYN-M-000001").getBody();
        assertThat(m.path("golden_id").asText()).isEqualTo(id);
        assertThat(m.path("mbr_ids")).hasSize(1);
        assertThat(m.path("risk_level").asText()).isEqualTo("Very High");
        assertThat(m.path("care_manager").asText()).isEqualTo("Newer N.");
        assertThat(m.path("phone").asText()).isEqualTo("5045550142");
        assertThat(m.path("sex").asText()).isEqualTo("F");   // absent in v2, kept from v1
        assertThat(status(ADMIN).path("source_records").asInt()).isEqualTo(1);

        clean();
        ingestV2(v2);
        ingest(v1);
        assertThat(mergedContent()).isEqualTo(v1First);
    }

    @Test
    void olderV2LosesToV1ButItsRevocationStillCounts() {
        ingest(member("SYN-M-000001", "William", "N"));
        ingestV2(memberV2("SYN-M-000001", "2026-12-15T08:00:00Z", "revoked"));
        JsonNode m = lookup(ADMIN, "SYN-M-000001").getBody();
        assertThat(m.path("care_manager").asText()).isEqualTo("Tester T.");
        assertThat(texts(m.path("dnc_reasons"))).containsExactly("OPTED_OUT");
    }

    @Test
    void grantedNeverClearsAnOptOutButDoesAnswerABlank() {
        ingest(member("SYN-M-000001", "William", "Y"), member("SYN-M-000002", "Harold", ""));
        ingestV2(memberV2("SYN-M-000001", "2026-12-26T10:00:00Z", "granted"));
        ObjectNode harold = memberV2("SYN-M-000002", "2026-12-26T10:00:00Z", "granted");
        ((ObjectNode) harold.path("name")).put("given", "Harold");
        ingestV2(harold);
        assertThat(texts(lookup(ADMIN, "SYN-M-000001").getBody().path("dnc_reasons"))).containsExactly("OPTED_OUT");
        assertThat(lookup(ADMIN, "SYN-M-000002").getBody().path("do_not_contact").asBoolean()).isFalse();
    }

    @Test
    void missingOrUnreadableV2ConsentBlocksContact() {
        ObjectNode m = memberV2("SYN-M-000001", "2026-12-26T10:00:00Z", "maybe");
        ingestV2(m);
        assertThat(texts(lookup(ADMIN, "SYN-M-000001").getBody().path("dnc_reasons"))).containsExactly("CONSENT_UNKNOWN");
        m.remove("consent");
        ingestV2(m.put("record_updated_at", "2026-12-27T10:00:00Z"));
        assertThat(texts(lookup(ADMIN, "SYN-M-000001").getBody().path("dnc_reasons"))).containsExactly("CONSENT_UNKNOWN");
    }

    @Test
    void aMeasureV2LeavesOutStaysOpenUntilItSaysClosed() {
        ingest(member("SYN-M-000001", "William", "N"));   // COL-E and EED open
        ObjectNode v2 = memberV2("SYN-M-000001", "2026-12-26T10:00:00Z", "granted");   // mentions only EED
        ingestV2(v2);
        assertThat(texts(lookup(ADMIN, "SYN-M-000001").getBody().path("open_gaps"))).containsExactly("COL-E", "EED");

        v2.withArray("care_gaps").removeAll().addObject().put("measure", "COL-E").put("status", "closed");
        ingestV2(v2.put("record_updated_at", "2026-12-27T10:00:00Z"));
        JsonNode m = lookup(ADMIN, "SYN-M-000001").getBody();
        assertThat(texts(m.path("open_gaps"))).containsExactly("EED");
        assertThat(texts(m.path("closed_gaps"))).containsExactly("COL-E");
    }

    @Test
    void fallbackServesV1ValuesKeepsV2OptOutsAndCanBeReversed() {
        ingest(member("SYN-M-000001", "William", "N"), member("SYN-M-000002", "Harold", "N"));
        ObjectNode harold = memberV2("SYN-M-000002", "2026-12-26T10:00:00Z", "revoked");
        ((ObjectNode) harold.path("name")).put("given", "Harold");
        ObjectNode onlyInV2 = memberV2("SYN-M-000003", "2026-12-26T10:00:00Z", "granted");
        ((ObjectNode) onlyInV2.path("name")).put("family", "Newcomer");
        ingestV2(memberV2("SYN-M-000001", "2026-12-26T10:00:00Z", "granted"), harold, onlyInV2);
        String onV2 = mergedContent();

        assertThat(feed(AGENT, false).getStatusCode().value()).isEqualTo(403);
        assertThat(ok(feed(ADMIN, false)).path("serving_v2").asBoolean()).isFalse();
        JsonNode william = lookup(ADMIN, "SYN-M-000001").getBody();
        assertThat(william.path("care_manager").asText()).isEqualTo("Tester T.");
        assertThat(william.path("do_not_contact").asBoolean()).isFalse();
        assertThat(texts(lookup(ADMIN, "SYN-M-000002").getBody().path("dnc_reasons"))).containsExactly("OPTED_OUT");
        assertThat(texts(lookup(ADMIN, "SYN-M-000003").getBody().path("dnc_reasons")))
                .containsExactly("ONLY_IN_SWITCHED_OFF_FEED");
        assertThat(status(ADMIN).path("on_worklist").asInt()).isEqualTo(1);

        ok(feed(ADMIN, true));
        assertThat(mergedContent()).isEqualTo(onV2);
    }

    @Test
    void aCorrectedV2RecordEndsTheHold() {
        ingest(member("SYN-M-000001", "William", "N"));
        ObjectNode wrong = memberV2("SYN-M-000001", "2026-12-26T10:00:00Z", "granted").put("birth_year", 1980);
        ingestV2(wrong);
        assertThat(texts(lookup(ADMIN, "SYN-M-000001").getBody().path("dnc_reasons"))).containsExactly("IDENTITY_CONFLICT");
        ingestV2(memberV2("SYN-M-000001", "2026-12-28T10:00:00Z", "granted"));
        JsonNode m = lookup(ADMIN, "SYN-M-000001").getBody();
        assertThat(m.path("do_not_contact").asBoolean()).isFalse();
        assertThat(m.path("care_manager").asText()).isEqualTo("Newer N.");
    }

    @Test
    void unknownSchemaIsRefused() {
        assertThat(post(ADMIN, "/v1/ingest/members", "{\"schema\":\"v3\",\"records\":[]}").getStatusCode().value())
                .isEqualTo(422);
    }

    // ---- bad input, security, privacy ----

    @Test
    void badRecordsAreDeadLetteredOnceAndGoodOnesStillLoad() {
        ObjectNode bad = member("SYN-M-000002", "Harold", "N").put("birth_year", "not a year");
        ingest(member("SYN-M-000001", "William", "N"), bad);
        JsonNode second = ingest(member("SYN-M-000001", "William", "N"), bad);
        assertThat(second.path("rejected").asInt()).isEqualTo(1);
        assertThat(status(ADMIN).path("dead_letters").asInt()).isEqualTo(1);
        assertThat(status(ADMIN).path("golden_members").asInt()).isEqualTo(1);
        assertThat(get(ADMIN, "/v1/admin/dead-letters").getBody().get(0).path("reason").asText())
                .isEqualTo("INVALID_BIRTH_YEAR");
    }

    @Test
    void tenantsNeverSeeEachOther() throws Exception {
        ingestAllFiles(ADMIN);
        String id = goldenId("SYN-M-870368");
        assertThat(get(OTHER, "/v1/members/" + id).getStatusCode().value()).isEqualTo(404);
        assertThat(lookup(OTHER, "SYN-M-870368").getStatusCode().value()).isEqualTo(404);
        assertThat(get(OTHER, "/v1/members").getBody().path("data")).isEmpty();

        ingestAllFiles(OTHER);   // same member ids in another plan are different people
        assertThat(status(ADMIN).path("golden_members").asInt()).isEqualTo(112);
        assertThat(lookup(OTHER, "SYN-M-870368").getBody().path("golden_id").asText()).isNotEqualTo(id);
    }

    @Test
    void rolesAndKeysAreEnforced() {
        assertThat(get("wrong-key-000000000", "/v1/members").getStatusCode().value()).isEqualTo(401);
        assertThat(get("wrong-key-000000000", "/anything").getStatusCode().value()).isEqualTo(401);
        assertThat(post(AGENT, "/v1/ingest/members", "{}").getStatusCode().value()).isEqualTo(403);
        assertThat(get(AGENT, "/v1/admin/status").getStatusCode().value()).isEqualTo(403);
        assertThat(http.getForEntity("/metrics", String.class).getStatusCode().value()).isEqualTo(401);
        for (String open : List.of("/", "/health", "/health/liveness", "/health/readiness")) {
            assertThat(http.getForEntity(open, String.class).getStatusCode().value()).as(open).isEqualTo(200);
        }
    }

    @Test
    void badRequestsGetCodesNotStackTraces() {
        assertThat(post(ADMIN, "/v1/ingest/members", "{oops").getStatusCode().value()).isEqualTo(400);
        assertThat(post(ADMIN, "/v1/ingest/members", "{}").getStatusCode().value()).isEqualTo(422);
        assertThat(get(ADMIN, "/v1/members/not-a-uuid").getStatusCode().value()).isEqualTo(400);
        assertThat(get(ADMIN, "/v1/worklist").getStatusCode().value()).isEqualTo(400);
        assertThat(get(ADMIN, "/v1/nothing").getStatusCode().value()).isEqualTo(404);
        assertThat(get(ADMIN, "/v1/members/" + UUID.randomUUID()).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void logsContainNoMemberData(CapturedOutput output) throws Exception {
        ingestAllFiles(ADMIN);
        lookup(ADMIN, "SYN-M-870368");
        get(ADMIN, "/v1/members/SYN-M-870368");   // an id typed into a URL must not be logged either
        get(ADMIN, "/SYN-M-870368?name=Cordova");
        post(ADMIN, "/v1/ingest/members", "{\"first_name\": Cordova}");
        ok(post(ADMIN, "/v1/ingest/members", file("members_v2_delta.json")));
        assertThat(output.getAll()).contains("ingest_completed").contains("http_request")
                .doesNotContain("SYN-M-").doesNotContain("Cordova").doesNotContain("Delacroix").doesNotContain("555-01").doesNotContain("216555");
    }

    // ---- helpers ----

    private List<JsonNode> ingestAllFiles(String key) throws Exception {
        var runs = new ArrayList<JsonNode>();
        for (int p = 1; p <= 3; p++) runs.add(ok(post(key, "/v1/ingest/members", file("members_page_" + p + ".json"))));
        runs.add(ok(post(key, "/v1/ingest/claims", file("recent_claims.json"))));
        return runs;
    }

    private JsonNode ingest(ObjectNode... members) {
        return ingest("2026-12-21", members);
    }

    private JsonNode ingest(String snapshot, ObjectNode... members) {
        ObjectNode page = json.createObjectNode().put("snapshot_date", snapshot);
        ArrayNode data = page.putArray("data");
        for (ObjectNode m : members) data.add(m);
        return ok(post(ADMIN, "/v1/ingest/members", page.toString()));
    }

    private ObjectNode member(String id, String firstName, String optOut) {
        ObjectNode m = json.createObjectNode().put("mbr_id", id).put("first_name", firstName)
                .put("last_name", "Testcase").put("sex", "F").put("birth_year", 1955)
                .put("phone", "(216) 555-0147").put("care_manager", "Tester T.").put("risk_level", "High")
                .put("outreach_opt_out", optOut);
        m.putArray("open_gaps").add("COL-E").add("EED");
        return m;
    }

    private ObjectNode memberV2(String key, String updatedAt, String consent) {
        ObjectNode m = json.createObjectNode().put("member_key", key).put("birth_year", 1955).put("language", "en")
                .put("assigned_cm", "Newer N.").put("risk_tier", 4).put("record_updated_at", updatedAt);
        m.putObject("name").put("given", "William").put("family", "Testcase");
        m.putObject("contact").put("phone", "+15045550142");
        m.putObject("consent").put("outreach", consent).put("updated_at", "2026-12-26");
        m.putArray("care_gaps").addObject().put("measure", "EED").put("status", "open");
        m.putNull("deceased_on");
        return m;
    }

    private void ingestV2(ObjectNode... members) {
        ObjectNode page = json.createObjectNode().put("schema", "v2");
        ArrayNode records = page.putArray("records");
        for (ObjectNode m : members) records.add(m.deepCopy());
        ok(post(ADMIN, "/v1/ingest/members", page.toString()));
    }

    private ResponseEntity<JsonNode> feed(String key, boolean serveV2) {
        return http.exchange("/v1/admin/feed", HttpMethod.PUT, entity(key, "{\"serve_v2\":" + serveV2 + "}"),
                JsonNode.class);
    }

    private String goldenSnapshot() {
        return db.sql("SELECT string_agg(g::text, E'\\n' ORDER BY golden_id) FROM golden_member g")
                .query(String.class).single();
    }

    /** Golden content without random ids and timestamps, so two separate loads can be compared. */
    private String mergedContent() {
        return db.sql("""
                SELECT string_agg((to_jsonb(g) - 'golden_id' - 'created_at' - 'updated_at')::text, E'\\n'
                ORDER BY provenance->>'identity') FROM golden_member g""").query(String.class).single();
    }

    private JsonNode status(String key) {
        return ok(get(key, "/v1/admin/status")).path("counts");
    }

    private String goldenId(String mbrId) {
        return ok(lookup(ADMIN, mbrId)).path("golden_id").asText();
    }

    private ResponseEntity<JsonNode> lookup(String key, String mbrId) {
        return post(key, "/v1/members/lookup", "{\"mbr_id\":\"" + mbrId + "\"}");
    }

    private ResponseEntity<JsonNode> outcome(String goldenId, String idempotencyKey, String outcome) {
        HttpHeaders h = headers(AGENT);
        h.set("Idempotency-Key", idempotencyKey);
        return http.exchange("/v1/members/" + goldenId + "/outcomes", HttpMethod.POST,
                new HttpEntity<>("{\"outcome\":\"" + outcome + "\"}", h), JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String key, String path) {
        return http.exchange(path, HttpMethod.GET, entity(key, null), JsonNode.class);
    }

    private ResponseEntity<JsonNode> post(String key, String path, String body) {
        return http.exchange(path, HttpMethod.POST, entity(key, body), JsonNode.class);
    }

    private static HttpEntity<String> entity(String key, String body) {
        return new HttpEntity<>(body, headers(key));
    }

    private static HttpHeaders headers(String key) {
        HttpHeaders h = new HttpHeaders();
        h.set("X-API-Key", key);
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    private static JsonNode ok(ResponseEntity<JsonNode> r) {
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return r.getBody();
    }

    private static List<String> texts(JsonNode array) {
        var out = new ArrayList<String>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    private static String file(String name) throws Exception {
        return Files.readString(Path.of("data", name));
    }
}
