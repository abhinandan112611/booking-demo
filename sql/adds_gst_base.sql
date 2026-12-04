-- ADDS Phase 4 prep: add the single config_rules row fare.gst_base (demo assumption, not official).
-- Additive and idempotent: one INSERT ... ON CONFLICT (key) DO NOTHING; nothing is updated or deleted.
-- Same key, value, note and needs_verify as the row in sql/adds_generate.sql (commit c2513c2).
-- Used instead of rerunning the generator, because the generator's run window follows current_date.
BEGIN;
INSERT INTO config_rules (key, value, note, needs_verify) VALUES
 ('fare.gst_base', 'base_plus_tatkal', 'DEMO ASSUMPTION: GST is charged on base fare plus Tatkal charge; not official', false)
ON CONFLICT (key) DO NOTHING;
COMMIT;
