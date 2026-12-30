# Golden record service

Ingests the Cobalt Springs member and claims exports, merges them into one golden record per person, and serves consent-aware records and ranked call lists to outreach agents. Java 21, Spring Boot, PostgreSQL. All data is synthetic.

Scaling to 5M records per tenant is covered in [ARCHITECTURE.md](ARCHITECTURE.md).

## Run it

```sh
docker compose up --build
BASE_URL=http://localhost:8080 ADMIN_KEY=local-admin-key-0001 scripts/ingest.sh
```

The script sends the three v1 pages, the claims and the v2 sample. Run it again and nothing is created or updated: v1 records and claims come back `unchanged`, and the four v2 identity conflicts come back `held`.

Tests: `./mvnw test`. They need Java 21 only; a real PostgreSQL is downloaded and started for them. The re-ingest proof is `ServiceTest.ingestingTheSameFilesAgainChangesNothing`.

Deploy on Render: New > Blueprint > this repo. Generate the `API_KEYS` value it asks for with `scripts/new-keys.sh`.

| Variable | Purpose |
|---|---|
| `DATABASE_URL` or `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD` | PostgreSQL connection |
| `API_KEYS` | Comma-separated `tenant:ROLE:key`, key of 16+ characters |
| `PUBLIC_STATUS_TENANT` | Tenant whose aggregate counts show on `/`. Empty shows none |

## API

Send `X-API-Key` on everything under `/v1`. The key decides the tenant. `ADMIN` can ingest and see admin views; `AGENT` can read members and log outcomes.

| Call | Role | What it does |
|---|---|---|
| `POST /v1/ingest/members`, `POST /v1/ingest/claims` | ADMIN | Takes one export page as is. Members can be v1 or v2 pages, in any order. Optional `X-Source-System` header |
| `POST /v1/members/lookup` with `{"mbr_id": "..."}` | any | Lookup by source member ID |
| `GET /v1/members/{golden_id}` | any | Lookup by golden ID |
| `GET /v1/members?care_manager=&risk_level=&gap=&contactable=&after=&limit=` | any | Search. Blocked members are flagged and have no phone number |
| `GET /v1/worklist?care_manager=` | any | Ranked call list. Blocked members are excluded |
| `GET /v1/care-managers` | any | Care managers with counts |
| `POST /v1/members/{golden_id}/outcomes` with `{"outcome": "voicemail"}` | any | Logs a call. Needs an `Idempotency-Key` header |
| `GET /v1/members/{golden_id}/outcomes` | any | Outcome history |
| `GET /v1/admin/status`, `/dead-letters`, `/reviews`, `/merges` | ADMIN | Counts and page completeness, rejected records, possible duplicates, merge audit |
| `GET /v1/admin/feed` | ADMIN | v1 and v2 reconciliation counts, and the records held for review |
| `PUT /v1/admin/feed` with `{"serve_v2": false}` | ADMIN | Falls back to v1 values. `true` switches back |
| `GET /health/liveness`, `/health/readiness` | public | Readiness includes the database |
| `GET /` | public | Status page with aggregate counts |
| `GET /metrics` | ADMIN | Prometheus metrics |

Outcomes: `reached`, `voicemail`, `no_answer`, `wrong_number`, `opted_out`. An `opted_out` outcome blocks the member at once.

Lookup by member ID is a POST so the ID never appears in a URL. URLs carry only the golden ID, a random UUID that is not derived from member data. Logs record the route template, never the actual path or query.

## Member feed v2 cutover

v1 and v2 run side by side. `ExportMapperV1` and `ExportMapperV2` turn each format into the same internal record, and each member keeps one row per feed version under the same golden ID.

- **Newer wins.** v2 uses `record_updated_at`. v1 rows count as their snapshot date.
- **Consent is the exception.** A `revoked` or opted-out signal in either version blocks contact. A newer `granted` does not clear it. It does settle a consent that was only blank.
- **Identity conflicts are held.** A matching key does not prove it is the same person. If surname, birth year or first name disagree with what we hold, the v2 record is stored but not applied, and the member is blocked with `IDENTITY_CONFLICT`. A corrected v2 record ends the hold.
- **Gaps.** A measure v2 leaves out stays open. Only `closed` or a claim closes it.

In the sample, all four keys we already hold belong to a different name and birth year, so all four are held. The fifth is a new member. Result: 113 golden members, 37 do not contact, 76 on the worklist.

**Rollback.** Do not redeploy the old build, because its ingest does not work with the new table key. Use the switch:

```sh
curl -X PUT "$BASE_URL/v1/admin/feed" -H "X-API-Key: $ADMIN_KEY" \
  -H "Content-Type: application/json" -d '{"serve_v2": false}'
```

