-- Persist polling/absence evidence independently from the retained source snapshot.
ALTER TABLE shelter.public_animal_sources
    ADD COLUMN sync_status varchar(24) NOT NULL DEFAULT 'UNCHECKED'
        CHECK (sync_status IN ('UNCHECKED','ACTIVE','ENDED','MISSING','SHELTER_CHANGED')),
    ADD COLUMN checked_at timestamptz,
    ADD COLUMN next_check_at timestamptz NOT NULL DEFAULT now(),
    ADD COLUMN missing_since timestamptz,
    ADD COLUMN missing_count integer NOT NULL DEFAULT 0 CHECK (missing_count>=0),
    ADD COLUMN last_error varchar(64),
    ADD COLUMN sync_token uuid,
    ADD COLUMN sync_lease_until timestamptz;
CREATE INDEX public_animal_sync_due ON shelter.public_animal_sources(next_check_at);

CREATE TABLE shelter.public_animal_sync_events (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    dog_id uuid NOT NULL REFERENCES shelter.dogs(id),
    checked_at timestamptz NOT NULL,
    outcome varchar(32) NOT NULL CHECK (outcome IN ('ACTIVE','ENDED','MISSING_PENDING','MISSING','SHELTER_CHANGED','ERROR')),
    process_state varchar(120),
    missing_count integer NOT NULL,
    hidden boolean NOT NULL,
    error_code varchar(64)
);
CREATE INDEX public_animal_sync_history ON shelter.public_animal_sync_events(dog_id,checked_at);
ALTER TABLE shelter.public_animal_sync_events ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON shelter.public_animal_sync_events FROM PUBLIC;
GRANT SELECT,INSERT ON shelter.public_animal_sync_events TO shelter_runtime;
CREATE POLICY runtime_public_animal_sync_events ON shelter.public_animal_sync_events TO shelter_runtime
    USING (true) WITH CHECK (true);

-- Publication paths all update the same dogs row; keep a stale client from re-publishing it.
CREATE FUNCTION shelter.guard_public_animal_publication() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,shelter AS $$
BEGIN
    IF NEW.is_public AND EXISTS (SELECT 1 FROM shelter.public_animal_sources
            WHERE dog_id=NEW.id AND sync_status IN ('ENDED','MISSING','SHELTER_CHANGED')) THEN
        RAISE EXCEPTION 'PUBLIC_SOURCE_NOT_ACTIVE' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION shelter.guard_public_animal_publication() FROM PUBLIC;
CREATE TRIGGER guard_public_animal_publication BEFORE INSERT OR UPDATE OF is_public ON shelter.dogs
    FOR EACH ROW EXECUTE FUNCTION shelter.guard_public_animal_publication();
