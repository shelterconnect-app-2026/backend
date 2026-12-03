-- Operator-selected identity and source permission; disabled until explicitly installed.
CREATE TABLE shelter.public_import_control (
    singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
    enabled boolean NOT NULL DEFAULT false,
    permission_id uuid REFERENCES shelter.asset_source_permissions(id),
    daily_limit integer NOT NULL DEFAULT 10 CHECK(daily_limit BETWEEN 1 AND 50),
    care_cursor varchar(15) NOT NULL DEFAULT '',
    page_no integer NOT NULL DEFAULT 1 CHECK(page_no BETWEEN 1 AND 100),
    scan_date date NOT NULL DEFAULT (now() AT TIME ZONE 'Asia/Seoul')::date,
    next_scan_at timestamptz NOT NULL DEFAULT now(),
    last_scan_at timestamptz,
    last_error varchar(64),
    lease_token uuid,
    lease_until timestamptz,
    updated_at timestamptz NOT NULL DEFAULT now()
);
INSERT INTO shelter.public_import_control(singleton) VALUES(true);
CREATE TABLE shelter.public_import_items (
    animal_id varchar(15) PRIMARY KEY CHECK(animal_id ~ '^[0-9]{15}$'),
    permission_id uuid NOT NULL REFERENCES shelter.asset_source_permissions(id),
    source_record jsonb NOT NULL CHECK(jsonb_typeof(source_record)='object'),
    stage varchar(24) NOT NULL DEFAULT 'DISCOVERED'
        CHECK(stage IN ('DISCOVERED','REGISTERED','PHOTO_STORED','OBSERVED','BEHAVIOR_READY','QUEUED','PUBLISHED','SKIPPED','FAILED')),
    checkpoint jsonb NOT NULL DEFAULT '{}'::jsonb CHECK(jsonb_typeof(checkpoint)='object'),
    dog_id uuid UNIQUE REFERENCES shelter.dogs(id),
    job_id uuid UNIQUE REFERENCES shelter.asset_jobs(id),
    failure_code varchar(64),
    next_run_at timestamptz NOT NULL DEFAULT now(),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX public_import_due ON shelter.public_import_items(created_at,animal_id)
    WHERE stage NOT IN ('PUBLISHED','SKIPPED','FAILED');
CREATE TABLE shelter.public_import_events (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    animal_id varchar(15) REFERENCES shelter.public_import_items(animal_id),
    stage varchar(24) NOT NULL,
    code varchar(64),
    recorded_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE shelter.public_import_control ENABLE ROW LEVEL SECURITY;
ALTER TABLE shelter.public_import_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE shelter.public_import_events ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON shelter.public_import_control,shelter.public_import_items,shelter.public_import_events FROM PUBLIC;
DO $$ DECLARE api_role text; BEGIN
    FOREACH api_role IN ARRAY ARRAY['anon','authenticated'] LOOP
        IF EXISTS(SELECT 1 FROM pg_roles WHERE rolname=api_role) THEN
            EXECUTE format('REVOKE ALL ON shelter.public_import_control,shelter.public_import_items,shelter.public_import_events FROM %I',api_role);
        END IF;
    END LOOP;
END $$;
GRANT SELECT,UPDATE ON shelter.public_import_control TO shelter_runtime;
GRANT SELECT,INSERT,UPDATE ON shelter.public_import_items TO shelter_runtime;
GRANT SELECT,INSERT ON shelter.public_import_events TO shelter_runtime;
CREATE POLICY runtime_public_import_control ON shelter.public_import_control TO shelter_runtime USING(true) WITH CHECK(true);
CREATE POLICY runtime_public_import_items ON shelter.public_import_items TO shelter_runtime USING(true) WITH CHECK(true);
CREATE POLICY runtime_public_import_events ON shelter.public_import_events TO shelter_runtime USING(true) WITH CHECK(true);