Members go back to their last v1 values, v2 opt-outs still block, and members known only to v2 leave the worklist. v2 pages are still stored, so switching back loses nothing. Lookups keep working during the switch. It has been tested on this sample, not timed on a full 388,000-member feed.

**Waiting on Helio:** whether the four IDs were reassigned, whether tier 4 is the highest risk, and whether an unmentioned gap is still open. **Deferred:** closing a hold through the API, and dropping the unused `open_gaps` column. A full v2 export is still needed before v1 stops; until then, members not in the sample stay on v1 values.

## How it decides

**Idempotency.** Members are keyed by `(tenant, source_system, mbr_id)` with a hash of the normalised content. Claims have no ID in the feed, so the key is `(tenant, source_system, mbr_id, code, service_date)`. Each page is one transaction. A golden record is rebuilt from its sources every time, never patched.

**Matching.** Two records merge only when surname, birth year and a valid phone are equal, first names are compatible (`nicknames.csv` makes Bill and William compatible) and sex does not conflict. Near misses stay separate and go to a review list. A wrong merge mixes two people's health data, so a leftover duplicate is the safer error.

**Conflicts.** The newest record wins. On a tie, the record with the formal first name wins, then the lowest `mbr_id`. Contact fields use the latest `last_contact_at`. `provenance` shows which source supplied each field.

**Do not contact.** A member is blocked if any linked record says opted out, any has a `deceased_date`, any has blank or unreadable consent, or an unresolved possible duplicate is blocked. A later opt-in does not clear an opt-out.

**Care gaps.** A `closes_gap` claim closes only the measure it names, and only if received on or after the snapshot that listed the gap. A later snapshot that still lists the gap reopens it.

**Ranking.** Points, highest first:

| Signal | Points |
|---|---|
| Risk: Very High / High / Moderate / Low | 40 / 30 / 20 / 10 |
| Each open gap | 15 |
| Never contacted | 15 |
| Last contact over 30 days / over 14 days ago | 10 / 5 |
| Contacted in the last 3 days | -20 |
| Phone missing, invalid or reported wrong | -25 |

## Data issues found

| Issue | Count | Handling |
|---|---|---|
| Same person under two IDs (William/Bill Cordova, Stanley/Stan Nwosu, Margaret/Peggy Underhill) | 3 pairs | Merged: 115 records become 112 members |
| The Cordova pair has two care managers | 1 | One picked by the tie-break, flagged `CARE_MANAGER_CONFLICT` |
| `outreach_opt_out` written eight ways, including blank | 115 | Normalised to opted out, opted in or unknown |
| Blank `outreach_opt_out` | 18 | Do not contact |
| Opted out | 15 | Do not contact |
| Missing, partial or placeholder phone | 5 | Not used for matching, flagged, ranked lower |
| Last outcome is `wrong_number` | 18 | Ranked lower; an otherwise valid number shows as `REPORTED_WRONG` |
| Phone shared by unrelated members | 28 numbers | Phone alone never links two records |
| Open COL-E gap but turning 76 or older in 2026 | 29 | Kept, flagged `COL-E_AGE_CHECK`. I understand the measure stops at 75; needs confirming |
| No `source_system` and no per-field update time | all | See assumptions |
| Informational claims that close nothing | 4 of 8 | Stored, no effect on gaps |

## Assumptions to confirm with the plan

1. All three pages and the claims feed come from one source system, and `snapshot_date` is the only usable age for most fields. At kickoff I expected per-field event times; the exports do not have them.
2. An opt-out from any record wins until a person verifies otherwise.
3. The source has already judged `closes_gap`, so clinical codes are not re-checked here.
4. Two different versions of a member in the same snapshot are a correction, so the later delivery wins. Opt-outs still stick.
5. A member missing from a newer snapshot is left unchanged.
6. The ranking weights are a starting point for care managers to tune.

## What I cut

- **Resolving reviews and clearing opt-outs through the API.** Both are visible but need a person and a database change today.
- **Undoing a merge.** The sources and audit trail needed for it are kept.
- **Row-level security in PostgreSQL.** Tenant isolation is by API key, composite keys and tenant filters in every query.
- **Pulling from the source API.** Pages are pushed in, so its rate limit does not apply yet.
- **Dead-letter replay.** Fix the record and send it again. A rejected record's opt-out is not applied until then, so check dead letters after each ingest.
- **Key rotation and user logins.** Keys come from the environment.
- **A queue.** Ingest is synchronous and runs one page at a time per tenant. See ARCHITECTURE.md.

## Performance

Measured once on a development machine: one container limited to 1 CPU and 512 MB, 388,000 generated members, 8 concurrent clients. Lookup by member ID p95 was 15 ms and the worklist p95 was 23 ms, against a 200 ms target. A free hosting tier will be slower, especially on the first request after it has been idle.
