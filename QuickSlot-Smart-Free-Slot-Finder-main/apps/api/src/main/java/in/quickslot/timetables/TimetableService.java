package in.quickslot.timetables;

import static in.quickslot.timetables.ImportData.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import in.quickslot.availability.BusyInterval;
import in.quickslot.availability.TimetableLookup;
import in.quickslot.shared.ApiException;
import in.quickslot.shared.AuditService;
import in.quickslot.shared.AuthenticatedUser;
import in.quickslot.shared.WriteLock;
import java.io.IOException;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TimetableService implements TimetableLookup {
  private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final WriteLock writeLock;
  private final AuditService audit;
  private final FacultyDiscoveryService discovery;

  public TimetableService(
      JdbcTemplate jdbc,
      ObjectMapper json,
      WriteLock writeLock,
      AuditService audit,
      FacultyDiscoveryService discovery) {
    this.jdbc = jdbc;
    this.json = json;
    this.writeLock = writeLock;
    this.audit = audit;
    this.discovery = discovery;
  }

  public record Revision(
      String id,
      String scopeId,
      String scopeKey,
      String campusId,
      String filename,
      String sha256,
      String status,
      int version,
      LocalDate validFrom,
      LocalDate validUntil,
      List<Session> sessions,
      List<Issue> issues,
      List<String> coverageRoomIds,
      boolean acknowledged,
      OffsetDateTime publishedAt) {}

  public record Review(
      Integer expectedRevision,
      List<Session> sessions,
      List<String> coverageRoomIds,
      boolean acknowledgeSource) {}

  public record Window(
      String id, String scopeId, String revisionId, LocalDate validFrom, LocalDate validUntil) {}

  public record Source(String filename, byte[] content) {}

  private static String id() {
    return UUID.randomUUID().toString();
  }

  private String encode(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (IOException error) {
      throw new IllegalArgumentException("Timetable data cannot be serialized", error);
    }
  }

  private <T> T decode(String value, TypeReference<T> type) {
    try {
      return json.readValue(value, type);
    } catch (IOException error) {
      throw new IllegalStateException("Stored timetable data is invalid", error);
    }
  }

  private List<Revision> query(String suffix, Object... args) {
    return jdbc.query(
        "SELECT r.*,s.scope_key,s.campus_id FROM timetable_revisions r JOIN timetable_scopes s ON"
            + " s.id=r.scope_id "
            + suffix,
        (row, number) ->
            new Revision(
                row.getString("id"),
                row.getString("scope_id"),
                row.getString("scope_key"),
                row.getString("campus_id"),
                row.getString("filename"),
                row.getString("sha256"),
                row.getString("status"),
                row.getInt("version"),
                row.getObject("valid_from", LocalDate.class),
                row.getObject("valid_until", LocalDate.class),
                decode(row.getString("sessions"), new TypeReference<List<Session>>() {}),
                decode(row.getString("issues"), new TypeReference<List<Issue>>() {}),
                decode(row.getString("coverage_room_ids"), new TypeReference<List<String>>() {}),
                row.getBoolean("acknowledged"),
                row.getObject("published_at", OffsetDateTime.class)),
        args);
  }

  private Revision find(String revisionId, String campus, boolean lock) {
    var found =
        query(
            "WHERE r.id=? AND s.campus_id=?" + (lock ? " FOR UPDATE OF r" : ""),
            revisionId,
            campus);
    if (found.isEmpty()) throw new ApiException(404, "Timetable revision not found");
    return found.get(0);
  }

  public Map<String, Object> detail(String revisionId, AuthenticatedUser user) {
    return detail(find(revisionId, user.campusId(), false));
  }

  private Map<String, Object> detail(Revision revision) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("id", revision.id());
    result.put("scope_key", revision.scopeKey());
    result.put("filename", revision.filename());
    result.put("sha256", revision.sha256());
    result.put("status", revision.status());
    result.put("version", revision.version());
    result.put("valid_from", revision.validFrom());
    result.put("valid_until", revision.validUntil());
    result.put("sessions", revision.sessions());
    result.put("issues", revision.issues());
    result.put("coverage_room_ids", revision.coverageRoomIds());
    result.put("acknowledged", revision.acknowledged());
    result.put("published_at", revision.publishedAt());
    result.put(
        "publication_windows",
        windows("WHERE revision_id=?", revision.id()).stream()
            .map(
                window ->
                    Map.of("valid_from", window.validFrom(), "valid_until", window.validUntil()))
            .toList());
    return result;
  }

  public List<Map<String, Object>> list(AuthenticatedUser user) {
    return query("WHERE s.campus_id=? ORDER BY r.created_at DESC", user.campusId()).stream()
        .map(this::detail)
        .toList();
  }

  public Source source(String revisionId, AuthenticatedUser user) {
    var record = find(revisionId, user.campusId(), false);
    return new Source(
        record.filename(),
        jdbc.queryForObject(
            "SELECT content FROM timetable_revisions WHERE id=?", byte[].class, revisionId));
  }

  @Transactional
  public Map<String, Object> upload(
      AuthenticatedUser user,
      String filename,
      byte[] content,
      String scopeKey,
      LocalDate from,
      LocalDate until,
      List<String> coverage) {
    if (content.length > 10 * 1024 * 1024)
      throw new ApiException(413, "Timetable upload exceeds 10 MiB");
    if (scopeKey == null || scopeKey.isBlank() || scopeKey.length() > 160)
      throw new ApiException(422, "Provide a scope key up to 160 characters");
    if (from == null || until == null || until.isBefore(from) || until.isAfter(from.plusDays(370)))
      throw new ApiException(422, "Term must span between 1 and 371 days");
    if (coverage == null || coverage.size() > 500 || coverage.stream().anyMatch(Objects::isNull))
      throw new ApiException(422, "Coverage must contain at most 500 room IDs");
    String safeName = filename == null ? "" : filename.replace('\\', '/');
    safeName = safeName.substring(safeName.lastIndexOf('/') + 1);
    if (safeName.length() > 200) safeName = safeName.substring(0, 200);
    Extraction extracted;
    try {
      if (safeName.toLowerCase().endsWith(".pdf")
          && content.length > 5
          && new String(content, 0, 5, java.nio.charset.StandardCharsets.US_ASCII).equals("%PDF-"))
        extracted = new PdfTimetableAdapter().extract(content);
      else if (safeName.toLowerCase().endsWith(".docx"))
        extracted = new DocxTimetableAdapter().extract(content);
      else throw new IllegalArgumentException("Upload a supported PDF or DOCX file");
    } catch (IOException | RuntimeException error) {
      throw new ApiException(422, "Timetable extraction failed: " + error.getMessage());
    }
    discovery.discoverAndSync(extracted.sessions(), safeName, user);
    extracted = applyAutoMapping(extracted, user.campusId());
    var issues = new ArrayList<>(extracted.issues());
    if (!extracted.metadata().isEmpty()) {
      if (extracted.metadata().containsKey("Campus ID")
          && !user.campusId().equals(extracted.metadata().get("Campus ID")))
        issues.add(
            issue(
                "CAMPUS_MISMATCH",
                "Confirm campus metadata against this revision",
                Map.of(),
                null));
      if ((extracted.metadata().containsKey("Valid from")
              && !from.toString().equals(extracted.metadata().get("Valid from")))
          || (extracted.metadata().containsKey("Valid until")
              && !until.toString().equals(extracted.metadata().get("Valid until"))))
        issues.add(
            issue(
                "DATES_MISMATCH", "Confirm document dates against revision dates", Map.of(), null));
    }
    if (extracted.sessions().isEmpty())
      issues.add(issue("NO_SESSIONS", "Provide a completed class timetable", Map.of(), null));
    String scope = id();
    jdbc.update(
        "INSERT INTO timetable_scopes(id,campus_id,scope_key) VALUES (?,?,?) ON"
            + " CONFLICT(campus_id,scope_key) DO NOTHING",
        scope,
        user.campusId(),
        scopeKey.strip());
    scope =
        jdbc.queryForObject(
            "SELECT id FROM timetable_scopes WHERE campus_id=? AND scope_key=?",
            String.class,
            user.campusId(),
            scopeKey.strip());
    String revisionId = id();
    String hash;
    try {
      hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (java.security.NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
    jdbc.update(
        "INSERT INTO"
            + " timetable_revisions(id,scope_id,filename,sha256,content,valid_from,valid_until,sessions,issues,coverage_room_ids,created_by)"
            + " VALUES (?,?,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?)",
        revisionId,
        scope,
        safeName,
        hash,
        content,
        from,
        until,
        encode(extracted.sessions()),
        encode(issues),
        encode(coverage),
        user.id());
    audit.record(
        user, "timetable.uploaded", revisionId, Map.of("sha256", hash, "scope_key", scopeKey));
    return detail(revisionId, user);
  }

  @Transactional
  public Map<String, Object> review(String revisionId, Review payload, AuthenticatedUser user) {
    var revision = find(revisionId, user.campusId(), true);
    if (payload.expectedRevision() == null || payload.expectedRevision() < 0)
      throw new ApiException(422, "Provide expected_revision");
    if (revision.version() != payload.expectedRevision())
      throw new ApiException(409, "Revision changed; reload before reviewing");
    if (revision.status().equals("PUBLISHED"))
      throw new ApiException(409, "Published revisions are immutable; upload a replacement");
    if (!payload.acknowledgeSource())
      throw new ApiException(422, "Explicitly acknowledge source mapping and whole-room coverage");
    validate(payload.sessions(), payload.coverageRoomIds(), user.campusId());
    Map<String, Map<String, Object>> sources = new HashMap<>();
    revision.sessions().forEach(entry -> sources.put(entry.id(), entry.source()));
    var sessions =
        payload.sessions().stream()
            .map(
                entry -> {
                  Map<String, Object> src =
                      entry.source() != null
                          ? new LinkedHashMap<>(entry.source())
                          : new LinkedHashMap<>(sources.getOrDefault(entry.id(), Map.of()));
                  if (src.isEmpty()) {
                    src.put("manual", true);
                    src.put("reviewer_id", user.id());
                  }
                  String section = entry.section();
                  if (section == null && src.containsKey("section")) {
                    section = String.valueOf(src.get("section"));
                  }
                  String group = entry.group();
                  if (group == null && src.containsKey("group")) {
                    group = String.valueOf(src.get("group"));
                  }
                  String roomId = entry.roomId();
                  if (entry.isOnline()) {
                    src.put("delivery_mode", "ONLINE");
                    src.put("is_online", true);
                    roomId = null;
                  }
                  return new Session(
                      entry.id() == null ? id() : entry.id(),
                      entry.weekday(),
                      entry.startTime(),
                      entry.endTime(),
                      roomId,
                      entry.subject(),
                      entry.facultyIds(),
                      section,
                      group,
                      src);
                })
            .toList();
    List<Issue> reviewWarnings = new ArrayList<>();
    for (var s : sessions) {
      if (!s.isOnline() && (s.facultyIds() == null || s.facultyIds().isEmpty())) {
        String hint =
            s.source() != null && s.source().get("faculty_hint") != null
                ? String.valueOf(s.source().get("faculty_hint")).strip()
                : "";
        reviewWarnings.add(
            issue(
                "UNRESOLVED_FACULTY",
                (s.section() != null && !s.section().isBlank() ? s.section() + " · " : "")
                    + s.subject()
                    + " ("
                    + s.startTime()
                    + "-"
                    + s.endTime()
                    + ") has unresolved faculty"
                    + (!hint.isEmpty() ? ": " + hint : ""),
                s.source() != null ? s.source() : Map.of(),
                s.id()));
      }
    }
    jdbc.update(
        "UPDATE timetable_revisions SET"
            + " sessions=?::jsonb,issues=?::jsonb,coverage_room_ids=?::jsonb,acknowledged=true,status='REVIEWED',version=version+1"
            + " WHERE id=?",
        encode(sessions),
        encode(reviewWarnings),
        encode(payload.coverageRoomIds().stream().distinct().sorted().toList()),
        revisionId);
    audit.record(
        user,
        "timetable.reviewed",
        revisionId,
        Map.of(
            "session_count",
            sessions.size(),
            "unresolved_faculty_count",
            reviewWarnings.size(),
            "coverage_room_ids",
            payload.coverageRoomIds()));
    return detail(revisionId, user);
  }

  private void validate(List<Session> sessions, List<String> coverage, String campus) {
    if (sessions == null
        || sessions.isEmpty()
        || sessions.size() > 3000
        || coverage == null
        || coverage.size() > 500)
      throw new ApiException(422, "Provide 1 to 3000 sessions and at most 500 coverage room IDs");
    var rooms =
        jdbc.queryForList(
            "SELECT id FROM rooms WHERE campus_id=? AND active", String.class, campus);
    var faculty =
        jdbc.queryForList(
            "SELECT id FROM timetable_faculty WHERE campus_id=?", String.class, campus);
    for (var entry : sessions) {
      if (entry == null
          || entry.weekday() < 0
          || entry.weekday() > 6) {
        throw new ApiException(
            422, "Every session requires a valid day and approved campus room ID");
      }
      if (entry.isOnline()) {
        if (entry.roomId() != null && !"ONLINE".equalsIgnoreCase(entry.roomId())) {
          if (!rooms.contains(entry.roomId())) {
            throw new ApiException(
                422, "Every session requires a valid day and approved campus room ID");
          }
        }
      } else {
        if (entry.roomId() == null || !rooms.contains(entry.roomId())) {
          throw new ApiException(
              422, "Every session requires a valid day and approved campus room ID");
        }
      }
      try {
        if (entry.startTime() == null
            || entry.endTime() == null
            || !entry.startTime().matches("(?:[01]\\d|2[0-3]):[0-5]\\d")
            || !entry.endTime().matches("(?:[01]\\d|2[0-3]):[0-5]\\d")
            || !LocalTime.parse(entry.startTime()).isBefore(LocalTime.parse(entry.endTime())))
          throw new IllegalArgumentException();
      } catch (IllegalArgumentException error) {
        throw new ApiException(422, "Session times must be HH:MM with start before end");
      }
      LocalTime start = LocalTime.parse(entry.startTime());
      LocalTime end = LocalTime.parse(entry.endTime());
      if (start.isBefore(LocalTime.of(8, 0)) || end.isAfter(LocalTime.of(20, 0))) {
        throw new ApiException(422, "Sessions must fall within campus operating hours (08:00 to 20:00)");
      }
      if (entry.subject() == null
          || entry.subject().isBlank()
          || entry.subject().length() > 100
          || entry.subject().toUpperCase().contains("ELECTIVE"))
        throw new ApiException(422, "Resolve the exact subject, including elective subgroup");
      if (entry.facultyIds() == null
          || entry.facultyIds().size() > 10
          || !faculty.containsAll(entry.facultyIds()))
        throw new ApiException(422, "Faculty IDs must be in the approved faculty directory");
    }
    if (!rooms.containsAll(coverage))
      throw new ApiException(422, "Coverage contains unknown or inactive rooms");
    for (int i = 0; i < sessions.size(); i++) {
      for (int j = i + 1; j < sessions.size(); j++) {
        var a = sessions.get(i);
        var b = sessions.get(j);
        if (isCombinedClass(a, b)) {
          continue;
        }
        if (a.roomId() != null
            && a.roomId().equals(b.roomId())
            && a.weekday() == b.weekday()
            && a.startTime().equals(b.startTime())
            && a.endTime().equals(b.endTime())
            && a.subject().equalsIgnoreCase(b.subject())
            && areGroupsConflicting(a.group(), b.group())) {
          throw new ApiException(
              422,
              "Duplicate timetable session found for room "
                  + a.roomId()
                  + " on day "
                  + a.weekday()
                  + " at "
                  + a.startTime());
        }
        if (overlaps(a, b))
          throw new ApiException(
              422, "Sessions overlap in one room; explicitly consolidate shared classes");
        if (a.weekday() == b.weekday()
            && a.startTime().compareTo(b.endTime()) < 0
            && b.startTime().compareTo(a.endTime()) < 0) {
          if (a.facultyIds() != null && b.facultyIds() != null) {
            for (String facId : a.facultyIds()) {
              if (facId != null && b.facultyIds().contains(facId)) {
                throw new ApiException(
                    422,
                    "Faculty member '"
                        + facId
                        + "' is scheduled for overlapping classes on weekday "
                        + a.weekday()
                        + " between "
                        + a.startTime()
                        + "-"
                        + a.endTime()
                        + " and "
                        + b.startTime()
                        + "-"
                        + b.endTime());
              }
            }
          }
          if (isSectionConflict(a, b)) {
            throw new ApiException(
                422,
                "Section '"
                    + a.section().strip()
                    + "' is scheduled for overlapping classes on weekday "
                    + a.weekday()
                    + " ("
                    + a.startTime()
                    + "-"
                    + a.endTime()
                    + " '"
                    + a.subject()
                    + "' and "
                    + b.startTime()
                    + "-"
                    + b.endTime()
                    + " '"
                    + b.subject()
                    + "')");
          }
        }
      }
    }
  }

  static boolean isCombinedClass(Session a, Session b) {
    if (a.roomId() == null || !a.roomId().equals(b.roomId())) return false;
    if (a.weekday() != b.weekday()) return false;
    if (!a.startTime().equals(b.startTime()) || !a.endTime().equals(b.endTime())) return false;
    if (a.subject() == null
        || b.subject() == null
        || !a.subject().strip().equalsIgnoreCase(b.subject().strip())) {
      return false;
    }
    if (a.section() == null
        || a.section().isBlank()
        || b.section() == null
        || b.section().isBlank()) {
      return false;
    }
    if (isSameSection(a.section(), b.section())) {
      return false;
    }
    Set<String> facA = a.facultyIds() != null ? Set.copyOf(a.facultyIds()) : Set.of();
    Set<String> facB = b.facultyIds() != null ? Set.copyOf(b.facultyIds()) : Set.of();
    return facA.equals(facB);
  }

  private static boolean overlaps(Session left, Session right) {
    if (left.roomId() == null || right.roomId() == null) {
      return false;
    }
    return left.roomId().equals(right.roomId())
        && left.weekday() == right.weekday()
        && left.startTime().compareTo(right.endTime()) < 0
        && right.startTime().compareTo(left.endTime()) < 0;
  }

  private static final Pattern SUBGROUP_PATTERN =
      Pattern.compile("^G(?:ROUP|RP)?\\s*[- ]?\\s*([0-9A-Z]+)$", Pattern.CASE_INSENSITIVE);

  public static boolean isSameSection(String secA, String secB) {
    if (secA == null || secB == null) return false;
    String sA = secA.strip();
    String sB = secB.strip();
    return !sA.isEmpty() && !sB.isEmpty() && sA.equalsIgnoreCase(sB);
  }

  public static String normalizeGroup(String raw) {
    if (raw == null) return null;
    String s = raw.strip();
    if (s.isEmpty()
        || s.equalsIgnoreCase("ALL")
        || s.equalsIgnoreCase("COMMON")
        || s.equalsIgnoreCase("WHOLE")
        || s.equalsIgnoreCase("ENTIRE")
        || s.equalsIgnoreCase("NONE")
        || s.equalsIgnoreCase("WHOLE SECTION")
        || s.equalsIgnoreCase("ALL GROUPS")) {
      return null;
    }
    String upper = s.toUpperCase(Locale.ROOT);
    var matcher = SUBGROUP_PATTERN.matcher(upper);
    if (matcher.matches()) {
      return "G" + matcher.group(1);
    }
    return upper;
  }

  public static boolean areGroupsConflicting(String groupA, String groupB) {
    String gA = normalizeGroup(groupA);
    String gB = normalizeGroup(groupB);
    if (gA == null || gB == null) {
      return true; // Whole-section session conflicts with every overlapping session of that section
    }
    return gA.equalsIgnoreCase(gB);
  }

  public static boolean isSameCohort(String scopeKeyA, String scopeKeyB) {
    if (scopeKeyA == null || scopeKeyB == null) return false;
    String a = scopeKeyA.strip().replaceAll("\\s+", " ");
    String b = scopeKeyB.strip().replaceAll("\\s+", " ");
    return !a.isEmpty() && a.equalsIgnoreCase(b);
  }

  private static boolean isParallelElective(Session a, Session b) {
    Object egA = a.source() != null ? a.source().get("elective_group") : null;
    Object egB = b.source() != null ? b.source().get("elective_group") : null;
    if (egA == null || egB == null) return false;
    String groupKeyA = String.valueOf(egA).strip();
    String groupKeyB = String.valueOf(egB).strip();
    if (groupKeyA.isEmpty() || !groupKeyA.equalsIgnoreCase(groupKeyB)) return false;
    if (a.subject() == null
        || b.subject() == null
        || a.subject().strip().equalsIgnoreCase(b.subject().strip())) {
      return false;
    }
    String gA = normalizeGroup(a.group());
    String gB = normalizeGroup(b.group());
    return (gA == null && gB == null) || !areGroupsConflicting(a.group(), b.group());
  }

  public static boolean isSectionConflict(Session a, Session b) {
    if (!isSameSection(a.section(), b.section())) return false;
    if (isParallelElective(a, b)) return false;
    return areGroupsConflicting(a.group(), b.group());
  }

  private List<Window> windows(String suffix, Object... args) {
    return jdbc.query(
        "SELECT * FROM timetable_publications " + suffix,
        (row, number) ->
            new Window(
                row.getString("id"),
                row.getString("scope_id"),
                row.getString("revision_id"),
                row.getObject("valid_from", LocalDate.class),
                row.getObject("valid_until", LocalDate.class)),
        args);
  }

  private void insertWindow(String scope, String revision, LocalDate start, LocalDate end) {
    jdbc.update(
        "INSERT INTO timetable_publications(id,scope_id,revision_id,valid_from,valid_until) VALUES"
            + " (?,?,?,?,?)",
        id(),
        scope,
        revision,
        start,
        end);
  }

  @Transactional
  public Map<String, Object> publish(
      String revisionId, int expectedVersion, AuthenticatedUser user) {
    return publish(revisionId, expectedVersion, false, user);
  }

  @Transactional
  public Map<String, Object> publish(
      String revisionId,
      int expectedVersion,
      boolean acknowledgeIncompleteFaculty,
      AuthenticatedUser user) {
    writeLock.acquire();
    var revision = find(revisionId, user.campusId(), true);
    if (revision.version() != expectedVersion)
      throw new ApiException(409, "Revision changed; reload before publishing");
    if (!revision.status().equals("REVIEWED") || !revision.acknowledged())
      throw new ApiException(409, "Review and resolve every issue before publishing");
    boolean hasBlockingIssues =
        revision.issues().stream().anyMatch(i -> !"UNRESOLVED_FACULTY".equals(i.code()));
    long unresolvedFacultyCount =
        revision.issues().stream().filter(i -> "UNRESOLVED_FACULTY".equals(i.code())).count();
    if (hasBlockingIssues)
      throw new ApiException(409, "Review and resolve every issue before publishing");
    if (unresolvedFacultyCount > 0 && !acknowledgeIncompleteFaculty)
      throw new ApiException(
          409,
          "Acknowledge incomplete faculty mapping or resolve all faculty warnings before publishing");
    validate(revision.sessions(), revision.coverageRoomIds(), user.campusId());
    checkConflicts(revision);
    for (var previous :
        windows(
            "WHERE scope_id=? AND valid_from<=? AND valid_until>=?",
            revision.scopeId(),
            revision.validUntil(),
            revision.validFrom())) {
      jdbc.update("DELETE FROM timetable_publications WHERE id=?", previous.id());
      if (previous.validFrom().isBefore(revision.validFrom()))
        insertWindow(
            previous.scopeId(),
            previous.revisionId(),
            previous.validFrom(),
            revision.validFrom().minusDays(1));
      if (previous.validUntil().isAfter(revision.validUntil()))
        insertWindow(
            previous.scopeId(),
            previous.revisionId(),
            revision.validUntil().plusDays(1),
            previous.validUntil());
    }
    insertWindow(revision.scopeId(), revision.id(), revision.validFrom(), revision.validUntil());
    jdbc.update(
        "UPDATE timetable_revisions SET status='PUBLISHED',published_at=now(),version=version+1"
            + " WHERE id=?",
        revisionId);
    audit.record(
        user,
        "timetable.published",
        revisionId,
        Map.of(
            "scope_key",
            revision.scopeKey(),
            "unresolved_faculty_count",
            unresolvedFacultyCount,
            "acknowledged_incomplete_faculty",
            acknowledgeIncompleteFaculty));
    return detail(revisionId, user);
  }

  private void checkConflicts(Revision revision) {
    for (var window :
        windows(
            "WHERE scope_id<>? AND valid_from<=? AND valid_until>=?",
            revision.scopeId(),
            revision.validUntil(),
            revision.validFrom())) {
      var other = query("WHERE r.id=?", window.revisionId()).get(0);
      if (!other.campusId().equals(revision.campusId())) continue;
      LocalDate from =
          window.validFrom().isAfter(revision.validFrom())
              ? window.validFrom()
              : revision.validFrom();
      LocalDate until =
          window.validUntil().isBefore(revision.validUntil())
              ? window.validUntil()
              : revision.validUntil();
      for (var entry : revision.sessions()) {
        LocalDate first =
            from.plusDays(Math.floorMod(entry.weekday() - (from.getDayOfWeek().getValue() - 1), 7));
        if (first.isAfter(until)) continue;
        for (var candidate : other.sessions()) {
          if (entry.roomId() != null && candidate.roomId() != null && overlaps(entry, candidate)) {
            String roomCode = entry.roomId();
            var roomCodes = jdbc.queryForList("SELECT code FROM rooms WHERE id=?", String.class, entry.roomId());
            if (!roomCodes.isEmpty()) roomCode = roomCodes.get(0);
            throw new ApiException(
                409,
                "Timetable conflicts with another published scope ('"
                    + other.scopeKey()
                    + "') for Room "
                    + roomCode
                    + " on weekday "
                    + entry.weekday()
                    + " ("
                    + entry.startTime()
                    + "-"
                    + entry.endTime()
                    + "): '"
                    + entry.subject()
                    + "' conflicts with '"
                    + candidate.subject()
                    + "'");
          }
          if (entry.weekday() == candidate.weekday()
              && entry.startTime().compareTo(candidate.endTime()) < 0
              && candidate.startTime().compareTo(entry.endTime()) < 0) {
            if (entry.facultyIds() != null && candidate.facultyIds() != null) {
              for (String facId : entry.facultyIds()) {
                if (facId != null && candidate.facultyIds().contains(facId)) {
                  var facNames = jdbc.queryForList("SELECT name FROM timetable_faculty WHERE id=?", String.class, facId);
                  String facName = facNames.isEmpty() ? facId : facNames.get(0);
                  throw new ApiException(
                      409,
                      "Timetable conflicts with another published scope ('"
                          + other.scopeKey()
                          + "') for faculty member '"
                          + facName
                          + "' on weekday "
                          + entry.weekday()
                          + " ("
                          + entry.startTime()
                          + "-"
                          + entry.endTime()
                          + "): '"
                          + entry.subject()
                          + "' conflicts with '"
                          + candidate.subject()
                          + "'");
                }
              }
            }
            if (isSameCohort(revision.scopeKey(), other.scopeKey())
                && isSectionConflict(entry, candidate)) {
              throw new ApiException(
                  409,
                  "Timetable conflicts with another published scope ('"
                      + other.scopeKey()
                      + "') for section '"
                      + entry.section().strip()
                      + "' on weekday "
                      + entry.weekday()
                      + " ("
                      + entry.startTime()
                      + "-"
                      + entry.endTime()
                      + "): '"
                      + entry.subject()
                      + "' conflicts with '"
                      + candidate.subject()
                      + "'");
            }
          }
        }
      }
    }
    for (var entry : revision.sessions()) {
      if (entry.roomId() == null) continue;
      var occupied =
          jdbc.query(
              "SELECT starts_at, ends_at, kind, source_id FROM occupancies WHERE room_id=? AND active AND starts_at<?"
                  + " AND ends_at>?",
              (row, number) ->
                  Map.of(
                      "starts_at", row.getObject("starts_at", OffsetDateTime.class).atZoneSameInstant(INDIA),
                      "ends_at", row.getObject("ends_at", OffsetDateTime.class).atZoneSameInstant(INDIA),
                      "kind", row.getString("kind") != null ? row.getString("kind") : "OCCUPANCY",
                      "source_id", row.getString("source_id") != null ? row.getString("source_id") : ""),
              entry.roomId(),
              revision.validUntil().plusDays(1).atStartOfDay(INDIA).toOffsetDateTime(),
              revision.validFrom().atStartOfDay(INDIA).toOffsetDateTime());
      for (var interval : occupied) {
        var startOffset = (ZonedDateTime) interval.get("starts_at");
        var endOffset = (ZonedDateTime) interval.get("ends_at");
        LocalDate day =
            startOffset.toLocalDate().isAfter(revision.validFrom())
                ? startOffset.toLocalDate()
                : revision.validFrom();
        LocalDate last =
            endOffset.toLocalDate().isBefore(revision.validUntil())
                ? endOffset.toLocalDate()
                : revision.validUntil();
        for (; !day.isAfter(last); day = day.plusDays(1)) {
          if (day.getDayOfWeek().getValue() - 1 != entry.weekday()) continue;
          var start = day.atTime(LocalTime.parse(entry.startTime())).atZone(INDIA);
          var end = day.atTime(LocalTime.parse(entry.endTime())).atZone(INDIA);
          if (start.isBefore(endOffset) && startOffset.isBefore(end)) {
            String roomCode = entry.roomId();
            var roomCodes = jdbc.queryForList("SELECT code FROM rooms WHERE id=?", String.class, entry.roomId());
            if (!roomCodes.isEmpty()) roomCode = roomCodes.get(0);
            String kind = (String) interval.get("kind");
            String sourceId = (String) interval.get("source_id");
            String detail = "";
            if ("BOOKING".equalsIgnoreCase(kind) && !sourceId.isBlank()) {
              var purposes = jdbc.queryForList("SELECT purpose FROM booking_requests WHERE id=?", String.class, sourceId);
              if (!purposes.isEmpty()) detail = " ('" + purposes.get(0) + "')";
            } else if ("CLOSURE".equalsIgnoreCase(kind) && !sourceId.isBlank()) {
              var reasons = jdbc.queryForList("SELECT reason FROM room_closures WHERE id=?", String.class, sourceId);
              if (!reasons.isEmpty()) detail = " ('" + reasons.get(0) + "')";
            }
            throw new ApiException(
                409,
                "Timetable conflicts with an approved "
                    + kind.toLowerCase(Locale.ROOT)
                    + detail
                    + " for Room "
                    + roomCode
                    + " on "
                    + day
                    + " between "
                    + entry.startTime()
                    + " and "
                    + entry.endTime());
          }
        }
      }
    }
  }

  private List<Revision> active(LocalDate date) {
    return query(
        "JOIN timetable_publications p ON p.revision_id=r.id WHERE p.valid_from<=? AND"
            + " p.valid_until>=?",
        date,
        date);
  }

  private Set<String> equivalentRoomIds(String roomId) {
    var ids =
        jdbc.queryForList(
            "SELECT id FROM rooms WHERE id=? OR canonical_room_id=? "
                + "OR id=(SELECT canonical_room_id FROM rooms WHERE id=?) "
                + "OR (canonical_room_id IS NOT NULL AND canonical_room_id=(SELECT canonical_room_id FROM rooms WHERE id=?))",
            String.class,
            roomId,
            roomId,
            roomId,
            roomId);
    if (ids.isEmpty()) return Set.of(roomId);
    return Set.copyOf(ids);
  }

  @Override
  public List<BusyInterval> busy(String roomId, LocalDate date) {
    Set<String> roomIds = equivalentRoomIds(roomId);
    return active(date).stream()
        .flatMap(revision -> revision.sessions().stream())
        .filter(
            entry ->
                entry.roomId() != null
                    && roomIds.contains(entry.roomId())
                    && entry.weekday() == date.getDayOfWeek().getValue() - 1)
        .map(
            entry ->
                new BusyInterval(
                    entry.startTime(), entry.endTime(), "CLASS", entry.section(), entry.group()))
        .toList();
  }

  @Override
  public boolean covered(String roomId, LocalDate date) {
    Set<String> roomIds = equivalentRoomIds(roomId);
    return active(date).stream()
        .anyMatch(
            revision ->
                revision.coverageRoomIds().stream().anyMatch(roomIds::contains));
  }

  @Override
  public List<PeriodPreset> periodPresets(LocalDate date) {
    var windows = new java.util.TreeSet<String>();
    for (var revision : active(date)) {
      for (var entry : revision.sessions()) {
        if (entry.startTime() != null && entry.endTime() != null) {
          windows.add(entry.startTime() + "-" + entry.endTime());
        }
      }
    }
    if (windows.isEmpty()) {
      return TimetableLookup.super.periodPresets(date);
    }
    List<PeriodPreset> presets = new ArrayList<>();
    int periodNum = 1;
    int blockNum = 1;
    for (String w : windows) {
      String[] parts = w.split("-");
      if (parts.length != 2) continue;
      long minutes = java.time.Duration.between(LocalTime.parse(parts[0]), LocalTime.parse(parts[1])).toMinutes();
      String label;
      if (minutes <= 65) {
        label = "P" + periodNum++;
      } else {
        label = blockNum == 1 ? "Lab" : "Block " + blockNum;
        blockNum++;
      }
      presets.add(new PeriodPreset(label, parts[0], parts[1]));
    }
    return presets.isEmpty() ? TimetableLookup.super.periodPresets(date) : List.copyOf(presets);
  }

  @Override
  public boolean isFacultyBusy(String facultyId, LocalDate date, LocalTime start, LocalTime end) {
    if (facultyId == null || facultyId.isBlank()) return false;
    int weekday = date.getDayOfWeek().getValue() - 1;
    return active(date).stream()
        .flatMap(revision -> revision.sessions().stream())
        .anyMatch(
            entry ->
                entry.weekday() == weekday
                    && entry.facultyIds() != null
                    && entry.facultyIds().contains(facultyId)
                    && LocalTime.parse(entry.startTime()).isBefore(end)
                    && LocalTime.parse(entry.endTime()).isAfter(start));
  }

  private Extraction applyAutoMapping(Extraction extracted, String campusId) {
    var roomCandidates =
        jdbc.query(
            "SELECT id, code, kind FROM rooms WHERE campus_id=? AND active AND canonical_room_id IS NULL",
            (row, index) ->
                new TimetableAutoMapper.RoomCandidate(
                    row.getString("id"), row.getString("code"), row.getString("kind")),
            campusId);
    var roomAliases =
        jdbc.query(
            "SELECT COALESCE(r.canonical_room_id, ra.room_id) AS room_id, ra.alias_code, ra.alias_kind "
                + "FROM room_aliases ra JOIN rooms r ON r.id = ra.room_id WHERE ra.campus_id=?",
            (row, index) ->
                new TimetableAutoMapper.RoomAlias(
                    row.getString("room_id"),
                    row.getString("alias_code"),
                    row.getString("alias_kind")),
            campusId);
    var facultyCandidates =
        jdbc.query(
            "SELECT tf.id, tf.name, COALESCE(fam.status, 'UNMAPPED') AS status "
                + "FROM timetable_faculty tf "
                + "LEFT JOIN faculty_account_mappings fam ON fam.timetable_faculty_id = tf.id "
                + "WHERE tf.campus_id=?",
            (row, index) ->
                new TimetableAutoMapper.FacultyCandidate(
                    row.getString("id"), row.getString("name"), row.getString("status")),
            campusId);
    var legacyToCanonical = new HashMap<String, String>();
    jdbc.query(
        "SELECT id, canonical_room_id FROM rooms WHERE campus_id=? AND canonical_room_id IS NOT NULL",
        (row) -> {
          legacyToCanonical.put(row.getString("id"), row.getString("canonical_room_id"));
        },
        campusId);
    if (!legacyToCanonical.isEmpty()) {
      List<Session> normalizedSessions = new ArrayList<>(extracted.sessions().size());
      for (Session s : extracted.sessions()) {
        if (s.roomId() != null && legacyToCanonical.containsKey(s.roomId())) {
          normalizedSessions.add(
              new Session(
                  s.id(),
                  s.weekday(),
                  s.startTime(),
                  s.endTime(),
                  legacyToCanonical.get(s.roomId()),
                  s.subject(),
                  s.facultyIds(),
                  s.section(),
                  s.group(),
                  s.source()));
        } else {
          normalizedSessions.add(s);
        }
      }
      extracted = new Extraction(normalizedSessions, extracted.issues(), extracted.metadata());
    }
    return TimetableAutoMapper.apply(extracted, roomCandidates, roomAliases, facultyCandidates);
  }

  @Transactional
  public int remapDraftsForCampus(AuthenticatedUser user) {
    var drafts =
        query(
            "WHERE s.campus_id=? AND r.status='DRAFT' ORDER BY r.created_at DESC",
            user.campusId());
    int updated = 0;
    for (var draft : drafts) {
      var remapped =
          applyAutoMapping(
              new Extraction(draft.sessions(), draft.issues(), Map.of()), user.campusId());
      jdbc.update(
          "UPDATE timetable_revisions SET sessions=?::jsonb, issues=?::jsonb, version=version+1 WHERE id=?",
          encode(remapped.sessions()),
          encode(remapped.issues()),
          draft.id());
      updated++;
    }
    return updated;
  }

  @Transactional
  public Map<String, Object> remapRevision(String revisionId, AuthenticatedUser user) {
    var revision = find(revisionId, user.campusId(), true);
    if ("PUBLISHED".equals(revision.status())) {
      throw new ApiException(409, "Published revisions are immutable; upload a replacement");
    }
    var remapped =
        applyAutoMapping(
            new Extraction(revision.sessions(), revision.issues(), Map.of()), user.campusId());
    jdbc.update(
        "UPDATE timetable_revisions SET sessions=?::jsonb, issues=?::jsonb, version=version+1 WHERE id=?",
        encode(remapped.sessions()),
        encode(remapped.issues()),
        revisionId);
    audit.record(user, "timetable.remapped", revisionId, Map.of("session_count", remapped.sessions().size()));
    return detail(revisionId, user);
  }

  public List<Map<String, Object>> teachers(AuthenticatedUser user) {
    return jdbc.query(
        "SELECT tf.id, tf.name, tf.verification_status, tf.normalized_name, tf.initials, tf.source, "
            + "tf.discovered_subjects, tf.discovered_sections, tf.evidence_sources, "
            + "tf.verification_reason, tf.evidence_confirmed_at, tf.verified_at, "
            + "COALESCE(fam.status, 'UNMAPPED') AS mapping_status, fam.user_id AS mapped_user_id "
            + "FROM timetable_faculty tf "
            + "LEFT JOIN faculty_account_mappings fam ON fam.timetable_faculty_id = tf.id "
            + "WHERE tf.campus_id=? ORDER BY tf.name",
        (row, idx) -> {
          Map<String, Object> item = new LinkedHashMap<>();
          item.put("id", row.getString("id"));
          item.put("name", row.getString("name"));
          item.put("verification_status", row.getString("verification_status"));
          item.put("normalized_name", row.getString("normalized_name"));
          item.put("initials", row.getString("initials"));
          item.put("source", row.getString("source"));
          item.put(
              "discovered_subjects",
              decode(
                  row.getString("discovered_subjects") != null
                      ? row.getString("discovered_subjects")
                      : "[]",
                  new TypeReference<List<String>>() {}));
          item.put(
              "discovered_sections",
              decode(
                  row.getString("discovered_sections") != null
                      ? row.getString("discovered_sections")
                      : "[]",
                  new TypeReference<List<String>>() {}));
          item.put(
              "evidence_sources",
              decode(
                  row.getString("evidence_sources") != null
                      ? row.getString("evidence_sources")
                      : "[]",
                  new TypeReference<List<String>>() {}));
          item.put("verification_reason", row.getString("verification_reason"));
          item.put("evidence_confirmed_at", row.getObject("evidence_confirmed_at", OffsetDateTime.class));
          item.put("verified_at", row.getObject("verified_at", OffsetDateTime.class));
          item.put("mapping_status", row.getString("mapping_status"));
          item.put("mapped_user_id", row.getString("mapped_user_id"));
          return item;
        },
        user.campusId());
  }

  @Transactional
  public Map<String, Object> addFaculty(String facultyId, String name, AuthenticatedUser user) {
    if (facultyId == null
        || facultyId.isBlank()
        || facultyId.length() > 80
        || name == null
        || name.isBlank()
        || name.length() > 150) throw new ApiException(422, "Provide faculty ID and name");
    String cleanName = name.strip();
    String norm = TimetableAutoMapper.normalizePersonName(cleanName);
    String init = TimetableAutoMapper.initialsOf(cleanName);
    int added =
        jdbc.update(
            "INSERT INTO timetable_faculty(id,campus_id,name,verification_status,normalized_name,initials,source,verification_reason,verified_at,verified_by) "
                + "VALUES (?,?,?,'VERIFIED',?,?,'DIRECTORY','Added manually to faculty directory',now(),?) ON CONFLICT DO NOTHING",
            facultyId,
            user.campusId(),
            cleanName,
            norm,
            init,
            user.id());
    if (added == 0) throw new ApiException(409, "Faculty ID already exists");
    jdbc.update(
        "INSERT INTO faculty_account_mappings(timetable_faculty_id, status, notes) "
            + "VALUES (?, 'UNMAPPED', 'Added manually to faculty directory') ON CONFLICT (timetable_faculty_id) DO NOTHING",
        facultyId);
    remapDraftsForCampus(user);
    audit.record(user, "faculty.created", id(), Map.of("faculty_id", facultyId, "name", cleanName));
    return teachers(user).stream()
        .filter(t -> facultyId.equals(t.get("id")))
        .findFirst()
        .orElse(Map.of("id", facultyId, "name", cleanName, "verification_status", "VERIFIED"));
  }

  @Transactional
  public Map<String, Object> updateFaculty(
      String facultyId, String name, String verificationStatus, AuthenticatedUser user) {
    var existing =
        jdbc.queryForList(
            "SELECT id, name, verification_status, verification_reason FROM timetable_faculty WHERE id=? AND campus_id=?",
            facultyId,
            user.campusId());
    if (existing.isEmpty()) throw new ApiException(404, "Faculty record not found");

    String newName =
        name != null && !name.isBlank() ? name.strip() : String.valueOf(existing.get(0).get("name"));
    if (newName.length() > 150) throw new ApiException(422, "Faculty name must be at most 150 characters");
    String newStatus =
        verificationStatus != null && !verificationStatus.isBlank()
            ? verificationStatus.strip().toUpperCase(Locale.ROOT)
            : String.valueOf(existing.get(0).get("verification_status"));
    if (!Set.of("PENDING", "TIMETABLE_CONFIRMED", "VERIFIED").contains(newStatus)) {
      throw new ApiException(
          422, "Verification status must be PENDING, TIMETABLE_CONFIRMED, or VERIFIED");
    }

    String norm = TimetableAutoMapper.normalizePersonName(newName);
    String init = TimetableAutoMapper.initialsOf(newName);
    String currentReason =
        existing.get(0).get("verification_reason") != null
            ? String.valueOf(existing.get(0).get("verification_reason"))
            : "";
    String nextReason = currentReason;
    if ("TIMETABLE_CONFIRMED".equals(newStatus)) {
      if (currentReason.isBlank() || currentReason.contains("pending confirmation")) {
        nextReason = "Confirmed from timetable evidence by admin";
      }
      jdbc.update(
          "UPDATE timetable_faculty SET name=?, normalized_name=?, initials=?, verification_status=?, "
              + "verification_reason=?, evidence_confirmed_at=COALESCE(evidence_confirmed_at, now()), "
              + "evidence_confirmed_by=COALESCE(evidence_confirmed_by, ?) "
              + "WHERE id=? AND campus_id=?",
          newName,
          norm,
          init,
          newStatus,
          nextReason,
          user.id(),
          facultyId,
          user.campusId());
    } else if ("VERIFIED".equals(newStatus)) {
      if (currentReason.isBlank()
          || currentReason.contains("pending confirmation")
          || currentReason.contains("Confirmed from timetable evidence")) {
        nextReason = "Institutionally verified by admin";
      }
      jdbc.update(
          "UPDATE timetable_faculty SET name=?, normalized_name=?, initials=?, verification_status=?, "
              + "verification_reason=?, verified_at=COALESCE(verified_at, now()), "
              + "verified_by=COALESCE(verified_by, ?) "
              + "WHERE id=? AND campus_id=?",
          newName,
          norm,
          init,
          newStatus,
          nextReason,
          user.id(),
          facultyId,
          user.campusId());
    } else {
      jdbc.update(
          "UPDATE timetable_faculty SET name=?, normalized_name=?, initials=?, verification_status=? "
              + "WHERE id=? AND campus_id=?",
          newName,
          norm,
          init,
          newStatus,
          facultyId,
          user.campusId());
    }

    int remappedDrafts =
        ("VERIFIED".equals(newStatus) || "TIMETABLE_CONFIRMED".equals(newStatus))
            ? remapDraftsForCampus(user)
            : 0;
    audit.record(
        user,
        "faculty.updated",
        facultyId,
        Map.of("name", newName, "verification_status", newStatus, "remapped_drafts", remappedDrafts));
    return teachers(user).stream()
        .filter(t -> facultyId.equals(t.get("id")))
        .findFirst()
        .orElse(Map.of("id", facultyId, "name", newName, "verification_status", newStatus));
  }

  /**
   * Bulk-confirms unambiguous PENDING faculty records that have timetable evidence into
   * TIMETABLE_CONFIRMED (never VERIFIED). Ambiguous, conflicting, or evidence-free records
   * are skipped for manual review.
   */
  @Transactional
  public Map<String, Object> bulkConfirmEvidence(
      List<String> requestedIds, AuthenticatedUser user) {
    var all = teachers(user);
    Map<String, Integer> normCounts = new HashMap<>();
    for (var t : all) {
      String norm =
          TimetableAutoMapper.normalizePersonName(String.valueOf(t.get("name")));
      if (!norm.isBlank()) {
        normCounts.merge(norm, 1, Integer::sum);
      }
    }

    Set<String> filterIds =
        requestedIds != null && !requestedIds.isEmpty() ? Set.copyOf(requestedIds) : null;
    List<String> confirmedIds = new ArrayList<>();
    List<String> skippedIds = new ArrayList<>();

    for (var t : all) {
      String fid = String.valueOf(t.get("id"));
      if (filterIds != null && !filterIds.contains(fid)) continue;
      if (!"PENDING".equals(String.valueOf(t.get("verification_status")))) continue;

      String norm =
          TimetableAutoMapper.normalizePersonName(String.valueOf(t.get("name")));
      String mappingStatus = String.valueOf(t.get("mapping_status"));
      @SuppressWarnings("unchecked")
      List<String> subjects = (List<String>) t.getOrDefault("discovered_subjects", List.of());
      @SuppressWarnings("unchecked")
      List<String> evidence = (List<String>) t.getOrDefault("evidence_sources", List.of());

      boolean hasEvidence = !subjects.isEmpty() || !evidence.isEmpty();
      boolean uniqueName = !norm.isBlank() && normCounts.getOrDefault(norm, 0) == 1;
      boolean notAmbiguous = !"AMBIGUOUS".equalsIgnoreCase(mappingStatus);

      if (hasEvidence && uniqueName && notAmbiguous) {
        jdbc.update(
            "UPDATE timetable_faculty SET verification_status='TIMETABLE_CONFIRMED', "
                + "verification_reason='Bulk confirmed from unambiguous timetable PDF evidence', "
                + "evidence_confirmed_at=COALESCE(evidence_confirmed_at, now()), "
                + "evidence_confirmed_by=COALESCE(evidence_confirmed_by, ?) "
                + "WHERE id=? AND campus_id=?",
            user.id(),
            fid,
            user.campusId());
        confirmedIds.add(fid);
      } else {
        skippedIds.add(fid);
      }
    }

    int remappedDrafts = confirmedIds.isEmpty() ? 0 : remapDraftsForCampus(user);
    if (!confirmedIds.isEmpty()) {
      audit.record(
          user,
          "faculty.bulk_timetable_confirmed",
          user.campusId(),
          Map.of(
              "confirmed_count", confirmedIds.size(),
              "confirmed_ids", confirmedIds,
              "skipped_ids", skippedIds,
              "remapped_drafts", remappedDrafts));
    }

    Map<String, Object> result = new LinkedHashMap<>();
    result.put("confirmed_count", confirmedIds.size());
    result.put("confirmed_ids", confirmedIds);
    result.put("skipped_ids", skippedIds);
    result.put("remapped_drafts", remappedDrafts);
    result.put("faculty", teachers(user));
    return result;
  }

  /**
   * Maps (merges) a discovered faculty record into an existing target faculty record,
   * preserving discovered subject/section metadata, updating DRAFT sessions, and removing
   * the duplicate discovered record.
   */
  @Transactional
  public Map<String, Object> mapDiscoveredFaculty(
      String sourceFacultyId, String targetFacultyId, AuthenticatedUser user) {
    if (targetFacultyId == null || targetFacultyId.isBlank()) {
      throw new ApiException(422, "Target faculty ID is required");
    }
    if (sourceFacultyId.equals(targetFacultyId)) {
      throw new ApiException(422, "Cannot map a faculty record to itself");
    }
    var sourceRows =
        jdbc.queryForList(
            "SELECT id, discovered_subjects, discovered_sections FROM timetable_faculty WHERE id=? AND campus_id=?",
            sourceFacultyId,
            user.campusId());
    if (sourceRows.isEmpty()) throw new ApiException(404, "Source faculty record not found");
    var targetRows =
        jdbc.queryForList(
            "SELECT id, discovered_subjects, discovered_sections FROM timetable_faculty WHERE id=? AND campus_id=?",
            targetFacultyId,
            user.campusId());
    if (targetRows.isEmpty()) throw new ApiException(404, "Target faculty record not found");

    var mergedSubjects = new java.util.LinkedHashSet<String>();
    var mergedSections = new java.util.LinkedHashSet<String>();
    for (var row : List.of(targetRows.get(0), sourceRows.get(0))) {
      Object subjRaw = row.get("discovered_subjects");
      if (subjRaw != null) {
        mergedSubjects.addAll(decode(subjRaw.toString(), new TypeReference<List<String>>() {}));
      }
      Object secRaw = row.get("discovered_sections");
      if (secRaw != null) {
        mergedSections.addAll(decode(secRaw.toString(), new TypeReference<List<String>>() {}));
      }
    }

    jdbc.update(
        "UPDATE timetable_faculty SET discovered_subjects=?::jsonb, discovered_sections=?::jsonb "
            + "WHERE id=? AND campus_id=?",
        encode(List.copyOf(mergedSubjects)),
        encode(List.copyOf(mergedSections)),
        targetFacultyId,
        user.campusId());

    var drafts =
        query(
            "WHERE s.campus_id=? AND r.status='DRAFT' ORDER BY r.created_at DESC",
            user.campusId());
    int updatedDrafts = 0;
    for (var draft : drafts) {
      boolean changed = false;
      List<Session> updatedSessions = new ArrayList<>(draft.sessions().size());
      for (var session : draft.sessions()) {
        if (session.facultyIds() != null && session.facultyIds().contains(sourceFacultyId)) {
          var nextIds = new java.util.LinkedHashSet<String>();
          for (String fid : session.facultyIds()) {
            nextIds.add(sourceFacultyId.equals(fid) ? targetFacultyId : fid);
          }
          updatedSessions.add(
              new Session(
                  session.id(),
                  session.weekday(),
                  session.startTime(),
                  session.endTime(),
                  session.roomId(),
                  session.subject(),
                  List.copyOf(nextIds),
                  session.section(),
                  session.group(),
                  session.source()));
          changed = true;
        } else {
          updatedSessions.add(session);
        }
      }
      if (changed) {
        jdbc.update(
            "UPDATE timetable_revisions SET sessions=?::jsonb, version=version+1 WHERE id=?",
            encode(updatedSessions),
            draft.id());
        updatedDrafts++;
      }
    }

    jdbc.update(
        "DELETE FROM timetable_faculty WHERE id=? AND campus_id=?",
        sourceFacultyId,
        user.campusId());
    remapDraftsForCampus(user);
    audit.record(
        user,
        "faculty.merged",
        targetFacultyId,
        Map.of(
            "source_faculty_id",
            sourceFacultyId,
            "target_faculty_id",
            targetFacultyId,
            "updated_drafts",
            updatedDrafts));
    return teachers(user).stream()
        .filter(t -> targetFacultyId.equals(t.get("id")))
        .findFirst()
        .orElse(Map.of("id", targetFacultyId));
  }

  public Map<String, Object> facultyResolutionCandidates(
      String facultyId, AuthenticatedUser user) {
    var all = teachers(user);
    var current =
        all.stream()
            .filter(t -> facultyId.equals(t.get("id")))
            .findFirst()
            .orElseThrow(() -> new ApiException(404, "Faculty record not found"));

    String normName =
        TimetableAutoMapper.normalizePersonName(String.valueOf(current.get("name")));
    String[] tokens = normName.isBlank() ? new String[0] : normName.split(" ");
    String surname = tokens.length > 0 ? tokens[tokens.length - 1] : "";
    String initials =
        current.get("initials") != null && !String.valueOf(current.get("initials")).isBlank()
            ? String.valueOf(current.get("initials"))
            : TimetableAutoMapper.initialsOf(String.valueOf(current.get("name")));

    List<Map<String, Object>> conflicting = new ArrayList<>();
    for (var other : all) {
      if (facultyId.equals(other.get("id"))) continue;
      String otherNorm =
          TimetableAutoMapper.normalizePersonName(String.valueOf(other.get("name")));
      String[] otherTokens = otherNorm.isBlank() ? new String[0] : otherNorm.split(" ");
      String otherSurname = otherTokens.length > 0 ? otherTokens[otherTokens.length - 1] : "";
      String otherInitials =
          other.get("initials") != null && !String.valueOf(other.get("initials")).isBlank()
              ? String.valueOf(other.get("initials"))
              : TimetableAutoMapper.initialsOf(String.valueOf(other.get("name")));
      boolean sameSurname = !surname.isBlank() && surname.equals(otherSurname);
      boolean sameInitials = !initials.isBlank() && initials.equals(otherInitials);
      if (sameSurname || sameInitials) {
        conflicting.add(other);
      }
    }

    var notesRows =
        jdbc.queryForList(
            "SELECT notes FROM faculty_account_mappings WHERE timetable_faculty_id=?", facultyId);
    String mappingNotes =
        notesRows.isEmpty() || notesRows.get(0).get("notes") == null
            ? ""
            : String.valueOf(notesRows.get(0).get("notes"));

    var candidateUsers =
        jdbc.queryForList(
            "SELECT id, full_name, email, role FROM users "
                + "WHERE campus_id=? AND active=true AND role IN ('FACULTY','COORDINATOR','HOD') "
                + "ORDER BY full_name",
            user.campusId());

    Map<String, Object> result = new LinkedHashMap<>();
    result.put("faculty", current);
    result.put("mapping_notes", mappingNotes);
    result.put("conflicting_faculty", conflicting);
    result.put("candidate_users", candidateUsers);
    return result;
  }

  @Transactional
  public Map<String, Object> resolveFacultyMapping(
      String facultyId,
      String targetStatus,
      String userId,
      String notes,
      AuthenticatedUser user) {
    var existing =
        jdbc.queryForList(
            "SELECT id, name FROM timetable_faculty WHERE id=? AND campus_id=?",
            facultyId,
            user.campusId());
    if (existing.isEmpty()) throw new ApiException(404, "Faculty record not found");

    if (targetStatus == null || targetStatus.isBlank()) {
      throw new ApiException(422, "Provide target_status (UNMAPPED or MAPPED)");
    }
    String normalizedStatus = targetStatus.strip().toUpperCase(Locale.ROOT);
    if (!Set.of("UNMAPPED", "MAPPED").contains(normalizedStatus)) {
      throw new ApiException(422, "Resolution target_status must be UNMAPPED or MAPPED");
    }

    String resolvedUserId = null;
    if ("MAPPED".equals(normalizedStatus)) {
      if (userId == null || userId.isBlank()) {
        throw new ApiException(422, "Provide user_id when resolving mapping to MAPPED");
      }
      resolvedUserId = userId.strip();
      var uRows =
          jdbc.queryForList(
              "SELECT id, role, active, campus_id FROM users WHERE id=?", resolvedUserId);
      if (uRows.isEmpty()) throw new ApiException(404, "User account not found");
      var uRow = uRows.get(0);
      if (!Boolean.TRUE.equals(uRow.get("active"))) {
        throw new ApiException(400, "Cannot map to an inactive user account");
      }
      if (!user.campusId().equals(uRow.get("campus_id"))) {
        throw new ApiException(403, "User belongs to another campus");
      }
      if (!Set.of("FACULTY", "COORDINATOR", "HOD").contains(String.valueOf(uRow.get("role")))) {
        throw new ApiException(400, "User must hold a FACULTY, COORDINATOR, or HOD role");
      }
    }

    String cleanNotes =
        notes != null && !notes.isBlank()
            ? notes.strip()
            : ("MAPPED".equals(normalizedStatus)
                ? "Explicitly linked to verified user account by admin"
                : "Explicitly confirmed as distinct directory faculty by admin");
    if (cleanNotes.length() > 255) cleanNotes = cleanNotes.substring(0, 255);

    jdbc.update(
        "INSERT INTO faculty_account_mappings(timetable_faculty_id, user_id, status, notes, mapped_at, mapped_by) "
            + "VALUES (?, ?, ?, ?, now(), ?) "
            + "ON CONFLICT (timetable_faculty_id) DO UPDATE SET "
            + "user_id = EXCLUDED.user_id, status = EXCLUDED.status, notes = EXCLUDED.notes, "
            + "mapped_at = EXCLUDED.mapped_at, mapped_by = EXCLUDED.mapped_by",
        facultyId,
        resolvedUserId,
        normalizedStatus,
        cleanNotes,
        user.id());

    jdbc.update(
        "UPDATE timetable_faculty SET verification_status='VERIFIED' WHERE id=? AND campus_id=?",
        facultyId,
        user.campusId());

    int remappedDrafts = remapDraftsForCampus(user);
    audit.record(
        user,
        "faculty.mapping_resolved",
        facultyId,
        Map.of(
            "status", normalizedStatus,
            "user_id", resolvedUserId != null ? resolvedUserId : "",
            "remapped_drafts", remappedDrafts));

    return teachers(user).stream()
        .filter(t -> facultyId.equals(t.get("id")))
        .findFirst()
        .orElse(Map.of("id", facultyId, "mapping_status", normalizedStatus));
  }

  public Map<String, Object> teacherSchedule(
      String facultyId, LocalDate date, AuthenticatedUser user) {
    var teacher =
        jdbc.queryForList(
            "SELECT id,name FROM timetable_faculty WHERE id=? AND campus_id=?",
            facultyId,
            user.campusId());
    if (teacher.isEmpty()) throw new ApiException(404, "Teacher not found");
    String targetNormName =
        TimetableAutoMapper.normalizePersonName(String.valueOf(teacher.get(0).get("name")));
    boolean incompleteCoverage = false;
    int unassignedHintSessions = 0;
    List<Map<String, Object>> sessions = new ArrayList<>();
    for (var revision : active(date)) {
      if (!revision.campusId().equals(user.campusId())) continue;
      for (var entry : revision.sessions()) {
        if (!entry.isOnline() && (entry.facultyIds() == null || entry.facultyIds().isEmpty())) {
          incompleteCoverage = true;
          if (entry.source() != null && entry.source().get("faculty_hint") != null) {
            String hint = String.valueOf(entry.source().get("faculty_hint"));
            for (String part : hint.split("\\s*/\\s*|\\s*,\\s*|\\s+&\\s+")) {
              String cleaned = part.replaceAll("\\(.*$", "").strip();
              if (!targetNormName.isEmpty()
                  && targetNormName.equals(TimetableAutoMapper.normalizePersonName(cleaned))) {
                unassignedHintSessions++;
                break;
              }
            }
          }
        }
        if (entry.weekday() == date.getDayOfWeek().getValue() - 1
            && entry.facultyIds() != null
            && entry.facultyIds().contains(facultyId)) {
          Map<String, Object> session = new LinkedHashMap<>();
          session.put("start_time", entry.startTime());
          session.put("end_time", entry.endTime());
          session.put("subject", entry.subject());
          session.put("room_id", entry.roomId());
          if (entry.roomId() == null) {
            session.put("room_code", "ONLINE");
            session.put("building", "ONLINE");
            session.put("location", "ONLINE");
          } else {
            var roomRows = jdbc.queryForList("SELECT code,building FROM rooms WHERE id=?", entry.roomId());
            if (!roomRows.isEmpty()) {
              var room = roomRows.get(0);
              session.put("room_code", room.get("code"));
              session.put("building", room.get("building"));
              session.put("location", "Room " + room.get("code") + " (" + room.get("building") + ")");
            } else {
              session.put("room_code", entry.roomId());
              session.put("building", "Unassigned");
              session.put("location", "Room " + entry.roomId() + " (Unassigned)");
            }
          }
          session.put("section", entry.section());
          session.put("group", entry.group());
          sessions.add(session);
        }
      }
    }
    sessions.sort(java.util.Comparator.comparing(entry -> (String) entry.get("start_time")));

    List<Map<String, Object>> freePeriods = new ArrayList<>();
    LocalTime cursor = LocalTime.of(9, 0);
    LocalTime workEnd = LocalTime.of(17, 0);
    for (var session : sessions) {
      LocalTime sStart = LocalTime.parse((String) session.get("start_time"));
      LocalTime sEnd = LocalTime.parse((String) session.get("end_time"));
      if (sStart.isAfter(cursor)) {
        long duration = java.time.Duration.between(cursor, sStart).toMinutes();
        if (duration >= 30) {
          freePeriods.add(
              Map.of(
                  "start_time", cursor.toString(),
                  "end_time", sStart.toString(),
                  "duration_minutes", duration));
        }
      }
      if (sEnd.isAfter(cursor)) {
        cursor = sEnd;
      }
    }
    if (cursor.isBefore(workEnd)) {
      long duration = java.time.Duration.between(cursor, workEnd).toMinutes();
      if (duration >= 30) {
        freePeriods.add(
            Map.of(
                "start_time", cursor.toString(),
                "end_time", workEnd.toString(),
                "duration_minutes", duration));
      }
    }

    Map<String, Object> nextClass = null;
    LocalTime now = LocalTime.now(INDIA);
    if (date.equals(LocalDate.now(INDIA))) {
      for (var session : sessions) {
        LocalTime sStart = LocalTime.parse((String) session.get("start_time"));
        if (sStart.isAfter(now)) {
          nextClass = session;
          break;
        }
      }
    }

    String dayName = switch (date.getDayOfWeek()) {
      case MONDAY -> "Monday";
      case TUESDAY -> "Tuesday";
      case WEDNESDAY -> "Wednesday";
      case THURSDAY -> "Thursday";
      case FRIDAY -> "Friday";
      case SATURDAY -> "Saturday";
      case SUNDAY -> "Sunday";
    };

    var result = new LinkedHashMap<String, Object>();
    result.put("teacher", teacher.get(0));
    result.put("date", date);
    result.put("day_name", dayName);
    result.put("day_of_week", date.getDayOfWeek().getValue());
    result.put("sessions", sessions);
    result.put("scheduled_classes", sessions);
    result.put("free_periods", freePeriods);
    result.put("incomplete_faculty_coverage", incompleteCoverage);
    result.put("unassigned_hint_sessions", unassignedHintSessions);
    if (nextClass != null) result.put("next_scheduled_class", nextClass);
    result.put(
        "notice",
        incompleteCoverage
            ? "Incomplete timetable coverage: published timetable(s) contain sessions with unassigned faculty"
                + (unassignedHintSessions > 0
                    ? " (" + unassignedHintSessions + " mention this teacher in PDF hints)"
                    : "")
                + ". This schedule may omit classes and does not establish availability."
            : "Scheduled teaching venues; not live location or meeting availability.");
    return result;
  }
}
