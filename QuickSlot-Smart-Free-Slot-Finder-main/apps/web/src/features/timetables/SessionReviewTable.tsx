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

function normalizePerson(raw: string): string {
  return raw
    .replace(/\([^)]*$/g, "")
    .trim()
    .replace(/^(?:dr|mr|ms|mrs|prof|er)\.?\s+/i, "")
    .replace(/\./g, " ")
    .replace(/\s+/g, " ")
    .trim()
    .toUpperCase();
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
  const [quickPickSelections, setQuickPickSelections] = useState<
    Record<number, string[]>
  >({});
  const [quickPickCoTeach, setQuickPickCoTeach] = useState<
    Record<number, boolean>
  >({});
  const [quickPickBusy, setQuickPickBusy] = useState(false);
  const [quickPickMessage, setQuickPickMessage] = useState("");
  const [quickPickError, setQuickPickError] = useState("");
  const [quickPickSection, setQuickPickSection] = useState<string>("");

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

  const facultyByNormName = useMemo(() => {
    const map = new Map<string, { id: string; name: string }[]>();
    for (const f of faculty) {
      const norm = normalizePerson(f.name);
      if (!norm) continue;
      const list = map.get(norm) || [];
      list.push(f);
      map.set(norm, list);
    }
    return map;
  }, [faculty]);

  const quickPickSessions = useMemo(() => {
    return sessions
      .map((session, index) => ({ session, index }))
      .filter(({ session }) => {
        if (session.faculty_ids.length > 0) return false;
        const hint = session.source?.faculty_hint
          ? String(session.source.faculty_hint).trim()
          : "";
        return /[/,&]/.test(hint);
      })
      .map(({ session, index }) => {
        const hint = String(session.source?.faculty_hint || "");
        const parts = hint.split(/\s*\/\s*|\s*,\s*|\s*&\s*/);
        const candidates: { id: string; name: string }[] = [];
        for (const rawPart of parts) {
          const norm = normalizePerson(rawPart);
          if (!norm) continue;
          const matches = facultyByNormName.get(norm) || [];
          for (const m of matches) {
            if (!candidates.some((c) => c.id === m.id)) {
              candidates.push(m);
            }
          }
        }
        return { session, index, hint, candidates };
      });
  }, [sessions, facultyByNormName]);

  const quickPickSectionCounts = useMemo(() => {
    const counts = new Map<string, number>();
    for (const sec of sections) {
      counts.set(sec, 0);
    }
    for (const item of quickPickSessions) {
      const sec = String(item.session.section || "—").trim() || "—";
      counts.set(sec, (counts.get(sec) || 0) + 1);
    }
    return Array.from(counts.entries()).sort((a, b) => a[0].localeCompare(b[0]));
  }, [sections, quickPickSessions]);

  const filteredQuickPickSessions = useMemo(() => {
    if (!quickPickSection) return [];
    if (quickPickSection === "__ALL__") return quickPickSessions;
    return quickPickSessions.filter(
      ({ session }) =>
        (String(session.section || "—").trim() || "—") === quickPickSection,
    );
  }, [quickPickSessions, quickPickSection]);

  const toggleQuickPickCandidate = (
    rowIndex: number,
    facultyId: string,
    checked: boolean,
  ) => {
    setQuickPickError("");
    setQuickPickMessage("");
    setQuickPickSelections((prev) => {
      const current = prev[rowIndex] || [];
      const coTeach = Boolean(quickPickCoTeach[rowIndex]);
      if (!checked) {
        return {
          ...prev,
          [rowIndex]: current.filter((id) => id !== facultyId),
        };
      }
      if (!coTeach) {
        return { ...prev, [rowIndex]: [facultyId] };
      }
      return {
        ...prev,
        [rowIndex]: current.includes(facultyId)
          ? current
          : [...current, facultyId],
      };
    });
  };

  const confirmQuickPick = (rowIndex: number) => {
    const selectedIds = quickPickSelections[rowIndex] || [];
    if (selectedIds.length === 0) {
      setQuickPickError("Select a faculty candidate before confirming.");
      return;
    }
    const coTeach = Boolean(quickPickCoTeach[rowIndex]);
    if (selectedIds.length > 1 && !coTeach) {
      setQuickPickError(
        "Enable co-teaching confirmation before assigning multiple faculty.",
      );
      return;
    }

    setQuickPickBusy(true);
    setQuickPickError("");
    setQuickPickMessage("");
    try {
      const target = sessions[rowIndex];
      const tStart = time(target.start_time);
      const tEnd = time(target.end_time);
      for (let i = 0; i < sessions.length; i++) {
        if (i === rowIndex) continue;
        const other = sessions[i];
        if (other.weekday !== target.weekday) continue;
        const oStart = time(other.start_time);
        const oEnd = time(other.end_time);
        if (!(tStart < oEnd && oStart < tEnd)) continue;
        for (const fid of selectedIds) {
          if (other.faculty_ids.includes(fid)) {
            const fname = facultyById.get(fid) || fid;
            setQuickPickError(
              `Conflict: ${fname} is already assigned on ${days[other.weekday] || other.weekday} ${oStart}–${oEnd} (${other.section || "Section"} · ${other.subject}).`,
            );
            return;
          }
        }
      }

      update(rowIndex, {
        faculty_ids: selectedIds,
        source: { ...(target.source || {}), manual: true },
      });
      setQuickPickSelections((prev) => {
        const next = { ...prev };
        delete next[rowIndex];
        return next;
      });
      const assignedNames = selectedIds
        .map((id) => facultyById.get(id) || id)
        .join(", ");
      setQuickPickMessage(
        `Assigned ${assignedNames} to ${target.section || "Section"} ${target.subject} (${days[target.weekday] || target.weekday} ${tStart}–${tEnd}). Click Save review to persist.`,
      );
    } finally {
      setQuickPickBusy(false);
    }
  };

  return (
    <div className="review-table-wrap">
      {editable && quickPickSessions.length > 0 && (
        <details style={{ marginBottom: "0.75rem" }}>
          <summary style={{ cursor: "pointer", fontWeight: 600 }}>
            Faculty Candidate Quick-Pick ({quickPickSessions.length} unresolved
            slash-separated sessions)
          </summary>
          <p style={{ margin: "0.4rem 0" }}>
            <small>
              Candidates are listed in unselected state from the PDF{" "}
              <code>faculty_hint</code>. Select the actual instructor(s) and
              confirm; faculty overlap checks run before applying.
            </small>
          </p>
          {quickPickError && (
            <p role="alert" style={{ color: "#b91c1c", margin: "0.35rem 0" }}>
              <small>{quickPickError}</small>
            </p>
          )}
          {quickPickMessage && (
            <p role="status" style={{ color: "#047857", margin: "0.35rem 0" }}>
              <small>{quickPickMessage}</small>
            </p>
          )}
          <div
            style={{
              display: "flex",
              flexWrap: "wrap",
              gap: "0.75rem",
              alignItems: "center",
              margin: "0.5rem 0",
            }}
          >
            <label
              style={{
                display: "inline-flex",
                alignItems: "center",
                gap: "0.45rem",
                fontSize: "0.85rem",
              }}
            >
              <span>Section</span>
              <select
                aria-label="Quick-Pick section filter"
                value={quickPickSection}
                onChange={(e) => setQuickPickSection(e.target.value)}
              >
                <option value="">Select section…</option>
                <option value="__ALL__">
                  All sections ({quickPickSessions.length})
                </option>
                {quickPickSectionCounts.map(([sec, count]) => (
                  <option key={sec} value={sec}>
                    {sec} ({count})
                  </option>
                ))}
              </select>
            </label>
            {!quickPickSection && (
              <small style={{ opacity: 0.8 }}>
                Choose a section to review its unresolved sessions.
              </small>
            )}
          </div>
          {quickPickSection && filteredQuickPickSessions.length === 0 && (
            <p style={{ margin: "0.35rem 0" }}>
              <small>No unresolved slash-separated sessions in {quickPickSection}.</small>
            </p>
          )}
          {filteredQuickPickSessions.length > 0 && (
          <div style={{ overflowX: "auto", maxHeight: "24rem", overflowY: "auto" }}>
            <table
              className="data-table"
              style={{ fontSize: "0.85rem", width: "100%", borderCollapse: "collapse" }}
            >
              <thead>
                <tr>
                  <th>Section</th>
                  <th>Subject</th>
                  <th>Slot</th>
                  <th>Room</th>
                  <th>PDF faculty hint</th>
                  <th>Select candidate(s)</th>
                  <th>Confirm</th>
                </tr>
              </thead>
              <tbody>
                {filteredQuickPickSessions.map(({ session, index, hint, candidates }) => {
                  const selectedIds = quickPickSelections[index] || [];
                  const coTeach = Boolean(quickPickCoTeach[index]);
                  const roomObj = session.room_id
                    ? roomById.get(session.room_id)
                    : undefined;
                  const roomLabel = roomObj
                    ? `${roomObj.code} (${roomKindTag(roomObj.kind)})`
                    : session.room_id || "Unresolved";
                  const controlStyle = {
                    width: "16px",
                    height: "16px",
                    minWidth: "16px",
                    margin: 0,
                    padding: 0,
                    flexShrink: 0,
                  } as const;
                  const labelStyle = {
                    display: "inline-flex",
                    alignItems: "center",
                    gap: "0.45rem",
                    fontSize: "0.82rem",
                    lineHeight: 1.3,
                    cursor: "pointer",
                  } as const;
                  return (
                    <tr key={session.id || index}>
                      <td style={{ verticalAlign: "middle", whiteSpace: "nowrap" }}>
                        {session.section || "—"}
                      </td>
                      <td style={{ verticalAlign: "middle", whiteSpace: "nowrap" }}>
                        {session.subject}
                      </td>
                      <td style={{ verticalAlign: "middle", whiteSpace: "nowrap" }}>
                        {days[session.weekday] || session.weekday}{" "}
                        {time(session.start_time)}–{time(session.end_time)}
                      </td>
                      <td style={{ verticalAlign: "middle", whiteSpace: "nowrap" }}>
                        {roomLabel}
                      </td>
                      <td style={{ verticalAlign: "middle", minWidth: "11rem" }}>
                        <small>{hint}</small>
                      </td>
                      <td style={{ verticalAlign: "middle", padding: "0.45rem 0.5rem" }}>
                        {candidates.length === 0 ? (
                          <small>No directory match</small>
                        ) : (
                          <div
                            style={{
                              display: "flex",
                              flexDirection: "column",
                              gap: "0.35rem",
                            }}
                          >
                            {candidates.map((cand) => (
                              <label key={cand.id} style={labelStyle}>
                                <input
                                  type={coTeach ? "checkbox" : "radio"}
                                  name={`quick-pick-${index}`}
                                  style={controlStyle}
                                  checked={selectedIds.includes(cand.id)}
                                  onChange={(e) =>
                                    toggleQuickPickCandidate(
                                      index,
                                      cand.id,
                                      e.target.checked,
                                    )
                                  }
                                />
                                <span>{cand.name}</span>
                              </label>
                            ))}
                            {candidates.length > 1 && (
                              <label
                                style={{
                                  ...labelStyle,
                                  fontSize: "0.76rem",
                                  opacity: 0.85,
                                  marginTop: "0.15rem",
                                  paddingTop: "0.25rem",
                                  borderTop: "1px dashed rgba(128, 128, 128, 0.3)",
                                }}
                              >
                                <input
                                  type="checkbox"
                                  style={controlStyle}
                                  checked={coTeach}
                                  onChange={(e) => {
                                    const checked = e.target.checked;
                                    setQuickPickCoTeach((prev) => ({
                                      ...prev,
                                      [index]: checked,
                                    }));
                                    if (!checked && selectedIds.length > 1) {
                                      setQuickPickSelections((prev) => ({
                                        ...prev,
                                        [index]: [],
                                      }));
                                    }
                                  }}
                                />
                                <span>Confirm co-teaching</span>
                              </label>
                            )}
                          </div>
                        )}
                      </td>
                      <td style={{ verticalAlign: "middle", whiteSpace: "nowrap" }}>
                        <button
                          type="button"
                          className="button button-outline button-small"
                          style={{ whiteSpace: "nowrap" }}
                          disabled={quickPickBusy || selectedIds.length === 0}
                          onClick={() => confirmQuickPick(index)}
                        >
                          Confirm &amp; apply
                        </button>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          )}
        </details>
      )}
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
