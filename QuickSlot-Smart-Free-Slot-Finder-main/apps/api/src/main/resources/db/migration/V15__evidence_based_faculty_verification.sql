-- V15: Evidence-based faculty verification (TIMETABLE_CONFIRMED state and evidence metadata)
-- Additive migration: preserves all existing VERIFIED records, faculty mappings, and audit history.

DO $$
DECLARE
  c_name text;
  target_rel oid := to_regclass('timetable_faculty');
BEGIN
  IF target_rel IS NOT NULL THEN
    FOR c_name IN
      SELECT con.conname
      FROM pg_constraint con
      JOIN pg_attribute att ON att.attrelid = con.conrelid AND att.attnum = ANY(con.conkey)
      WHERE con.conrelid = target_rel
        AND con.contype = 'c'
        AND att.attname = 'verification_status'
    LOOP
      EXECUTE format('ALTER TABLE timetable_faculty DROP CONSTRAINT IF EXISTS %I', c_name);
    END LOOP;
  END IF;
END $$;

ALTER TABLE timetable_faculty
  ADD CONSTRAINT timetable_faculty_verification_status_check
  CHECK (verification_status IN ('PENDING', 'TIMETABLE_CONFIRMED', 'VERIFIED'));

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS evidence_sources jsonb NOT NULL DEFAULT '[]';

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS verification_reason varchar(255) NOT NULL DEFAULT '';

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS evidence_confirmed_at timestamptz;

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS evidence_confirmed_by varchar(36) REFERENCES users(id) ON DELETE SET NULL;

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS verified_at timestamptz;

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS verified_by varchar(36) REFERENCES users(id) ON DELETE SET NULL;

UPDATE timetable_faculty
SET verification_reason = 'Existing verified directory record'
WHERE verification_status = 'VERIFIED'
  AND verification_reason = '';
