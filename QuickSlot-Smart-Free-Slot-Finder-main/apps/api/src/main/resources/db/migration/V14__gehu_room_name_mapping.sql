-- V14: GEHU CSE Room Name Mapping (ROOM-CHART.pdf)
-- Additive migration: preserves all existing room IDs, bookings, closures, and references.

ALTER TABLE rooms
  ADD COLUMN IF NOT EXISTS canonical_room_id varchar(36) REFERENCES rooms(id);

CREATE INDEX IF NOT EXISTS idx_rooms_canonical ON rooms(canonical_room_id);

CREATE TABLE IF NOT EXISTS room_aliases (
    id varchar(36) PRIMARY KEY,
    campus_id varchar(80) NOT NULL DEFAULT 'gehu-hill-dehradun',
    room_id varchar(36) NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    alias_code varchar(80) NOT NULL,
    alias_kind varchar(24) NOT NULL,
    source varchar(64) NOT NULL DEFAULT 'ROOM-CHART.pdf',
    UNIQUE (campus_id, alias_code, alias_kind)
);

CREATE INDEX IF NOT EXISTS idx_room_aliases_room ON room_aliases(room_id);

-- Insert ROOM-CHART.pdf rooms that are not yet in the room register
INSERT INTO rooms (id, code, kind, building, capacity, campus_id, department, active, source_label, floor, has_projector, has_ac, has_audio, verified)
VALUES
  ('room-rr-g', 'RR-G', 'CLASSROOM', 'CS Block', 60, 'gehu-hill-dehradun', 'CS', true, 'ROOM-CHART.pdf', 'Ground floor', true, true, false, true),
  ('room-529', '529', 'LT', 'CS Block', 200, 'gehu-hill-dehradun', 'CS', true, 'ROOM-CHART.pdf', 'Fifth floor', true, true, true, true),
  ('room-009', '009', 'LAB', 'CS Block', 40, 'gehu-hill-dehradun', 'CS', true, 'ROOM-CHART.pdf', 'Ground floor', true, true, false, true),
  ('room-209', '209', 'LAB', 'CS Block', 40, 'gehu-hill-dehradun', 'CS', true, 'ROOM-CHART.pdf', 'Second floor', true, true, false, true),
  ('room-121', '121', 'LAB', 'CS Block', 40, 'gehu-hill-dehradun', 'CS', true, 'ROOM-CHART.pdf', 'First floor', true, true, false, true),
  ('room-302-a', '302-A', 'LAB', 'CS Block', 40, 'gehu-hill-dehradun', 'CS', true, 'ROOM-CHART.pdf', 'Third floor', true, true, false, true),
  ('room-302-b', '302-B', 'LAB', 'CS Block', 40, 'gehu-hill-dehradun', 'CS', true, 'ROOM-CHART.pdf', 'Third floor', true, true, false, true)
ON CONFLICT (campus_id, building, code, kind) DO NOTHING;

INSERT INTO allocations (user_id, room_id)
SELECT u.id, r.id
FROM users u
CROSS JOIN rooms r
WHERE u.role IN ('COORDINATOR', 'ADMIN')
  AND r.id IN ('room-rr-g', 'room-529', 'room-009', 'room-209', 'room-121', 'room-302-a', 'room-302-b')
ON CONFLICT (user_id, room_id) DO NOTHING;

-- Link old/new room pairs to one canonical room identity and populate room_aliases
DO $$
DECLARE
  mapping record;
  v_new_id varchar(36);
  v_old_id varchar(36);
  v_canon_id varchar(36);
BEGIN
  FOR mapping IN
    SELECT * FROM (VALUES
      -- Classrooms
      ('CR 104', '017', 'CLASSROOM'),
      ('CR 201', '113', 'CLASSROOM'),
      ('CR 202', '114', 'CLASSROOM'),
      ('CR 203', '115', 'CLASSROOM'),
      ('CR 204', '116', 'CLASSROOM'),
      ('CR 205', '117', 'CLASSROOM'),
      ('CR 206', '123', 'CLASSROOM'),
      ('CR 207', '107', 'CLASSROOM'),
      ('RR-G', 'RR-G', 'CLASSROOM'),
      -- LTs
      ('LT 201', '124', 'LT'),
      ('LT 202', '106', 'LT'),
      ('LT 301', '224', 'LT'),
      ('LT 302', '206', 'LT'),
      ('NEW AUDI', '529', 'LT'),
      -- Labs
      ('LAB 1', '009', 'LAB'),
      ('LAB 3', '209', 'LAB'),
      ('LAB 9', '121', 'LAB'),
      ('UBUNTU LAB 1', '002-A', 'LAB'),
      ('UBUNTU LAB 2', '002-B', 'LAB'),
      ('TCL 1', '102-A', 'LAB'),
      ('TCL 2', '102-B', 'LAB'),
      ('LAB 11', '302-A', 'LAB'),
      ('LAB 12', '302-B', 'LAB')
    ) AS t(old_code, new_code, room_kind)
  LOOP
    SELECT id INTO v_new_id
    FROM rooms
    WHERE campus_id = 'gehu-hill-dehradun'
      AND UPPER(code) = UPPER(mapping.new_code)
      AND UPPER(kind) = UPPER(mapping.room_kind)
      AND canonical_room_id IS NULL
    LIMIT 1;

    SELECT id INTO v_old_id
    FROM rooms
    WHERE campus_id = 'gehu-hill-dehradun'
      AND UPPER(code) = UPPER(mapping.old_code)
      AND UPPER(kind) = UPPER(mapping.room_kind)
      AND canonical_room_id IS NULL
    LIMIT 1;

    IF v_new_id IS NOT NULL AND v_old_id IS NOT NULL AND v_new_id <> v_old_id THEN
      UPDATE rooms
      SET canonical_room_id = v_new_id,
          active = false
      WHERE id = v_old_id;
      v_canon_id := v_new_id;
    ELSIF v_new_id IS NOT NULL THEN
      v_canon_id := v_new_id;
    ELSE
      v_canon_id := v_old_id;
    END IF;

    IF v_canon_id IS NOT NULL THEN
      INSERT INTO room_aliases (id, campus_id, room_id, alias_code, alias_kind, source)
      VALUES (
        md5('gehu-hill-dehradun:' || UPPER(mapping.old_code) || ':' || UPPER(mapping.room_kind)),
        'gehu-hill-dehradun',
        v_canon_id,
        UPPER(mapping.old_code),
        UPPER(mapping.room_kind),
        'ROOM-CHART.pdf'
      )
      ON CONFLICT (campus_id, alias_code, alias_kind) DO NOTHING;

      INSERT INTO room_aliases (id, campus_id, room_id, alias_code, alias_kind, source)
      VALUES (
        md5('gehu-hill-dehradun:' || UPPER(mapping.new_code) || ':' || UPPER(mapping.room_kind)),
        'gehu-hill-dehradun',
        v_canon_id,
        UPPER(mapping.new_code),
        UPPER(mapping.room_kind),
        'ROOM-CHART.pdf'
      )
      ON CONFLICT (campus_id, alias_code, alias_kind) DO NOTHING;
    END IF;
  END LOOP;
END $$;
