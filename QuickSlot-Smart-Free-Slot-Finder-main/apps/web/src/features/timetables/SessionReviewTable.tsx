import { useMemo, useState } from "react";
import type { ImportSession, Room } from "../../lib/types";
import { roomKindTag, time } from "../../lib/format";
import { SelectField } from "../../components/SelectField";

const days = [
  "Monday",
  "Tuesday",
  "Wednesday",
  "Thursday",
  "Friday",
  "Saturday",
  "Sunday",
];

type FilterMode = "all" | "unresolved-room" | "unresolved-faculty";

interface Props {
  sessions: ImportSession[];
  rooms: Room[];
  faculty: { id: string; name: string }[];
  editable: boolean;
  update(index: number, patch: Partial<ImportSession>): void;
  onBulkUpdate?(indices: number[], patch: Partial<ImportSession>): void;
  onRemove(index: number): void;
}

export function SessionReviewTable({
  sessions,
  rooms,
  faculty,
  editable,
  update,
  onBulkUpdate,
  onRemove,
}: Props) {
  const [search, setSearch] = useState("");
  const [sectionFilter, setSectionFilter] = useState("all");
  const [filterMode, setFilterMode] = useState<FilterMode>("all");
  const [pageSize, setPageSize] = useState(25);
  const [page, setPage] = useState(0);
  const [openFacultyRow, setOpenFacultyRow] = useState<number | null>(null);
  const [facultyQuery, setFacultyQuery] = useState("");
  const [bulkSelections, setBulkSelections] = useState<Record<string, string>>({});

  const roomById = useMemo(
    () => new Map(rooms.map((r) => [r.id, r])),
    [rooms],
  );
  const facultyById = useMemo(
    () => new Map(faculty.map((f) => [f.id, f.name])),
    [faculty],
  );
  const roomOptions = useMemo(
    () => [
      { value: "", label: "Unresolved" },
      ...rooms.map((room) => ({
        value: room.id,
        label: `${room.code} (${roomKindTag(room.kind)})`,
      })),
    ],
    [rooms],
  );

  const sections = useMemo(() => {
    const set = new Set<string>();
    for (const s of sessions) {
      const sec = String(s.section || "").trim();
      if (sec) set.add(sec);
    }
    return Array.from(set).sort();
  }, [sessions]);

  const filteredEntries = useMemo(() => {
    const q = search.trim().toLowerCase();
    return sessions
      .map((session, index) => ({ session, index }))
      .filter(({ session }) => {
        if (sectionFilter !== "all") {
          const sec = String(session.section || "").trim();
          if (sec !== sectionFilter) return false;
        }
        if (filterMode === "unresolved-room" && session.room_id) return false;
        if (
          filterMode === "unresolved-faculty" &&
          session.faculty_ids.length > 0
        ) {
          return false;
        }
        if (!q) return true;
        const roomCode = session.room_id
          ? roomById.get(session.room_id)?.code?.toLowerCase() || ""
          : "";
        const sourceText = String(session.source?.text || "").toLowerCase();
        const section = String(session.section || "").toLowerCase();
        return (
          session.subject.toLowerCase().includes(q) ||
          roomCode.includes(q) ||
          sourceText.includes(q) ||
          section.includes(q)
        );
      });
  }, [sessions, search, sectionFilter, filterMode, roomById]);

  const totalPages = Math.max(1, Math.ceil(filteredEntries.length / pageSize));
  const safePage = Math.min(page, totalPages - 1);
  const pageEntries = filteredEntries.slice(
    safePage * pageSize,
    safePage * pageSize + pageSize,
  );

  const filteredFaculty = useMemo(() => {
    const fq = facultyQuery.trim().toLowerCase();
    if (!fq) return faculty;
    return faculty.filter((person) => person.name.toLowerCase().includes(fq));
  }, [faculty, facultyQuery]);

  const unresolvedRoomCount = useMemo(
    () => sessions.filter((s) => !s.room_id).length,
    [sessions],
  );
  const unresolvedFacultyCount = useMemo(
    () => sessions.filter((s) => s.faculty_ids.length === 0).length,
    [sessions],
  );

  const subjectSummary = useMemo(() => {
    const groups = new Map<
      string,
      {
        key: string;
        section: string;
        subject: string;
        indices: number[];
        resolvedCount: number;
        facultyNames: Set<string>;
        hint: string;
      }
    >();
    sessions.forEach((s, index) => {
      const sec = String(s.section || "Default").trim() || "Default";
      if (sectionFilter !== "all" && sec !== sectionFilter) return;
      const subj = s.subject.trim() || "(Untitled)";
      const key = `${sec}||${subj}`;
      let entry = groups.get(key);
      if (!entry) {
        entry = {
          key,
          section: sec,
          subject: subj,
          indices: [],
          resolvedCount: 0,
          facultyNames: new Set<string>(),
          hint: s.source?.faculty_hint ? String(s.source.faculty_hint) : "",
        };
        groups.set(key, entry);
      }
      entry.indices.push(index);
      if (s.faculty_ids.length > 0) {
        entry.resolvedCount += 1;
        for (const fid of s.faculty_ids) {
          entry.facultyNames.add(facultyById.get(fid) || fid);
        }
      }
      if (!entry.hint && s.source?.faculty_hint) {
        entry.hint = String(s.source.faculty_hint);
      }
    });
    return Array.from(groups.values());
  }, [sessions, facultyById, sectionFilter]);

  const applyBulkFaculty = (indices: number[], facultyId: string) => {
    if (!facultyId) return;
    if (onBulkUpdate) {
      onBulkUpdate(indices, { faculty_ids: [facultyId] });
    } else {
      for (const idx of indices) {
        update(idx, { faculty_ids: [facultyId] });
      }
    }
  };

  return (
    <div className="review-table-wrap">
      {subjectSummary.length > 0 && (
        <details style={{ marginBottom: "0.75rem" }}>
          <summary style={{ cursor: "pointer", fontWeight: 600 }}>
            Subject–faculty mapping summary ({subjectSummary.length} subject
            groups)
          </summary>
          <table
            className="data-table"
            style={{ marginTop: "0.5rem", fontSize: "0.875rem" }}
          >
            <thead>
              <tr>
                <th>Section</th>
                <th>Subject</th>
                <th>Assigned faculty</th>
                <th>PDF legend hint</th>
                <th>Sessions</th>
                {editable && <th>Bulk assign</th>}
              </tr>
            </thead>
            <tbody>
              {subjectSummary.map((row) => (
                <tr key={row.key}>
                  <td>{row.section}</td>
                  <td>{row.subject}</td>
                  <td>
                    {row.facultyNames.size > 0
                      ? Array.from(row.facultyNames).join(", ")
                      : "Unresolved"}
                    {row.resolvedCount > 0 &&
                      row.resolvedCount < row.indices.length &&
                      ` (${row.resolvedCount}/${row.indices.length})`}
                  </td>
                  <td>{row.hint || "—"}</td>
                  <td>{row.indices.length}</td>
                  {editable && (
                    <td>
                      <div style={{ display: "flex", gap: "0.35rem" }}>
                        <select
                          aria-label={`Bulk faculty for ${row.section} ${row.subject}`}
                          value={bulkSelections[row.key] || ""}
                          onChange={(e) =>
                            setBulkSelections((prev) => ({
                              ...prev,
                              [row.key]: e.target.value,
                            }))
                          }
                        >
                          <option value="">Select faculty…</option>
                          {faculty.map((f) => (
                            <option key={f.id} value={f.id}>
                              {f.name}
                            </option>
                          ))}
                        </select>
                        <button
                          type="button"
                          className="button button-outline button-small"
                          disabled={!bulkSelections[row.key]}
                          onClick={() => {
                            const targetIndices =
                              row.resolvedCount > 0 &&
                              row.resolvedCount < row.indices.length
                                ? row.indices.filter(
                                    (idx) =>
                                      sessions[idx].faculty_ids.length === 0,
                                  )
                                : row.indices;
                            applyBulkFaculty(
                              targetIndices,
                              bulkSelections[row.key],
                            );
                          }}
                        >
                          {row.resolvedCount > 0 &&
                          row.resolvedCount < row.indices.length
                            ? "Assign unresolved"
                            : "Apply"}
                        </button>
                      </div>
                    </td>
                  )}
                </tr>
              ))}
            </tbody>
          </table>
        </details>
      )}
      <div
        className="review-toolbar"
        style={{
          display: "flex",
          flexWrap: "wrap",
          gap: "0.75rem",
          alignItems: "center",
          marginBottom: "0.75rem",
        }}
      >
        <input
          type="search"
          aria-label="Filter sessions"
          placeholder="Search subject, room, section, or source..."
          value={search}
          onChange={(e) => {
            setSearch(e.target.value);
            setPage(0);
          }}
        />
        {sections.length > 0 && (
          <select
            aria-label="Section filter"
            value={sectionFilter}
            onChange={(e) => {
              setSectionFilter(e.target.value);
              setPage(0);
            }}
          >
            <option value="all">All sections ({sections.length})</option>
            {sections.map((sec) => (
              <option key={sec} value={sec}>
                Section {sec}
              </option>
            ))}
          </select>
        )}
        <select
          aria-label="Session filter"
          value={filterMode}
          onChange={(e) => {
            setFilterMode(e.target.value as FilterMode);
            setPage(0);
          }}
        >
          <option value="all">All sessions ({sessions.length})</option>
          <option value="unresolved-room">
            Unresolved rooms ({unresolvedRoomCount})
          </option>
          <option value="unresolved-faculty">
            Unresolved faculty ({unresolvedFacultyCount})
          </option>
        </select>
        <select
          aria-label="Rows per page"
          value={pageSize}
          onChange={(e) => {
            setPageSize(Number(e.target.value));
            setPage(0);
          }}
        >
          <option value={25}>25 / page</option>
          <option value={50}>50 / page</option>
          <option value={100}>100 / page</option>
        </select>
      </div>

      <table className="data-table review-table">
        <caption>
          Extracted sessions · {filteredEntries.length} matching (
          {sessions.length} total) · Page {safePage + 1} of {totalPages}
        </caption>
        <thead>
          <tr>
            <th>Day</th>
            <th>From</th>
            <th>Until</th>
            <th>Room</th>
            <th>Subject / session</th>
            <th>Faculty</th>
            <th>Source</th>
            <th>
              <span className="sr-only">Actions</span>
            </th>
          </tr>
        </thead>
        <tbody>
          {pageEntries.map(({ session, index: i }) => {
            const isPickerOpen = openFacultyRow === i;
            return (
              <tr key={session.id || i}>
                <td>
                  <SelectField
                    aria-label={`Day for row ${i + 1}`}
                    disabled={!editable}
                    value={String(session.weekday)}
                    onValueChange={(value) =>
                      update(i, { weekday: Number(value) })
                    }
                    options={days.map((day, d) => ({
                      value: String(d),
                      label: day,
                    }))}
                  />
                </td>
                <td>
                  <input
                    aria-label={`Start for row ${i + 1}`}
                    disabled={!editable}
                    type="time"
                    value={time(session.start_time)}
                    onChange={(e) => update(i, { start_time: e.target.value })}
                  />
                </td>
                <td>
                  <input
                    aria-label={`End for row ${i + 1}`}
                    disabled={!editable}
                    type="time"
                    value={time(session.end_time)}
                    onChange={(e) => update(i, { end_time: e.target.value })}
                  />
                </td>
                <td>
                  <SelectField
                    aria-label={`Room for row ${i + 1}`}
                    disabled={!editable}
                    value={session.room_id || ""}
                    onValueChange={(value) =>
                      update(i, { room_id: value || null })
                    }
                    options={roomOptions}
                  />
                </td>
                <td>
                  <input
                    aria-label={`Subject for row ${i + 1}`}
                    disabled={!editable}
                    value={session.subject}
                    onChange={(e) => update(i, { subject: e.target.value })}
                  />
                </td>
                <td>
                  <div
                    className="faculty-choices"
                    role="group"
                    aria-label={`Faculty for row ${i + 1}`}
                  >
                    <div
                      style={{
                        display: "flex",
                        flexWrap: "wrap",
                        gap: "0.25rem",
                        alignItems: "center",
                      }}
                    >
                      {session.faculty_ids.map((fid) => (
                        <span
                          key={fid}
                          style={{
                            display: "inline-flex",
                            alignItems: "center",
                            gap: "0.25rem",
                            padding: "0.125rem 0.4rem",
                            borderRadius: "999px",
                            border: "1px solid currentColor",
                            fontSize: "0.75rem",
                          }}
                        >
                          {facultyById.get(fid) || fid}
                          {editable && (
                            <button
                              type="button"
                              aria-label={`Remove ${facultyById.get(fid) || fid}`}
                              onClick={() =>
                                update(i, {
                                  faculty_ids: session.faculty_ids.filter(
                                    (id) => id !== fid,
                                  ),
                                })
                              }
                              style={{
                                background: "none",
                                border: "none",
                                cursor: "pointer",
                                padding: 0,
                                font: "inherit",
                              }}
                            >
                              ×
                            </button>
                          )}
                        </span>
                      ))}
                      {editable && (
                        <button
                          type="button"
                          className="text-link"
                          onClick={() => {
                            setOpenFacultyRow(isPickerOpen ? null : i);
                            setFacultyQuery("");
                          }}
                        >
                          {isPickerOpen
                            ? "Close"
                            : session.faculty_ids.length
                              ? "Edit"
                              : "+ Assign"}
                        </button>
                      )}
                      {!editable && !session.faculty_ids.length && (
                        <span>Unassigned</span>
                      )}
                    </div>
                    {isPickerOpen && editable && (
                      <div
                        style={{
                          marginTop: "0.4rem",
                          padding: "0.5rem",
                          border: "1px solid #d1d5db",
                          borderRadius: "0.375rem",
                          maxHeight: "12rem",
                          overflowY: "auto",
                        }}
                      >
                        <input
                          type="search"
                          aria-label={`Search faculty for row ${i + 1}`}
                          placeholder="Search faculty..."
                          value={facultyQuery}
                          onChange={(e) => setFacultyQuery(e.target.value)}
                          style={{ width: "100%", marginBottom: "0.4rem" }}
                        />
                        {filteredFaculty.map((person) => (
                          <label
                            key={person.id}
                            style={{ display: "block", fontSize: "0.85rem" }}
                          >
                            <input
                              type="checkbox"
                              checked={session.faculty_ids.includes(person.id)}
                              onChange={(event) =>
                                update(i, {
                                  faculty_ids: event.target.checked
                                    ? [...session.faculty_ids, person.id]
                                    : session.faculty_ids.filter(
                                        (id) => id !== person.id,
                                      ),
                                })
                              }
                            />{" "}
                            {person.name}
                          </label>
                        ))}
                        {!filteredFaculty.length && (
                          <span>No matching faculty</span>
                        )}
                      </div>
                    )}
                  </div>
                </td>
                <td>
                  <small className="source-text">
                    {String(
                      session.source?.text ||
                        (session.source?.page
                          ? `Page ${session.source.page}`
                          : "Manual entry"),
                    )}
                  </small>
                </td>
                <td>
                  {editable && (
                    <button
                      className="text-link"
                      aria-label={`Remove row ${i + 1}`}
                      onClick={() => onRemove(i)}
                    >
                      Remove
                    </button>
                  )}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>

      {totalPages > 1 && (
        <div
          style={{
            display: "flex",
            gap: "0.75rem",
            alignItems: "center",
            justifyContent: "flex-end",
            marginTop: "0.75rem",
          }}
        >
          <button
            type="button"
            className="button button-outline button-small"
            disabled={safePage === 0}
            onClick={() => setPage((p) => Math.max(0, p - 1))}
          >
            Previous
          </button>
          <span>
            Page {safePage + 1} of {totalPages}
          </span>
          <button
            type="button"
            className="button button-outline button-small"
            disabled={safePage >= totalPages - 1}
            onClick={() => setPage((p) => Math.min(totalPages - 1, p + 1))}
          >
            Next
          </button>
        </div>
      )}
    </div>
  );
}
