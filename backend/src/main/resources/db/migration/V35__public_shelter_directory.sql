-- Refresh public shelter identities independently of the paid animal-generation queue.
CREATE TABLE shelter.public_shelter_sync_control (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    lease_token uuid,
    lease_until timestamptz,
    next_run_at timestamptz NOT NULL DEFAULT now(),
    last_success_at timestamptz,
    last_error varchar(80),
    result jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(result)='object')
);
INSERT INTO shelter.public_shelter_sync_control(singleton) VALUES(true);
CREATE TABLE shelter.public_shelter_sources (
    care_reg_no varchar(15) PRIMARY KEY CHECK (care_reg_no ~ '^[0-9]{15}$'),
    shelter_id uuid NOT NULL UNIQUE REFERENCES shelter.shelters(id),
    source_record jsonb NOT NULL CHECK (jsonb_typeof(source_record)='object'),
    first_seen_at timestamptz NOT NULL DEFAULT now(),
    fetched_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE shelter.public_shelter_sync_control ENABLE ROW LEVEL SECURITY;
ALTER TABLE shelter.public_shelter_sources ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON shelter.public_shelter_sync_control,shelter.public_shelter_sources FROM PUBLIC;
GRANT SELECT,UPDATE ON shelter.public_shelter_sync_control TO shelter_runtime;
GRANT SELECT ON shelter.public_shelter_sources TO shelter_runtime;
CREATE POLICY runtime_shelter_sync_control ON shelter.public_shelter_sync_control TO shelter_runtime USING(true) WITH CHECK(true);
CREATE POLICY runtime_shelter_source_read ON shelter.public_shelter_sources FOR SELECT TO shelter_runtime USING(true);

-- No blanket approval/UPDATE permission is granted to the runtime role. This function
-- can only insert official-code shelters under the existing live import permission.
CREATE FUNCTION shelter.refresh_public_shelters(p_token uuid,p_provider text,p_records jsonb)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
DECLARE actor uuid; r jsonb; target uuid; current_name text; added integer:=0; changed integer:=0; v_result jsonb;
BEGIN
    PERFORM singleton FROM shelter.public_shelter_sync_control
      WHERE singleton AND lease_token=p_token AND lease_until>now() FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'PUBLIC_SHELTER_LEASE_LOST'; END IF;
    SELECT a.id INTO actor FROM shelter.public_import_control c
      JOIN shelter.asset_source_permissions p ON p.id=c.permission_id
      JOIN shelter.app_users a ON a.id=p.recorded_by
      JOIN shelter.shelter_memberships m ON m.user_id=a.id AND m.shelter_id=p.shelter_id
      JOIN shelter.shelters s ON s.id=p.shelter_id
      WHERE c.singleton AND c.enabled AND p.revoked_at IS NULL AND p.source_kind='SHELTER'
        AND p.source_key='public-api-auto-v1' AND p.derivatives_allowed AND p.pixellab_allowed AND NOT p.auto_generate
        AND a.disabled_at IS NULL AND a.auth_provider=p_provider AND a.auth_subject ~ '^[0-9a-fA-F-]{36}$'
        AND m.status='ACTIVE' AND m.role IN ('STAFF','MANAGER') AND s.approval_status='APPROVED'
      FOR SHARE OF c,p,a,m,s;
    IF actor IS NULL THEN RAISE EXCEPTION 'PUBLIC_SHELTER_PERMISSION_REQUIRED'; END IF;
    IF jsonb_typeof(p_records) IS DISTINCT FROM 'array' OR jsonb_array_length(p_records) NOT BETWEEN 1 AND 10000 THEN
      RAISE EXCEPTION 'PUBLIC_SHELTER_INVALID';
    END IF;
    IF EXISTS(SELECT 1 FROM jsonb_array_elements(p_records) x WHERE jsonb_typeof(x)<>'object'
      OR coalesce(x->>'careRegNo','') !~ '^[0-9]{15}$'
      OR coalesce(length(btrim(x->>'careNm')),0) NOT BETWEEN 1 AND 120
      OR coalesce(length(btrim(x->>'orgNm')),0) NOT BETWEEN 1 AND 100
      OR jsonb_typeof(x->'jurisdictions') IS DISTINCT FROM 'array')
      OR (SELECT count(DISTINCT x->>'careRegNo') FROM jsonb_array_elements(p_records) x)<>jsonb_array_length(p_records) THEN
      RAISE EXCEPTION 'PUBLIC_SHELTER_INVALID';
    END IF;
    FOR r IN SELECT x FROM jsonb_array_elements(p_records) x ORDER BY x->>'careRegNo' LOOP
      -- ON CONFLICT also handles a manual public-dog registration racing this refresh.
      target:=NULL;
      INSERT INTO shelter.shelters(name,region,public_care_reg_no,is_public,approval_status,reviewed_by,reviewed_at)
        VALUES(btrim(r->>'careNm'),btrim(r->>'orgNm'),r->>'careRegNo',true,'APPROVED',actor,now())
        ON CONFLICT(public_care_reg_no) WHERE public_care_reg_no IS NOT NULL DO NOTHING RETURNING id INTO target;
      IF target IS NOT NULL THEN added:=added+1;
      ELSE
        SELECT id,name INTO STRICT target,current_name FROM shelter.shelters WHERE public_care_reg_no=r->>'careRegNo' FOR UPDATE;
        -- A directory jurisdiction is less precise than the saved physical/animal-source
        -- region. Retain existing address, phone, location, visibility and review choices.
        IF current_name IS DISTINCT FROM btrim(r->>'careNm') THEN
          UPDATE shelter.shelters SET name=btrim(r->>'careNm') WHERE id=target;changed:=changed+1;
        END IF;
      END IF;
      INSERT INTO shelter.public_shelter_sources(care_reg_no,shelter_id,source_record)
        VALUES(r->>'careRegNo',target,r)
        ON CONFLICT(care_reg_no) DO UPDATE SET source_record=excluded.source_record,fetched_at=now();
    END LOOP;
    v_result:=jsonb_build_object('shelters',jsonb_array_length(p_records),'added',added,'renamed',changed,
      'existing',jsonb_array_length(p_records)-added,'missingSheltersHidden',0);
    UPDATE shelter.public_shelter_sync_control SET result=v_result,last_success_at=now(),
      next_run_at=now()+interval '24 hours',last_error=NULL,lease_token=NULL,lease_until=NULL WHERE singleton;
    IF added>0 THEN
      UPDATE shelter.public_import_control SET care_cursor='',page_no=1,scan_date=(now() AT TIME ZONE 'Asia/Seoul')::date,next_scan_at=now()
        WHERE singleton AND (lease_until IS NULL OR lease_until<now());
    END IF;
    RETURN v_result;
END $$;
REVOKE ALL ON FUNCTION shelter.refresh_public_shelters(uuid,text,jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION shelter.refresh_public_shelters(uuid,text,jsonb) TO shelter_runtime;

-- Detailed shelter API subscriptions are optional. Reuse an already fetched, recently
-- verified animal source to fill/refresh public contact data without another request.
CREATE FUNCTION shelter.refresh_public_shelter_details(p_dog uuid) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
DECLARE r jsonb; target uuid;
BEGIN
    SELECT a.source_record,a.shelter_id INTO r,target FROM shelter.public_animal_sources a
      JOIN shelter.shelters s ON s.id=a.shelter_id AND s.public_care_reg_no=a.care_reg_no
      WHERE a.dog_id=p_dog AND a.fetched_at>now()-interval '10 minutes' AND a.fetched_at<=now()+interval '5 minutes'
        AND a.source_record->>'careRegNo'=a.care_reg_no AND a.source_record->>'desertionNo'=a.animal_id;
    IF r IS NULL THEN RETURN; END IF;
    IF coalesce(length(btrim(r->>'careNm')),0) NOT BETWEEN 1 AND 120
      OR coalesce(length(btrim(r->>'orgNm')),0) NOT BETWEEN 1 AND 100
      OR coalesce(length(btrim(r->>'careAddr')),0) NOT BETWEEN 1 AND 2000
      OR length(coalesce(r->>'careTel',''))>40 THEN RETURN; END IF;
    UPDATE shelter.shelters SET name=btrim(r->>'careNm'),region=btrim(r->>'orgNm'),address=btrim(r->>'careAddr'),
      contact_phone=coalesce(nullif(btrim(r->>'careTel'),''),contact_phone)
      WHERE id=target AND (name,region,address,contact_phone) IS DISTINCT FROM
        (btrim(r->>'careNm'),btrim(r->>'orgNm'),btrim(r->>'careAddr'),coalesce(nullif(btrim(r->>'careTel'),''),contact_phone));
END $$;
REVOKE ALL ON FUNCTION shelter.refresh_public_shelter_details(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION shelter.refresh_public_shelter_details(uuid) TO shelter_runtime;

-- Also remove inherited default ACLs on hosted/restored clusters. These roles do
-- not exist on every self-hosted server; never create them just for this feature.
DO $$ DECLARE api_role text; BEGIN
    FOREACH api_role IN ARRAY ARRAY['anon','authenticated'] LOOP
        IF EXISTS(SELECT 1 FROM pg_roles WHERE rolname=api_role) THEN
            EXECUTE format('REVOKE ALL ON shelter.public_shelter_sync_control,shelter.public_shelter_sources FROM %I',api_role);
            EXECUTE format('REVOKE ALL ON FUNCTION shelter.refresh_public_shelters(uuid,text,jsonb),shelter.refresh_public_shelter_details(uuid) FROM %I',api_role);
        END IF;
    END LOOP;
END $$;

-- The former 1900-start query returned false-empty results. Restart only discovery
-- with the new three-month window; never replay registered/paid/completed jobs.
UPDATE shelter.public_import_control SET care_cursor='',page_no=1,scan_date=(now() AT TIME ZONE 'Asia/Seoul')::date,
    next_scan_at=now(),updated_at=now() WHERE singleton AND (lease_until IS NULL OR lease_until<now());
