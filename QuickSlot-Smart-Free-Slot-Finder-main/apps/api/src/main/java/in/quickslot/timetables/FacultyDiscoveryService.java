package in.quickslot.timetables;

import static in.quickslot.timetables.ImportData.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import in.quickslot.shared.AuditService;
import in.quickslot.shared.AuthenticatedUser;
import java.io.IOException;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FacultyDiscoveryService {
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final AuditService audit;

  public FacultyDiscoveryService(JdbcTemplate jdbc, ObjectMapper json, AuditService audit) {
    this.jdbc = jdbc;
    this.json = json;
    this.audit = audit;
  }

  public record DiscoveredTeacher(
      String displayName,
      String normalizedName,
      String initials,
      Set<String> subjects,
      Set<String> sections) {}

  private static final Set<String> IGNORED_PLACEHOLDERS =
      Set.of("TBA", "NA", "N A", "NONE", "STAFF", "FACULTY", "GUEST", "UNASSIGNED");

  public static List<DiscoveredTeacher> extractFromSessions(List<Session> sessions) {
    Map<String, DiscoveredTeacher> byNorm = new LinkedHashMap<>();
    if (sessions == null) return List.of();
    for (Session session : sessions) {
      if (session.source() == null) continue;
      Object hintObj = session.source().get("faculty_hint");
      if (hintObj == null) continue;
      String hint = String.valueOf(hintObj).strip();
      if (hint.isEmpty()) continue;

      String sectionLabel = buildSectionLabel(session);
      String subjectLabel = session.subject() != null ? session.subject().strip() : "";

      String[] parts = hint.split("\\s*/\\s*|\\s*,\\s*|\\s+&\\s+");
      for (String raw : parts) {
        String cleaned = raw.replaceAll("\\(.*$", "").strip();
        if (cleaned.isEmpty()) continue;
        String norm = TimetableAutoMapper.normalizePersonName(cleaned);
        if (norm.length() <= 1 || IGNORED_PLACEHOLDERS.contains(norm)) continue;
        String init = TimetableAutoMapper.initialsOf(cleaned);

        DiscoveredTeacher entry =
            byNorm.computeIfAbsent(
                norm,
                k ->
                    new DiscoveredTeacher(
                        cleaned, norm, init, new LinkedHashSet<>(), new LinkedHashSet<>()));
        if (!subjectLabel.isEmpty()) {
          entry.subjects().add(subjectLabel);
        }
        if (!sectionLabel.isEmpty()) {
          entry.sections().add(sectionLabel);
        }
      }
    }
    return List.copyOf(byNorm.values());
  }

  private static String buildSectionLabel(Session session) {
    String section =
        session.section() != null && !session.section().isBlank()
            ? session.section().strip()
            : (session.source() != null && session.source().get("section") != null
                ? String.valueOf(session.source().get("section")).strip()
                : "");
    String semester =
        session.source() != null && session.source().get("semester") != null
            ? String.valueOf(session.source().get("semester")).strip()
            : "";
    if (!semester.isEmpty() && !section.isEmpty()) {
      return "Sem " + semester + " - " + section;
    }
    return section;
  }

  @Transactional
  public int discoverAndSync(List<Session> sessions, AuthenticatedUser user) {
    List<DiscoveredTeacher> discovered = extractFromSessions(sessions);
    if (discovered.isEmpty()) return 0;

    var existingRows =
        jdbc.queryForList(
            "SELECT id, name, normalized_name, verification_status, discovered_subjects, discovered_sections "
                + "FROM timetable_faculty WHERE campus_id=?",
            user.campusId());

    Map<String, List<Map<String, Object>>> existingByNorm = new HashMap<>();
    Set<String> usedIds = new HashSet<>();
    for (var row : existingRows) {
      String id = String.valueOf(row.get("id"));
      usedIds.add(id);
      String name = String.valueOf(row.get("name"));
      String norm =
          row.get("normalized_name") != null && !String.valueOf(row.get("normalized_name")).isBlank()
              ? String.valueOf(row.get("normalized_name"))
              : TimetableAutoMapper.normalizePersonName(name);
      existingByNorm.computeIfAbsent(norm, k -> new ArrayList<>()).add(row);
    }

    int createdCount = 0;
    List<String> createdIds = new ArrayList<>();

    for (DiscoveredTeacher teacher : discovered) {
      List<Map<String, Object>> matches =
          existingByNorm.getOrDefault(teacher.normalizedName(), List.of());
      if (matches.size() == 1) {
        var existing = matches.get(0);
        String existingId = String.valueOf(existing.get("id"));
        Set<String> mergedSubjects =
            new LinkedHashSet<>(decodeList(existing.get("discovered_subjects")));
        mergedSubjects.addAll(teacher.subjects());
        Set<String> mergedSections =
            new LinkedHashSet<>(decodeList(existing.get("discovered_sections")));
        mergedSections.addAll(teacher.sections());
        jdbc.update(
            "UPDATE timetable_faculty SET normalized_name=?, initials=COALESCE(NULLIF(initials,''),?), "
                + "discovered_subjects=?::jsonb, discovered_sections=?::jsonb WHERE id=?",
            teacher.normalizedName(),
            teacher.initials(),
            encode(List.copyOf(mergedSubjects)),
            encode(List.copyOf(mergedSections)),
            existingId);
      } else if (matches.isEmpty()) {
        String newId = uniqueSlugId(teacher.normalizedName(), usedIds);
        usedIds.add(newId);
        jdbc.update(
            "INSERT INTO timetable_faculty(id, campus_id, name, verification_status, normalized_name, initials, source, discovered_subjects, discovered_sections) "
                + "VALUES (?, ?, ?, 'PENDING', ?, ?, 'PDF_DISCOVERY', ?::jsonb, ?::jsonb) ON CONFLICT DO NOTHING",
            newId,
            user.campusId(),
            teacher.displayName(),
            teacher.normalizedName(),
            teacher.initials(),
            encode(List.copyOf(teacher.subjects())),
            encode(List.copyOf(teacher.sections())));
        jdbc.update(
            "INSERT INTO faculty_account_mappings(timetable_faculty_id, status, notes) "
                + "VALUES (?, 'UNMAPPED', 'Auto-discovered from timetable PDF; pending verification') "
                + "ON CONFLICT (timetable_faculty_id) DO NOTHING",
            newId);
        createdCount++;
        createdIds.add(newId);
      }
      // If matches.size() > 1, leave ambiguous without creating duplicate or auto-linking
    }

    if (createdCount > 0) {
      audit.record(
          user,
          "faculty.auto_discovered",
          user.campusId(),
          Map.of("created_count", createdCount, "faculty_ids", createdIds));
    }
    return createdCount;
  }

  private static String uniqueSlugId(String normalizedName, Set<String> usedIds) {
    String base =
        "fac-"
            + normalizedName
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-|-$", "");
    if (base.length() > 70) base = base.substring(0, 70);
    if (base.equals("fac-")) base = "fac-discovered";
    String candidate = base;
    int suffix = 2;
    while (usedIds.contains(candidate)) {
      candidate = base + "-" + suffix++;
    }
    return candidate;
  }

  private String encode(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (JsonProcessingException error) {
      throw new IllegalArgumentException("Failed to serialize faculty metadata", error);
    }
  }

  private List<String> decodeList(Object raw) {
    if (raw == null) return List.of();
    String text = extractJson(raw);
    if (text == null || text.isBlank()) return List.of();
    try {
      return json.readValue(text, new TypeReference<List<String>>() {});
    } catch (IOException error) {
      return List.of();
    }
  }

  private static String extractJson(Object raw) {
    if (raw instanceof String str) return str;
    try {
      var method = raw.getClass().getMethod("getValue");
      Object val = method.invoke(raw);
      return val != null ? val.toString() : null;
    } catch (ReflectiveOperationException ignored) {
      return raw.toString();
    }
  }
}
