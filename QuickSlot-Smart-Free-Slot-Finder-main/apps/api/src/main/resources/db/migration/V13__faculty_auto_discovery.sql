-- V13: Faculty auto-discovery metadata and verification status

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS verification_status varchar(24) NOT NULL DEFAULT 'VERIFIED'
    CHECK (verification_status IN ('PENDING', 'VERIFIED'));

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS normalized_name varchar(160) NOT NULL DEFAULT '';

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS initials varchar(16) NOT NULL DEFAULT '';

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS source varchar(32) NOT NULL DEFAULT 'DIRECTORY';

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS discovered_subjects jsonb NOT NULL DEFAULT '[]';

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS discovered_sections jsonb NOT NULL DEFAULT '[]';

ALTER TABLE timetable_faculty
  ADD COLUMN IF NOT EXISTS created_at timestamptz NOT NULL DEFAULT now();

CREATE INDEX IF NOT EXISTS idx_timetable_faculty_campus_norm
  ON timetable_faculty(campus_id, normalized_name);
