package in.quickslot.timetables;

import static in.quickslot.timetables.ImportData.*;

import java.util.*;
import java.util.regex.Pattern;

public final class TimetableAutoMapper {
  private static final Pattern ROOM_LABEL =
      Pattern.compile("\\b(\\d{2,3}(?:-[A-Z])?)\\s*\\(\\s*(CR|LT|LAB)\\s*\\)", Pattern.CASE_INSENSITIVE);
  private static final Pattern NAMED_ROOM =
      Pattern.compile("\\b(CR|LT|LAB|SH|AUD)[-\\s]?(\\d{1,3}(?:-[A-Z])?)\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern GROUP_PAREN =
      Pattern.compile("\\((G\\d+)\\)", Pattern.CASE_INSENSITIVE);
  private static final Pattern INITIALS_PAREN =
      Pattern.compile("\\(([A-Z]{2,4})\\)");
  private static final Pattern TITLE_PREFIX =
      Pattern.compile("^(?:DR|MR|MS|MRS|PROF|ER)\\.?\\s+", Pattern.CASE_INSENSITIVE);

  private static final Set<String> NON_FACULTY_PARENS =
      Set.of("CR", "LT", "LAB", "AUDI", "ONLINE", "E", "G1", "G2", "G3", "G4");

  public record RoomCandidate(String id, String code, String kind) {}

  public record FacultyCandidate(String id, String name, String mappingStatus) {}

  private TimetableAutoMapper() {}

  public static Extraction apply(
      Extraction extraction,
      List<RoomCandidate> rooms,
      List<FacultyCandidate> faculty) {
    Map<String, List<RoomCandidate>> byExactCodeKind = new HashMap<>();
    Map<String, List<RoomCandidate>> byNormalizedCode = new HashMap<>();
    for (RoomCandidate r : rooms) {
      String normCode = normalizeRoomCode(r.code());
      String normKind = normalizeKind(r.kind());
      byExactCodeKind
          .computeIfAbsent(normCode + "|" + normKind, k -> new ArrayList<>())
          .add(r);
      byNormalizedCode
          .computeIfAbsent(normCode, k -> new ArrayList<>())
          .add(r);
    }

    Map<String, List<FacultyCandidate>> byNormName = new HashMap<>();
    for (FacultyCandidate f : faculty) {
      String norm = normalizePersonName(f.name());
      if (!norm.isEmpty()) {
        byNormName.computeIfAbsent(norm, k -> new ArrayList<>()).add(f);
      }
    }

    List<Session> mappedSessions = new ArrayList<>(extraction.sessions().size());
    Set<String> resolvedSessionIds = new HashSet<>();

    for (Session session : extraction.sessions()) {
      String rawText =
          session.source() != null && session.source().get("text") != null
              ? String.valueOf(session.source().get("text"))
              : "";

      String mappedRoomId = session.roomId();
      if (mappedRoomId == null && !session.isOnline() && !session.hasOnlineSubjectHint()) {
        mappedRoomId = resolveRoom(rawText, byExactCodeKind, byNormalizedCode);
      }

      List<String> mappedFaculty = session.facultyIds();
      if (mappedFaculty == null || mappedFaculty.isEmpty()) {
        mappedFaculty = resolveFaculty(session, rawText, byNormName);
      }

      String section = session.section();
      if ((section == null || section.isBlank()) && session.source() != null && session.source().get("section") != null) {
        section = String.valueOf(session.source().get("section")).strip();
      }

      String group = session.group();
      if ((group == null || group.isBlank()) && !rawText.isBlank()) {
        var gm = GROUP_PAREN.matcher(rawText);
        if (gm.find()) {
          group = gm.group(1).toUpperCase(Locale.ROOT);
        }
      }

      boolean hasResolvedRoom = mappedRoomId != null || session.isOnline();
      boolean hasResolvedSubject =
          session.subject() != null
              && !session.subject().isBlank()
              && !session.subject().toUpperCase(Locale.ROOT).contains("ELECTIVE");
      boolean hasResolvedFaculty = mappedFaculty != null && !mappedFaculty.isEmpty();

      if (hasResolvedRoom && hasResolvedSubject && hasResolvedFaculty) {
        resolvedSessionIds.add(session.id());
      }

      mappedSessions.add(
          new Session(
              session.id(),
              session.weekday(),
              session.startTime(),
              session.endTime(),
              mappedRoomId,
              session.subject(),
              mappedFaculty,
              section,
              group,
              session.source()));
    }

    List<Issue> remainingIssues =
        extraction.issues().stream()
            .filter(
                issue ->
                    !("CELL_REVIEW".equals(issue.code())
                        && issue.sessionId() != null
                        && resolvedSessionIds.contains(issue.sessionId())))
            .toList();

    return new Extraction(mappedSessions, remainingIssues, extraction.metadata());
  }

  static String resolveRoom(
      String rawText,
      Map<String, List<RoomCandidate>> byExactCodeKind,
      Map<String, List<RoomCandidate>> byNormalizedCode) {
    if (rawText == null || rawText.isBlank()) return null;

    // 1. Match explicit "017 (CR)", "224 (LT)", "302-A (LAB)"
    var m = ROOM_LABEL.matcher(rawText);
    Set<String> matchedIds = new LinkedHashSet<>();
    while (m.find()) {
      String code = normalizeRoomCode(m.group(1));
      String kind = normalizeKind(m.group(2));
      List<RoomCandidate> exact = byExactCodeKind.getOrDefault(code + "|" + kind, List.of());
      if (exact.size() == 1) {
        matchedIds.add(exact.get(0).id());
      } else if (exact.isEmpty()) {
        // Try prefixed code like "CR 104" or "LT 201"
        String prefixed =
            switch (kind) {
              case "CLASSROOM" -> "CR " + code;
              case "LT" -> "LT " + code;
              case "LAB" -> "LAB " + code;
              default -> code;
            };
        List<RoomCandidate> prefMatch =
            byExactCodeKind.getOrDefault(normalizeRoomCode(prefixed) + "|" + kind, List.of());
        if (prefMatch.size() == 1) {
          matchedIds.add(prefMatch.get(0).id());
        } else {
          return null;
        }
      } else {
        return null; // ambiguous
      }
    }
    if (matchedIds.size() == 1) {
      return matchedIds.iterator().next();
    }
    if (matchedIds.size() > 1) {
      return null;
    }

    // 2. Match named room codes like "CR 104", "LT-201", "LAB-101"
    var nm = NAMED_ROOM.matcher(rawText);
    while (nm.find()) {
      String prefix = nm.group(1).toUpperCase(Locale.ROOT);
      String num = nm.group(2).toUpperCase(Locale.ROOT);
      String kind = normalizeKind(prefix);
      String norm = normalizeRoomCode(prefix + " " + num);
      List<RoomCandidate> exact = byExactCodeKind.getOrDefault(norm + "|" + kind, List.of());
      if (exact.size() == 1) {
        matchedIds.add(exact.get(0).id());
      } else {
        List<RoomCandidate> byCode = byNormalizedCode.getOrDefault(normalizeRoomCode(num), List.of());
        if (byCode.size() == 1 && byCode.get(0).kind().equalsIgnoreCase(kind)) {
          matchedIds.add(byCode.get(0).id());
        }
      }
    }
    return matchedIds.size() == 1 ? matchedIds.iterator().next() : null;
  }

  static List<String> resolveFaculty(
      Session session,
      String rawText,
      Map<String, List<FacultyCandidate>> byNormName) {
    if (session.source() == null) return List.of();
    Object hintObj = session.source().get("faculty_hint");
    if (hintObj == null) return List.of();
    String hint = String.valueOf(hintObj).strip();
    if (hint.isEmpty()) return List.of();

    // Split multi-faculty hints like "Mr. Rachit Rastogi / Ms. Neelam Kathait"
    String[] candidates = hint.split("\\s*/\\s*|\\s*,\\s*|\\s+&\\s+");

    // Check if cell text specifies explicit initials like (RR) or (NK)
    Set<String> cellInitials = new LinkedHashSet<>();
    var im = INITIALS_PAREN.matcher(rawText);
    while (im.find()) {
      String token = im.group(1).toUpperCase(Locale.ROOT);
      if (!NON_FACULTY_PARENS.contains(token)) {
        cellInitials.add(token);
      }
    }

    List<String> filteredNames = new ArrayList<>();
    for (String rawName : candidates) {
      // Strip trailing room hints in legend like "Dr. Vikrant Sharma (206 (LT))"
      String cleaned = rawName.replaceAll("\\([^)]*\\)", "").strip();
      if (cleaned.isEmpty()) continue;
      if (!cellInitials.isEmpty()) {
        String init = initialsOf(cleaned);
        if (!cellInitials.contains(init)) continue;
      }
      filteredNames.add(cleaned);
    }

    if (filteredNames.isEmpty()) return List.of();

    List<String> resolvedIds = new ArrayList<>();
    for (String name : filteredNames) {
      String norm = normalizePersonName(name);
      List<FacultyCandidate> matches = byNormName.getOrDefault(norm, List.of());
      if (matches.size() != 1) {
        return List.of(); // Unmatched or ambiguous name: do not guess
      }
      FacultyCandidate candidate = matches.get(0);
      if ("AMBIGUOUS".equalsIgnoreCase(candidate.mappingStatus())) {
        return List.of(); // Flagged ambiguous in faculty_account_mappings
      }
      if (!resolvedIds.contains(candidate.id())) {
        resolvedIds.add(candidate.id());
      }
    }
    return resolvedIds;
  }

  public static String normalizeRoomCode(String code) {
    if (code == null) return "";
    return code.strip().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
  }

  public static String normalizeKind(String raw) {
    if (raw == null) return "";
    return switch (raw.strip().toUpperCase(Locale.ROOT)) {
      case "CR", "CLASSROOM" -> "CLASSROOM";
      case "LT" -> "LT";
      case "LAB" -> "LAB";
      case "SH", "SEMINAR_HALL" -> "SEMINAR_HALL";
      case "AUD", "AUDI", "AUDITORIUM" -> "AUDITORIUM";
      default -> raw.strip().toUpperCase(Locale.ROOT);
    };
  }

  public static String normalizePersonName(String raw) {
    if (raw == null) return "";
    String s = raw.strip();
    s = TITLE_PREFIX.matcher(s).replaceFirst("");
    s = s.replace(".", " ").replaceAll("\\s+", " ").strip().toUpperCase(Locale.ROOT);
    return s;
  }

  public static String initialsOf(String rawName) {
    String norm = normalizePersonName(rawName);
    if (norm.isEmpty()) return "";
    StringBuilder sb = new StringBuilder();
    for (String part : norm.split(" ")) {
      if (!part.isEmpty()) sb.append(part.charAt(0));
    }
    return sb.toString();
  }
}
