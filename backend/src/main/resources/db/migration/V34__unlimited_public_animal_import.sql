-- User-requested whole-catalog generation: 0 explicitly means no daily admission cap.
ALTER TABLE shelter.public_import_control DROP CONSTRAINT public_import_control_daily_limit_check;
ALTER TABLE shelter.public_import_control ADD CONSTRAINT public_import_control_daily_limit_check
    CHECK(daily_limit BETWEEN 0 AND 50);
ALTER TABLE shelter.public_import_control ALTER COLUMN daily_limit SET DEFAULT 0;
ALTER TABLE shelter.public_import_control DROP CONSTRAINT public_import_control_page_no_check;
ALTER TABLE shelter.public_import_control ADD CONSTRAINT public_import_control_page_no_check
    CHECK(page_no BETWEEN 1 AND 107374182);
-- Restart discovery from the first approved public shelter with the whole protection range.
-- Preserve enable/permission/circuit state, paid receipts, leases, items and saved images.
UPDATE shelter.public_import_control SET daily_limit=0,care_cursor='',page_no=1,
    scan_date=(now() AT TIME ZONE 'Asia/Seoul')::date,next_scan_at=now(),updated_at=now();
INSERT INTO shelter.public_import_events(stage,code) VALUES('CONTROL','IMPORT_DAILY_LIMIT_REMOVED');
