-- Every table is keyed by tenant_id first, and foreign keys include tenant_id,
-- so a row can never reference another plan's data.

CREATE TABLE tenant (
    tenant_id  text PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE golden_member (
    tenant_id            text NOT NULL REFERENCES tenant,
    golden_id            uuid NOT NULL,
    first_name           text,
    last_name            text,
    sex                  text,
    birth_year           int,
    preferred_language   text,
    phone                text,
    phone_status         text NOT NULL DEFAULT 'MISSING',
    care_manager         text,
    care_manager_key     text,
    risk_level           text,
    open_gaps            text[] NOT NULL DEFAULT '{}',
    closed_gaps          text[] NOT NULL DEFAULT '{}',
    last_contact_at      timestamptz,
    last_contact_outcome text,
    do_not_contact       boolean NOT NULL DEFAULT true,   -- fail closed until merged
    dnc_reasons          text[] NOT NULL DEFAULT '{}',
    quality_flags        text[] NOT NULL DEFAULT '{}',
    provenance           jsonb NOT NULL DEFAULT '{}',
    base_score           int NOT NULL DEFAULT 0,
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, golden_id)
);
CREATE INDEX golden_by_manager ON golden_member (tenant_id, care_manager_key, golden_id);
CREATE INDEX golden_worklist ON golden_member (tenant_id, care_manager_key, base_score DESC)
    WHERE NOT do_not_contact AND open_gaps <> '{}';

-- Old golden ids keep working after two golden records are merged.
CREATE TABLE golden_alias (
    tenant_id text NOT NULL,
    old_id    uuid NOT NULL,
    golden_id uuid NOT NULL,
    PRIMARY KEY (tenant_id, old_id),
    FOREIGN KEY (tenant_id, golden_id) REFERENCES golden_member
);

-- One row per source identity. This is also the crosswalk:
-- (tenant_id, source_system, mbr_id) -> golden_id.
CREATE TABLE source_member (
    tenant_id            text NOT NULL,
    source_system        text NOT NULL,
    mbr_id               text NOT NULL,
    golden_id            uuid NOT NULL,
    snapshot_date        date NOT NULL,
    first_name           text NOT NULL,
    last_name            text NOT NULL,
    last_name_key        text NOT NULL,
    sex                  text,
    birth_year           int NOT NULL,
    preferred_language   text,
    phone                text,
    phone_status         text NOT NULL,
    care_manager         text,
    risk_level           text,
    open_gaps            text[] NOT NULL,
    last_contact_at      timestamptz,
    last_contact_outcome text,
    consent              text NOT NULL CHECK (consent IN ('OPTED_OUT', 'OPTED_IN', 'UNKNOWN')),
    opt_out_seen         boolean NOT NULL,   -- sticky: an opt-out is never cleared by ingest
    deceased_seen        boolean NOT NULL,   -- sticky
    quality_flags        text[] NOT NULL,
    raw                  jsonb NOT NULL,
    content_hash         text NOT NULL,
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, source_system, mbr_id),
    FOREIGN KEY (tenant_id, golden_id) REFERENCES golden_member
);
CREATE INDEX source_by_golden ON source_member (tenant_id, golden_id);
CREATE INDEX source_match_block ON source_member (tenant_id, last_name_key, birth_year);
CREATE INDEX source_by_mbr ON source_member (tenant_id, mbr_id);

-- The feed has no claim id, so these columns are the natural key.
-- No FK to source_member: a claim may arrive before its member.
CREATE TABLE claim (
    tenant_id     text NOT NULL REFERENCES tenant,
    source_system text NOT NULL,
    mbr_id        text NOT NULL,
    code          text NOT NULL,
    service_date  date NOT NULL,
    received_date date NOT NULL,
    note          text NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, source_system, mbr_id, code, service_date)
);

CREATE TABLE outcome_log (
    tenant_id           text NOT NULL,
    outcome_id          uuid NOT NULL,
    golden_id           uuid NOT NULL,
    idempotency_key     text NOT NULL,
    outcome             text NOT NULL,
    occurred_at         timestamptz NOT NULL,
    contacted_while_dnc boolean NOT NULL,
    logged_at           timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, outcome_id),
    UNIQUE (tenant_id, idempotency_key),
    FOREIGN KEY (tenant_id, golden_id) REFERENCES golden_member
);
CREATE INDEX outcome_by_golden ON outcome_log (tenant_id, golden_id, occurred_at DESC);

CREATE TABLE match_review (
    tenant_id  text NOT NULL,
    golden_a   uuid NOT NULL,
    golden_b   uuid NOT NULL,
    reason     text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, golden_a, golden_b),
    CHECK (golden_a < golden_b),
    FOREIGN KEY (tenant_id, golden_a) REFERENCES golden_member ON DELETE CASCADE,
    FOREIGN KEY (tenant_id, golden_b) REFERENCES golden_member ON DELETE CASCADE
);

CREATE TABLE merge_audit (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id     text NOT NULL REFERENCES tenant,
    golden_id     uuid NOT NULL,
    source_system text NOT NULL,
    mbr_id        text NOT NULL,
    action        text NOT NULL,
    rule          text NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX merge_audit_by_golden ON merge_audit (tenant_id, golden_id);

CREATE TABLE dead_letter (
    tenant_id     text NOT NULL REFERENCES tenant,
    id            uuid NOT NULL,
    kind          text NOT NULL,
    source_system text NOT NULL,
    reason        text NOT NULL,
    payload_hash  text NOT NULL,
    payload       jsonb NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, kind, source_system, payload_hash)
);

CREATE TABLE ingest_run (
    tenant_id     text NOT NULL REFERENCES tenant,
    run_id        uuid NOT NULL,
    kind          text NOT NULL,
    source_system text NOT NULL,
    snapshot_date date,
    page          int,
    total_pages   int,
    received      int NOT NULL,
    created       int NOT NULL,
    updated       int NOT NULL,
    unchanged     int NOT NULL,
    stale         int NOT NULL,
    rejected      int NOT NULL,
    finished_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, run_id)
);
