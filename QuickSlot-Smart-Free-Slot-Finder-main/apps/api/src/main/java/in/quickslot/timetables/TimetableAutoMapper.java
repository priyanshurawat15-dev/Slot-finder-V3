package in.quickslot.timetables;

import static in.quickslot.timetables.ImportData.*;

import java.util.*;
import java.util.regex.Pattern;

public final class TimetableAutoMapper {
  private static final Pattern ROOM_LABEL =
      Pattern.compile(
          "\\b(\\d{2,3}(?:-[A-Z])?)\\s*\\(\\s*(CR|LT|LAB|NEW\\s+AUDI|AUDI|AUD)\\s*\\)",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern NAMED_ROOM =
      Pattern.compile("\\b(CR|LT|LAB|SH|AUD)[-\\s]?(\\d{1,3}(?:-[A-Z])?)\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern SPECIAL_ROOM =
      Pattern.compile(
          "\\b(NEW\\s+AUDI|UBUNTU\\s+LAB\\s*[12]|TCL\\s*[12]|RR-G)\\b",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern GROUP_PAREN =
      Pattern.compile("\\((G\\d+)\\)", Pattern.CASE_INSENSITIVE);
  private static final Pattern INITIALS_PAREN =
      Pattern.compile("\\(([A-Z]{2,4})\\)");
  private static final Pattern TITLE_PREFIX =
      Pattern.compile("^(?:DR|MR|MS|MRS|PROF|ER)\\.?\\s+", Pattern.CASE_INSENSITIVE);

  private static final Set<String> NON_FACULTY_PARENS =
      Set.of("CR", "LT", "LAB", "AUDI", "ONLINE", "E", "G1", "G2", "G3", "G4");

  private static final Map<String, String> GEHU_ROOM_ALIASES = buildGehuRoomAliases();

  public record RoomCandidate(String id, String code, String kind) {}

  public record RoomAlias(String roomId, String aliasCode, String aliasKind) {}

  public record FacultyCandidate(String id, String name, String mappingStatus) {}

  private TimetableAutoMapper() {}

  private static Map<String, String> buildGehuRoomAliases() {
    Map<String, String> map = new HashMap<>();
    String[][] pairs = {
      // Classrooms
      {"CR 104", "017", "CLASSROOM"},
      {"CR 201", "113", "CLASSROOM"},
      {"CR 202", "114", "CLASSROOM"},
      {"CR 203", "115", "CLASSROOM"},
      {"CR 204", "116", "CLASSROOM"},
      {"CR 205", "117", "CLASSROOM"},
      {"CR 206", "123", "CLASSROOM"},
      {"CR 207", "107", "CLASSROOM"},
      {"RR-G", "RR-G", "CLASSROOM"},
      // LTs
      {"LT 201", "124", "LT"},
      {"LT 202", "106", "LT"},
      {"LT 301", "224", "LT"},
      {"LT 302", "206", "LT"},
      {"NEW AUDI", "529", "LT"},
      // Labs
      {"LAB 1", "009", "LAB"},
      {"LAB 3", "209", "LAB"},
      {"LAB 9", "121", "LAB"},
      {"UBUNTU LAB 1", "002-A", "LAB"},
      {"UBUNTU LAB 2", "002-B", "LAB"},
      {"TCL 1", "102-A", "LAB"},
      {"TCL 2", "102-B", "LAB"},
      {"LAB 11", "302-A", "LAB"},
      {"LAB 12", "302-B", "LAB"},
    };
    for (String[] pair : pairs) {
      String oldKey = normalizeRoomCode(pair[0]) + "|" + pair[2];
      String newKey = normalizeRoomCode(pair[1]) + "|" + pair[2];
      map.put(oldKey, newKey);
      map.put(newKey, oldKey);
    }
    return Map.copyOf(map);
  }

  public static Extraction apply(
      Extraction extraction,
      List<RoomCandidate> rooms,
      List<FacultyCandidate> faculty) {
    return apply(extraction, rooms, List.of(), faculty);
  }

  public static Extraction apply(
      Extraction extraction,
      List<RoomCandidate> rooms,
      List<RoomAlias> aliases,
      List<FacultyCandidate> faculty) {
    Map<String, RoomCandidate> byId = new HashMap<>();
    Map<String, List<RoomCandidate>> byExactCodeKind = new HashMap<>();
    Map<String, List<RoomCandidate>> byNormalizedCode = new HashMap<>();
    for (RoomCandidate r : rooms) {
      byId.put(r.id(), r);
      String normCode = normalizeRoomCode(r.code());
      String normKind = normalizeKind(r.kind());
      byExactCodeKind
          .computeIfAbsent(normCode + "|" + normKind, k -> new ArrayList<>())
          .add(r);
      byNormalizedCode
          .computeIfAbsent(normCode, k -> new ArrayList<>())
          .add(r);
    }
    Map<String, Set<String>> aliasRoomIds = new HashMap<>();
    if (aliases != null) {
      for (RoomAlias alias : aliases) {
        String key = normalizeRoomCode(alias.aliasCode()) + "|" + normalizeKind(alias.aliasKind());
        aliasRoomIds.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(alias.roomId());
      }
    }

    Map<String, List<FacultyCandidate>> byNormName = new HashMap<>();
    for (FacultyCandidate f : faculty) {
      String norm = normalizePersonName(f.name());
      if (!norm.isEmpty()) {
        byNormName.computeIfAbsent(norm, k -> new ArrayList<>()).add(f);
      }
    }

    Set<String> subjectsUsingInitials = new HashSet<>();
    for (Session session : extraction.sessions()) {
      String rawText =
          session.source() != null && session.source().get("text") != null
              ? String.valueOf(session.source().get("text"))
              : "";
      if (!extractCellInitials(rawText).isEmpty() && session.subject() != null) {
        String sec = session.section() != null ? session.section().strip() : "";
        subjectsUsingInitials.add(sec + "|" + session.subject().strip().toUpperCase(Locale.ROOT));
      }
    }

    List<Session> mappedSessions = new ArrayList<>(extraction.sessions().size());
    Set<String> resolvedSessionIds = new HashSet<>();

    for (Session session : extraction.sessions()) {
      String rawText =
          session.source() != null && session.source().get("text") != null
              ? String.valueOf(session.source().get("text"))
              : "";
      String venueHint =
          session.source() != null && session.source().get("venue_hint") != null
              ? String.valueOf(session.source().get("venue_hint"))
              : "";

      String mappedRoomId = session.roomId();
      if (mappedRoomId != null && mappedRoomId.isBlank()) {
        mappedRoomId = null;
      }
      if (mappedRoomId == null
          && !session.isOnline()
          && !session.hasOnlineSubjectHint()) {
        if (!venueHint.isBlank()) {
          mappedRoomId =
              resolveRoom(venueHint, byId, byExactCodeKind, byNormalizedCode, aliasRoomIds);
        }
        if (mappedRoomId == null) {
          mappedRoomId =
              resolveRoom(rawText, byId, byExactCodeKind, byNormalizedCode, aliasRoomIds);
        }
      }

      String section = session.section();
      if ((section == null || section.isBlank()) && session.source() != null && session.source().get("section") != null) {
        section = String.valueOf(session.source().get("section")).strip();
      }
      String subjectKey =
          (section != null ? section.strip() : "")
              + "|"
              + (session.subject() != null ? session.subject().strip().toUpperCase(Locale.ROOT) : "");
      boolean subjectUsesInitials = subjectsUsingInitials.contains(subjectKey);

      List<String> mappedFaculty = session.facultyIds();
      if (mappedFaculty == null || mappedFaculty.isEmpty()) {
        mappedFaculty = resolveFaculty(session, rawText, byNormName, subjectUsesInitials);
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
    return resolveRoom(rawText, byExactCodeKind, byNormalizedCode, Map.of());
  }

  static String resolveRoom(
      String rawText,
      Map<String, List<RoomCandidate>> byExactCodeKind,
      Map<String, List<RoomCandidate>> byNormalizedCode,
      Map<String, Set<String>> aliasRoomIds) {
    return resolveRoom(rawText, Map.of(), byExactCodeKind, byNormalizedCode, aliasRoomIds);
  }

  static String resolveRoom(
      String rawText,
      Map<String, RoomCandidate> byId,
      Map<String, List<RoomCandidate>> byExactCodeKind,
      Map<String, List<RoomCandidate>> byNormalizedCode,
      Map<String, Set<String>> aliasRoomIds) {
    if (rawText == null || rawText.isBlank()) return null;

    // 1. Match explicit "017 (CR)", "224 (LT)", "302-A (LAB)", "529 (New Audi)"
    var m = ROOM_LABEL.matcher(rawText);
    Set<String> matchedIds = new LinkedHashSet<>();
    while (m.find()) {
      String code = normalizeRoomCode(m.group(1));
      String kind = normalizeKind(m.group(2));
      String resolved =
          lookupRoomCandidate(code, kind, byId, byExactCodeKind, byNormalizedCode, aliasRoomIds, true);
      if (resolved == null) {
        return null;
      }
      matchedIds.add(resolved);
    }
    if (matchedIds.size() == 1) {
      return matchedIds.iterator().next();
    }
    if (matchedIds.size() > 1) {
      return null;
    }

    // 2. Match special GEHU room names like "NEW AUDI", "UBUNTU LAB 1", "TCL 1", "RR-G"
    List<int[]> specialRanges = new ArrayList<>();
    var sm = SPECIAL_ROOM.matcher(rawText);
    while (sm.find()) {
      specialRanges.add(new int[] {sm.start(), sm.end()});
      String token = normalizeRoomCode(sm.group(1));
      String kind =
          switch (token) {
            case "NEW AUDI" -> "LT";
            case "RR-G" -> "CLASSROOM";
            default -> "LAB";
          };
      String resolved =
          lookupRoomCandidate(token, kind, byId, byExactCodeKind, byNormalizedCode, aliasRoomIds, false);
      if (resolved != null) {
        matchedIds.add(resolved);
      }
    }

    // 3. Match named room codes like "CR 104", "LT-201", "LAB-101" (skipping overlaps with special names)
    var nm = NAMED_ROOM.matcher(rawText);
    while (nm.find()) {
      int start = nm.start();
      int end = nm.end();
      boolean overlapsSpecial =
          specialRanges.stream().anyMatch(r -> start >= r[0] && end <= r[1]);
      if (overlapsSpecial) continue;
      String prefix = nm.group(1).toUpperCase(Locale.ROOT);
      String num = nm.group(2).toUpperCase(Locale.ROOT);
      String kind = normalizeKind(prefix);
      String norm = normalizeRoomCode(prefix + " " + num);
      String resolved =
          lookupRoomCandidate(norm, kind, byId, byExactCodeKind, byNormalizedCode, aliasRoomIds, false);
      if (resolved == null) {
        List<RoomCandidate> byCode = byNormalizedCode.getOrDefault(normalizeRoomCode(num), List.of());
        if (byCode.size() == 1 && byCode.get(0).kind().equalsIgnoreCase(kind)) {
          resolved = byCode.get(0).id();
        }
      }
      if (resolved != null) {
        matchedIds.add(resolved);
      }
    }
    return matchedIds.size() == 1 ? matchedIds.iterator().next() : null;
  }

  private static String lookupRoomCandidate(
      String code,
      String kind,
      Map<String, RoomCandidate> byId,
      Map<String, List<RoomCandidate>> byExactCodeKind,
      Map<String, List<RoomCandidate>> byNormalizedCode,
      Map<String, Set<String>> aliasRoomIds,
      boolean allowPrefixed) {
    String key = code + "|" + kind;
    List<RoomCandidate> exact = byExactCodeKind.getOrDefault(key, List.of());
    if (exact.size() == 1) {
      return exact.get(0).id();
    }
    if (exact.size() > 1) {
      return null; // ambiguous
    }
    if (allowPrefixed) {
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
        return prefMatch.get(0).id();
      }
      if (prefMatch.size() > 1) {
        return null;
      }
    }
    // Check explicit DB room_aliases, enforcing matching room category and non-ambiguity
    Set<String> dbAliasMatches = aliasRoomIds.getOrDefault(key, Set.of());
    if (dbAliasMatches.size() > 1) {
      return null;
    }
    if (dbAliasMatches.size() == 1) {
      String aliasRoomId = dbAliasMatches.iterator().next();
      RoomCandidate target = byId.get(aliasRoomId);
      if (target == null) {
        return byId.isEmpty() ? aliasRoomId : null;
      }
      String targetKind = normalizeKind(target.kind());
      boolean compatible =
          targetKind.equals(kind)
              || (("LT".equals(kind) && "AUDITORIUM".equals(targetKind)
                      || "AUDITORIUM".equals(kind) && "LT".equals(targetKind))
                  && ("529".equals(code) || "NEW AUDI".equals(code)));
      if (compatible) {
        return aliasRoomId;
      }
    }
    // Check canonical GEHU ROOM-CHART.pdf bidirectional alias map
    String counterpart = GEHU_ROOM_ALIASES.get(key);
    if (counterpart != null) {
      List<RoomCandidate> aliasExact = byExactCodeKind.getOrDefault(counterpart, List.of());
      if (aliasExact.size() == 1) {
        return aliasExact.get(0).id();
      }
      if (aliasExact.size() > 1) {
        return null;
      }
    }
    // Fallback for NEW AUDI / 529 stored as AUDITORIUM or LT
    if (("LT".equals(kind) || "AUDITORIUM".equals(kind))
        && ("529".equals(code) || "NEW AUDI".equals(code))) {
      String altKind = "LT".equals(kind) ? "AUDITORIUM" : "LT";
      for (String altCode : List.of("529", "NEW AUDI")) {
        List<RoomCandidate> alt = byExactCodeKind.getOrDefault(altCode + "|" + altKind, List.of());
        if (alt.size() == 1) {
          return alt.get(0).id();
        }
      }
    }
    return null;
  }

  private static Set<String> extractCellInitials(String rawText) {
    Set<String> cellInitials = new LinkedHashSet<>();
    if (rawText == null || rawText.isBlank()) return cellInitials;
    var im = INITIALS_PAREN.matcher(rawText);
    while (im.find()) {
      String token = im.group(1).toUpperCase(Locale.ROOT);
      if (!NON_FACULTY_PARENS.contains(token)) {
        cellInitials.add(token);
      }
    }
    return cellInitials;
  }

  static List<String> resolveFaculty(
      Session session,
      String rawText,
      Map<String, List<FacultyCandidate>> byNormName) {
    return resolveFaculty(session, rawText, byNormName, true);
  }

  static List<String> resolveFaculty(
      Session session,
      String rawText,
      Map<String, List<FacultyCandidate>> byNormName,
      boolean subjectUsesInitials) {
    if (session.source() == null) return List.of();
    Object hintObj = session.source().get("faculty_hint");
    if (hintObj == null) return List.of();
    String hint = String.valueOf(hintObj).strip();
    if (hint.isEmpty()) return List.of();

    // Split multi-faculty hints like "Mr. Rachit Rastogi / Ms. Neelam Kathait"
    String[] candidates = hint.split("\\s*/\\s*|\\s*,\\s*|\\s+&\\s+");

    // Check if cell text specifies explicit initials like (RR) or (NK)
    Set<String> cellInitials = extractCellInitials(rawText);

    List<String> filteredNames = new ArrayList<>();
    for (String rawName : candidates) {
      // Strip trailing room hints in legend like "Dr. Vikrant Sharma (206 (LT))"
      String cleaned = rawName.replaceAll("\\(.*$", "").strip();
      if (cleaned.isEmpty()) continue;
      if (!cellInitials.isEmpty()) {
        String init = initialsOf(cleaned);
        if (!cellInitials.contains(init)) continue;
      }
      filteredNames.add(cleaned);
    }

    if (filteredNames.isEmpty()) return List.of();
    if (candidates.length > 1 && cellInitials.isEmpty() && subjectUsesInitials) {
      return List.of(); // Multiple faculty where this subject uses initials, but cell is missing initials: keep unresolved
    }
    if (cellInitials.size() == 1 && filteredNames.size() > 1) {
      return List.of(); // Multiple candidates share the same initials: ambiguous, do not guess
    }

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
      case "LT", "NEW AUDI" -> "LT";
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
