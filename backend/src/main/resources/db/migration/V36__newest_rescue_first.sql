-- Preserve the active work/lease/receipts; only restart discovery in date order.
ALTER TABLE shelter.public_import_control
    ADD COLUMN scan_anchor date NOT NULL DEFAULT (now() AT TIME ZONE 'Asia/Seoul')::date,
    ADD COLUMN next_priority_refresh_at timestamptz NOT NULL DEFAULT now();
UPDATE shelter.public_import_control
SET scan_anchor=(now() AT TIME ZONE 'Asia/Seoul')::date,
    scan_date=(now() AT TIME ZONE 'Asia/Seoul')::date,
    page_no=1,care_cursor='',next_scan_at=now(),
    next_priority_refresh_at=now()+interval '6 hours';
CREATE INDEX public_import_newest_rescue
    ON shelter.public_import_items ((source_record->>'happenDt') DESC NULLS LAST,created_at,animal_id)
    WHERE stage='DISCOVERED';
