import { useMemo, useState, type FormEvent } from "react";
import { api } from "../../lib/api";
import type {
  FacultyDirectoryEntry,
  FacultyResolutionCandidates,
} from "../../lib/types";
import { ErrorText } from "../../components/ui";

type StatusFilter =
  | "ALL"
  | "PENDING"
  | "TIMETABLE_CONFIRMED"
  | "VERIFIED"
  | "AMBIGUOUS";

function phoneticKey(name: string): string {
  return name
    .trim()
    .replace(/^(?:dr|mr|ms|mrs|prof|er)\.?\s+/i, "")
    .toUpperCase()
    .replace(/CHOU/g, "CHAU")
    .replace(/EE/g, "I")
    .replace(/OO/g, "U")
    .replace(/AA/g, "A")
    .replace(/[^A-Z0-9]+/g, " ")
    .trim();
}

export function FacultyDirectory({
  faculty,
  onCreated,
  onUpdated,
  onMapped,
  onBulkConfirmed,
}: {
  faculty: FacultyDirectoryEntry[];
  onCreated(person: FacultyDirectoryEntry): void;
  onUpdated?(person: FacultyDirectoryEntry): void;
  onMapped?(removedId: string, target: FacultyDirectoryEntry): void;
  onBulkConfirmed?(nextFaculty: FacultyDirectoryEntry[]): void;
}) {
  const [error, setError] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);
  const [search, setSearch] = useState("");
  const [statusFilter, setStatusFilter] = useState<StatusFilter>("ALL");
  const [page, setPage] = useState(0);
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editName, setEditName] = useState("");
  const [mappingId, setMappingId] = useState<string | null>(null);
  const [mapTargetId, setMapTargetId] = useState("");
  const [resolving, setResolving] =
    useState<FacultyResolutionCandidates | null>(null);
  const [resolveUserId, setResolveUserId] = useState("");
  const [resolveNotes, setResolveNotes] = useState("");
  const [notice, setNotice] = useState("");
  const pageSize = 10;

  const pendingCount = useMemo(
    () => faculty.filter((f) => f.verification_status === "PENDING").length,
    [faculty],
  );
  const confirmedCount = useMemo(
    () =>
      faculty.filter((f) => f.verification_status === "TIMETABLE_CONFIRMED")
        .length,
    [faculty],
  );
  const verifiedCount = useMemo(
    () =>
      faculty.filter(
        (f) => !f.verification_status || f.verification_status === "VERIFIED",
      ).length,
    [faculty],
  );
  const bulkEligibleCount = useMemo(
    () =>
      faculty.filter(
        (f) =>
          f.verification_status === "PENDING" &&
          f.mapping_status !== "AMBIGUOUS" &&
          ((f.discovered_subjects || []).length > 0 ||
            (f.evidence_sources || []).length > 0),
      ).length,
    [faculty],
  );

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return faculty.filter((person) => {
      if (
        statusFilter === "PENDING" &&
        person.verification_status !== "PENDING"
      ) {
        return false;
      }
      if (
        statusFilter === "TIMETABLE_CONFIRMED" &&
        person.verification_status !== "TIMETABLE_CONFIRMED"
      ) {
        return false;
      }
      if (
        statusFilter === "VERIFIED" &&
        person.verification_status !== "VERIFIED" &&
        Boolean(person.verification_status)
      ) {
        return false;
      }
      if (statusFilter === "AMBIGUOUS" && person.mapping_status !== "AMBIGUOUS") {
        return false;
      }
      if (!q) return true;
      const subjects = (person.discovered_subjects || []).join(" ").toLowerCase();
      const sections = (person.discovered_sections || []).join(" ").toLowerCase();
      const evidence = (person.evidence_sources || []).join(" ").toLowerCase();
      const reason = (person.verification_reason || "").toLowerCase();
      return (
        person.name.toLowerCase().includes(q) ||
        person.id.toLowerCase().includes(q) ||
        (person.initials || "").toLowerCase().includes(q) ||
        subjects.includes(q) ||
        sections.includes(q) ||
        evidence.includes(q) ||
        reason.includes(q)
      );
    });
  }, [faculty, search, statusFilter]);

  const totalPages = Math.max(1, Math.ceil(filtered.length / pageSize));
  const safePage = Math.min(page, totalPages - 1);
  const pageItems = filtered.slice(
    safePage * pageSize,
    safePage * pageSize + pageSize,
  );

  const create = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const form = event.currentTarget;
    const data = new FormData(form);
    setBusy(true);
    setError(null);
    try {
      const person = await api.createFaculty(
        String(data.get("id")).trim(),
        String(data.get("name")).trim(),
      );
      onCreated(person);
      form.reset();
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  };

  const verifyOrSave = async (
    id: string,
    payload: {
      name?: string;
      verification_status?: "PENDING" | "TIMETABLE_CONFIRMED" | "VERIFIED";
    },
  ) => {
    setBusy(true);
    setError(null);
    setNotice("");
    try {
      const updated = await api.updateFaculty(id, payload);
      setEditingId(null);
      if (onUpdated) onUpdated(updated);
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  };

  const bulkConfirm = async () => {
    setBusy(true);
    setError(null);
    setNotice("");
    try {
      const res = await api.bulkConfirmFaculty();
      setNotice(
        `Confirmed ${res.confirmed_count} unambiguous faculty record(s) as TIMETABLE_CONFIRMED` +
          (res.skipped_ids.length > 0
            ? `; ${res.skipped_ids.length} skipped for manual review.`
            : "."),
      );
      if (onBulkConfirmed) onBulkConfirmed(res.faculty);
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  };

  const mapToExisting = async (sourceId: string, targetId: string) => {
    if (!targetId) return;
    setBusy(true);
    setError(null);
    try {
      const updatedTarget = await api.mapFaculty(sourceId, targetId);
      setMappingId(null);
      setMapTargetId("");
      if (onMapped) onMapped(sourceId, updatedTarget);
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  };

  const verifiedTargets = useMemo(
    () => faculty.filter((f) => f.verification_status !== "PENDING"),
    [faculty],
  );

  const potentialDuplicates = useMemo(() => {
    const groups = new Map<string, FacultyDirectoryEntry[]>();
    for (const f of faculty) {
      const key = phoneticKey(f.name);
      if (!key) continue;
      const list = groups.get(key) || [];
      list.push(f);
      groups.set(key, list);
    }
    const pairs: {
      source: FacultyDirectoryEntry;
      target: FacultyDirectoryEntry;
    }[] = [];
    for (const list of groups.values()) {
      if (list.length < 2) continue;
      const sorted = [...list].sort((a, b) => {
        const aVer = a.verification_status === "VERIFIED" ? 0 : 1;
        const bVer = b.verification_status === "VERIFIED" ? 0 : 1;
        return aVer - bVer;
      });
      const target = sorted[0];
      for (let i = 1; i < sorted.length; i++) {
        pairs.push({ source: sorted[i], target });
      }
    }
    return pairs;
  }, [faculty]);

  const duplicateSourceIds = useMemo(
    () => new Set(potentialDuplicates.map((p) => p.source.id)),
    [potentialDuplicates],
  );

  const openResolveAmbiguous = async (id: string) => {
    setBusy(true);
    setError(null);
    try {
      const data = await api.facultyCandidates(id);
      setResolving(data);
      setResolveUserId("");
      setResolveNotes("");
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  };

  const submitResolveAmbiguous = async (targetStatus: "UNMAPPED" | "MAPPED") => {
    if (!resolving) return;
    setBusy(true);
    setError(null);
    try {
      const updated = await api.resolveFacultyMapping(resolving.faculty.id, {
        target_status: targetStatus,
        user_id: targetStatus === "MAPPED" ? resolveUserId : undefined,
        notes: resolveNotes.trim() || undefined,
      });
      setResolving(null);
      if (onUpdated) onUpdated(updated);
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  };

  return (
    <details className="faculty-directory" open={pendingCount > 0}>
      <summary>
        Faculty directory ({faculty.length})
        {pendingCount > 0 ? ` · ${pendingCount} pending verification` : ""} ·
        manage &amp; add teachers
      </summary>
      <p>
        Faculty records separate timetable evidence (<strong>PENDING</strong>{" "}
        &rarr; <strong>TIMETABLE_CONFIRMED</strong>) from institutional
        verification (<strong>VERIFIED</strong>) and account mapping, without
        creating login accounts.
      </p>

      {!!error && <ErrorText error={error} />}
      {notice && (
        <p role="status">
          <small>{notice}</small>
        </p>
      )}
      {potentialDuplicates.length > 0 && (
        <div
          role="region"
          aria-label="Potential duplicate faculty spellings"
          style={{
            border: "1px solid #f59e0b",
            borderRadius: "0.375rem",
            padding: "0.5rem 0.75rem",
            marginBottom: "0.75rem",
          }}
        >
          <small>
            <strong>Potential spelling duplicate(s) detected</strong> (not
            merged automatically):
          </small>
          <ul style={{ margin: "0.35rem 0 0", paddingLeft: "1.1rem" }}>
            {potentialDuplicates.map(({ source, target }) => (
              <li key={`${source.id}->${target.id}`} style={{ fontSize: "0.85rem" }}>
                <strong>{source.name}</strong> ({source.id}) &harr;{" "}
                <strong>{target.name}</strong> ({target.id}){" "}
                <button
                  type="button"
                  className="text-link"
                  disabled={busy}
                  onClick={() => {
                    setSearch(phoneticKey(source.name).split(" ")[0] || "");
                    setStatusFilter("ALL");
                    setMappingId(source.id);
                    setMapTargetId(target.id);
                  }}
                >
                  Review &amp; merge
                </button>
              </li>
            ))}
          </ul>
        </div>
      )}

      <div
        style={{
          display: "flex",
          flexWrap: "wrap",
          gap: "0.5rem",
          marginBottom: "0.75rem",
          alignItems: "center",
        }}
      >
        <input
          type="search"
          aria-label="Search faculty directory"
          placeholder="Search name, ID, initials, subject, or section..."
          value={search}
          onChange={(e) => {
            setSearch(e.target.value);
            setPage(0);
          }}
        />
        <select
          aria-label="Filter faculty status"
          value={statusFilter}
          onChange={(e) => {
            setStatusFilter(e.target.value as StatusFilter);
            setPage(0);
          }}
        >
          <option value="ALL">All ({faculty.length})</option>
          <option value="PENDING">Pending ({pendingCount})</option>
          <option value="TIMETABLE_CONFIRMED">
            Timetable confirmed ({confirmedCount})
          </option>
          <option value="VERIFIED">Verified ({verifiedCount})</option>
          <option value="AMBIGUOUS">Ambiguous</option>
        </select>
        {bulkEligibleCount > 0 && (
          <button
            type="button"
            className="button button-outline button-small"
            disabled={busy}
            onClick={bulkConfirm}
          >
            Confirm unambiguous evidence ({bulkEligibleCount})
          </button>
        )}
      </div>

      {pageItems.length > 0 && (
        <div style={{ overflowX: "auto", marginBottom: "0.75rem" }}>
          <table className="data-table" style={{ fontSize: "0.85rem" }}>
            <thead>
              <tr>
                <th>Name</th>
                <th>Initials</th>
                <th>Status</th>
                <th>Evidence &amp; subjects</th>
                <th>Sections</th>
                <th>Actions</th>
              </tr>
            </thead>
            <tbody>
              {pageItems.map((person) => {
                const isEditing = editingId === person.id;
                const isPending = person.verification_status === "PENDING";
                const isConfirmed =
                  person.verification_status === "TIMETABLE_CONFIRMED";
                return (
                  <tr key={person.id}>
                    <td>
                      {isEditing ? (
                        <input
                          aria-label={`Edit name for ${person.name}`}
                          value={editName}
                          onChange={(e) => setEditName(e.target.value)}
                        />
                      ) : (
                        <>
                          <strong>{person.name}</strong>
                          <div>
                            <small>{person.id}</small>
                          </div>
                        </>
                      )}
                    </td>
                    <td>{person.initials || "—"}</td>
                    <td>
                      <span>
                        {person.verification_status || "VERIFIED"}
                        {person.mapping_status === "MAPPED"
                          ? " · MAPPED"
                          : person.mapping_status === "AMBIGUOUS"
                            ? " · AMBIGUOUS"
                            : " · UNMAPPED"}
                      </span>
                      {person.verification_reason && (
                        <div>
                          <small>{person.verification_reason}</small>
                        </div>
                      )}
                    </td>
                    <td>
                      <div>
                        {(person.discovered_subjects || []).length > 0
                          ? person.discovered_subjects!.join(", ")
                          : "—"}
                      </div>
                      {(person.evidence_sources || []).length > 0 && (
                        <div>
                          <small>
                            PDF: {person.evidence_sources!.join(", ")}
                          </small>
                        </div>
                      )}
                    </td>
                    <td>
                      {(person.discovered_sections || []).length > 0
                        ? person.discovered_sections!.join(", ")
                        : "—"}
                    </td>
                    <td>
                      <div style={{ display: "flex", gap: "0.35rem", flexWrap: "wrap" }}>
                        {isPending && (
                          <button
                            type="button"
                            className="button button-outline button-small"
                            disabled={busy}
                            onClick={() =>
                              verifyOrSave(person.id, {
                                verification_status: "TIMETABLE_CONFIRMED",
                              })
                            }
                          >
                            Confirm evidence
                          </button>
                        )}
                        {(isPending || isConfirmed) && (
                          <button
                            type="button"
                            className="button button-outline button-small"
                            disabled={busy}
                            onClick={() =>
                              verifyOrSave(person.id, {
                                verification_status: "VERIFIED",
                              })
                            }
                          >
                            Verify
                          </button>
                        )}
                        {person.mapping_status === "AMBIGUOUS" && (
                          <button
                            type="button"
                            className="button button-outline button-small"
                            disabled={busy}
                            onClick={() => openResolveAmbiguous(person.id)}
                          >
                            Resolve ambiguous
                          </button>
                        )}
                        {(isPending || duplicateSourceIds.has(person.id)) &&
                          verifiedTargets.length > 0 && (
                          mappingId === person.id ? (
                            <>
                              <select
                                aria-label={`Map ${person.name} to existing faculty`}
                                value={mapTargetId}
                                onChange={(e) => setMapTargetId(e.target.value)}
                              >
                                <option value="">Select existing…</option>
                                {verifiedTargets
                                  .filter((t) => t.id !== person.id)
                                  .map((t) => (
                                    <option key={t.id} value={t.id}>
                                      {t.name}
                                    </option>
                                  ))}
                              </select>
                              <button
                                type="button"
                                className="button button-outline button-small"
                                disabled={busy || !mapTargetId}
                                onClick={() => mapToExisting(person.id, mapTargetId)}
                              >
                                Map
                              </button>
                              <button
                                type="button"
                                className="text-link"
                                disabled={busy}
                                onClick={() => {
                                  setMappingId(null);
                                  setMapTargetId("");
                                }}
                              >
                                Cancel
                              </button>
                            </>
                          ) : (
                            <button
                              type="button"
                              className="text-link"
                              disabled={busy}
                              onClick={() => {
                                setMappingId(person.id);
                                setMapTargetId("");
                              }}
                            >
                              Map to existing
                            </button>
                          )
                        )}
                        {isEditing ? (
                          <>
                            <button
                              type="button"
                              className="button button-outline button-small"
                              disabled={busy || !editName.trim()}
                              onClick={() =>
                                verifyOrSave(person.id, {
                                  name: editName.trim(),
                                })
                              }
                            >
                              Save
                            </button>
                            <button
                              type="button"
                              className="text-link"
                              disabled={busy}
                              onClick={() => setEditingId(null)}
                            >
                              Cancel
                            </button>
                          </>
                        ) : (
                          <button
                            type="button"
                            className="text-link"
                            disabled={busy}
                            onClick={() => {
                              setEditingId(person.id);
                              setEditName(person.name);
                            }}
                          >
                            Edit
                          </button>
                        )}
                      </div>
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
                gap: "0.5rem",
                justifyContent: "flex-end",
                alignItems: "center",
                marginTop: "0.5rem",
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
      )}

      {resolving && (
        <div
          role="region"
          aria-label="Resolve ambiguous faculty mapping"
          style={{
            border: "1px solid #d1d5db",
            borderRadius: "0.5rem",
            padding: "0.75rem",
            marginBottom: "0.75rem",
          }}
        >
          <strong>
            Resolve ambiguous mapping: {resolving.faculty.name} (
            {resolving.faculty.id})
          </strong>
          {resolving.mapping_notes && (
            <p style={{ margin: "0.35rem 0" }}>
              <small>{resolving.mapping_notes}</small>
            </p>
          )}
          <div style={{ margin: "0.5rem 0" }}>
            <small>
              <strong>Conflicting directory candidates:</strong>{" "}
              {resolving.conflicting_faculty.length > 0
                ? resolving.conflicting_faculty
                    .map(
                      (c) =>
                        `${c.name} (${c.id} · ${c.mapping_status || "UNMAPPED"})`,
                    )
                    .join("; ")
                : "None"}
            </small>
          </div>
          <div
            style={{
              display: "flex",
              flexWrap: "wrap",
              gap: "0.5rem",
              alignItems: "center",
              marginTop: "0.5rem",
            }}
          >
            <input
              type="text"
              placeholder="Optional resolution note..."
              value={resolveNotes}
              onChange={(e) => setResolveNotes(e.target.value)}
            />
            <button
              type="button"
              className="button button-outline button-small"
              disabled={busy}
              onClick={() => submitResolveAmbiguous("UNMAPPED")}
            >
              Confirm distinct faculty &amp; remap drafts
            </button>
            {resolving.candidate_users.length > 0 && (
              <>
                <select
                  aria-label="Select verified user account"
                  value={resolveUserId}
                  onChange={(e) => setResolveUserId(e.target.value)}
                >
                  <option value="">Link to user account…</option>
                  {resolving.candidate_users.map((u) => (
                    <option key={u.id} value={u.id}>
                      {u.full_name} ({u.role})
                    </option>
                  ))}
                </select>
                <button
                  type="button"
                  className="button button-outline button-small"
                  disabled={busy || !resolveUserId}
                  onClick={() => submitResolveAmbiguous("MAPPED")}
                >
                  Link account &amp; remap drafts
                </button>
              </>
            )}
            <button
              type="button"
              className="text-link"
              disabled={busy}
              onClick={() => setResolving(null)}
            >
              Cancel
            </button>
          </div>
        </div>
      )}

      <form className="stack-form" onSubmit={create}>
        <div className="form-columns">
          <label>
            Faculty ID
            <input
              name="id"
              required
              maxLength={80}
              placeholder="Stable college faculty ID"
            />
          </label>
          <label>
            Full name
            <input name="name" required maxLength={150} />
          </label>
        </div>
        <button className="button button-outline button-small" disabled={busy}>
          Add faculty record
        </button>
      </form>
    </details>
  );
}
