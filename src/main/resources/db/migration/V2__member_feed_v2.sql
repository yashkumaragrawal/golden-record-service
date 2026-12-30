-- A member can now have one row per feed version. Keeping both rows is what makes the
-- side-by-side run, the reconciliation count and the fallback to v1 possible.
ALTER TABLE source_member
    ADD COLUMN schema_version smallint NOT NULL DEFAULT 1,
    ADD COLUMN effective_at   timestamptz,
    -- {"EED": {"open": true, "as_of": "..."}}. Each measure keeps its own time, because v2 may omit one.
    ADD COLUMN gaps           jsonb NOT NULL DEFAULT '{}';

UPDATE source_member s SET
    effective_at = snapshot_date::timestamp AT TIME ZONE 'UTC',
    gaps = (SELECT coalesce(jsonb_object_agg(g, jsonb_build_object(
                'open', true, 'as_of', snapshot_date::text || 'T00:00:00Z')), '{}')
            FROM unnest(s.open_gaps) g);

ALTER TABLE source_member
    ALTER COLUMN effective_at SET NOT NULL,
    ALTER COLUMN open_gaps SET DEFAULT '{}',   -- replaced by gaps; drop it in a later release
    DROP CONSTRAINT source_member_pkey,
    ADD PRIMARY KEY (tenant_id, source_system, mbr_id, schema_version);

-- Records whose key we already hold for what looks like a different person.
-- They change nothing on the golden record except to block outreach until a person decides.
CREATE TABLE identity_hold (
    tenant_id      text NOT NULL REFERENCES tenant,
    source_system  text NOT NULL,
    mbr_id         text NOT NULL,
    schema_version smallint NOT NULL,
    differs        text[] NOT NULL,       -- field names only
    effective_at   timestamptz NOT NULL,
    opt_out_seen   boolean NOT NULL,
    deceased_seen  boolean NOT NULL,
    raw            jsonb NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, source_system, mbr_id, schema_version)
);

-- The fallback switch. No row means v2 values are served.
CREATE TABLE feed_setting (
    tenant_id  text PRIMARY KEY REFERENCES tenant,
    serve_v2   boolean NOT NULL,
    changed_at timestamptz NOT NULL DEFAULT now()
);

ALTER TABLE ingest_run ADD COLUMN held int NOT NULL DEFAULT 0;
