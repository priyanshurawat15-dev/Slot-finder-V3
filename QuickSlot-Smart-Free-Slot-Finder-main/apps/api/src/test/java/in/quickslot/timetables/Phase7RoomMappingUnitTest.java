package in.quickslot.timetables;

import static org.assertj.core.api.Assertions.assertThat;

import in.quickslot.timetables.TimetableAutoMapper.RoomAlias;
import in.quickslot.timetables.TimetableAutoMapper.RoomCandidate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class Phase7RoomMappingUnitTest {

  private static List<RoomCandidate> canonicalGehuRooms() {
    return List.of(
        // Classrooms (new codes)
        new RoomCandidate("r-017", "017", "CLASSROOM"),
        new RoomCandidate("r-113", "113", "CLASSROOM"),
        new RoomCandidate("r-114", "114", "CLASSROOM"),
        new RoomCandidate("r-115", "115", "CLASSROOM"),
        new RoomCandidate("r-116", "116", "CLASSROOM"),
        new RoomCandidate("r-117", "117", "CLASSROOM"),
        new RoomCandidate("r-123", "123", "CLASSROOM"),
        new RoomCandidate("r-107", "107", "CLASSROOM"),
        new RoomCandidate("r-rr-g", "RR-G", "CLASSROOM"),
        // LTs (new codes)
        new RoomCandidate("r-124", "124", "LT"),
        new RoomCandidate("r-106", "106", "LT"),
        new RoomCandidate("r-224", "224", "LT"),
        new RoomCandidate("r-206", "206", "LT"),
        new RoomCandidate("r-529", "529", "LT"),
        // Labs (mix of new codes and V12 old codes)
        new RoomCandidate("r-009", "009", "LAB"),
        new RoomCandidate("r-209", "209", "LAB"),
        new RoomCandidate("r-121", "121", "LAB"),
        new RoomCandidate("room-ubuntu-1", "UBUNTU LAB 1", "LAB"),
        new RoomCandidate("room-ubuntu-2", "UBUNTU LAB 2", "LAB"),
        new RoomCandidate("room-tcl-1", "TCL 1", "LAB"),
        new RoomCandidate("room-tcl-2", "TCL 2", "LAB"),
        new RoomCandidate("r-302-a", "302-A", "LAB"),
        new RoomCandidate("r-302-b", "302-B", "LAB"));
  }

  @Test
  void mapsAllOfficialRoomChartOldAndNewNamesToSameCanonicalRoom() {
    var rooms = canonicalGehuRooms();
    String[][] cases = {
      {"CR 104", "017 (CR)", "r-017"},
      {"CR 201", "113 (CR)", "r-113"},
      {"CR 202", "114 (CR)", "r-114"},
      {"CR 203", "115 (CR)", "r-115"},
      {"CR 204", "116 (CR)", "r-116"},
      {"CR 205", "117 (CR)", "r-117"},
      {"CR 206", "123 (CR)", "r-123"},
      {"CR 207", "107 (CR)", "r-107"},
      {"RR-G", "RR-G", "r-rr-g"},
      {"LT 201", "124 (LT)", "r-124"},
      {"LT 202", "106 (LT)", "r-106"},
      {"LT 301", "224 (LT)", "r-224"},
      {"LT 302", "206 (LT)", "r-206"},
      {"NEW AUDI", "529 (New Audi)", "r-529"},
      {"LAB 1", "009 (LAB)", "r-009"},
      {"LAB 3", "209 (LAB)", "r-209"},
      {"LAB 9", "121 (LAB)", "r-121"},
      {"UBUNTU LAB 1", "002-A (LAB)", "room-ubuntu-1"},
      {"UBUNTU LAB 2", "002-B (LAB)", "room-ubuntu-2"},
      {"TCL 1", "102-A (LAB)", "room-tcl-1"},
      {"TCL 2", "102-B (LAB)", "room-tcl-2"},
      {"LAB 11", "302-A (LAB)", "r-302-a"},
      {"LAB 12", "302-B (LAB)", "r-302-b"},
    };

    for (String[] tc : cases) {
      var oldSession =
          new ImportData.Session(
              0, "10:10", "11:05", null, "TCS 501", List.of(), Map.of("text", "TCS 501\n" + tc[0]));
      var newSession =
          new ImportData.Session(
              0, "10:10", "11:05", null, "TCS 501", List.of(), Map.of("text", "TCS 501\n" + tc[1]));

      var mapped =
          TimetableAutoMapper.apply(
              new ImportData.Extraction(List.of(oldSession, newSession), List.of(), Map.of()),
              rooms,
              List.of());

      assertThat(mapped.sessions().get(0).roomId())
          .as("Old room code %s", tc[0])
          .isEqualTo(tc[2]);
      assertThat(mapped.sessions().get(1).roomId())
          .as("New room code %s", tc[1])
          .isEqualTo(tc[2]);
    }
  }

  @Test
  void leavesUnknownAndAmbiguousRoomMappingsUnresolved() {
    var rooms =
        List.of(
            new RoomCandidate("r-017-a", "017", "CLASSROOM"),
            new RoomCandidate("r-017-b", "017", "CLASSROOM"),
            new RoomCandidate("r-106", "106", "LT"));

    var unknownRoom =
        new ImportData.Session(
            0, "10:10", "11:05", null, "TCS 501", List.of(), Map.of("text", "TCS 501\n999 (CR)"));
    var ambiguousAlias =
        new ImportData.Session(
            1, "10:10", "11:05", null, "TCS 502", List.of(), Map.of("text", "TCS 502\nCR 104"));
    var ambiguousDbAlias =
        new ImportData.Session(
            2, "10:10", "11:05", null, "TCS 503", List.of(), Map.of("text", "TCS 503\nLT 202"));

    var aliases =
        List.of(
            new RoomAlias("r-106", "LT 202", "LT"),
            new RoomAlias("r-other", "LT 202", "LT"));

    var mapped =
        TimetableAutoMapper.apply(
            new ImportData.Extraction(
                List.of(unknownRoom, ambiguousAlias, ambiguousDbAlias), List.of(), Map.of()),
            rooms,
            aliases,
            List.of());

    assertThat(mapped.sessions().get(0).roomId()).isNull();
    assertThat(mapped.sessions().get(1).roomId()).isNull();
    assertThat(mapped.sessions().get(2).roomId()).isNull();
  }

  @Test
  void remapsExistingDraftSessionsWithBlankRoomIdUsingOldRegisterAndAliases() {
    var oldRegister =
        List.of(
            new RoomCandidate("room-cr-104", "CR 104", "CLASSROOM"),
            new RoomCandidate("room-lt-301", "LT 301", "LT"),
            new RoomCandidate("room-lt-201", "LT 201", "LT"),
            new RoomCandidate("room-lab-11", "LAB 11", "LAB"));
    var aliases =
        List.of(
            new RoomAlias("room-cr-104", "017", "CLASSROOM"),
            new RoomAlias("room-lt-301", "224", "LT"),
            new RoomAlias("room-lt-201", "124", "LT"),
            new RoomAlias("room-lab-11", "302-A", "LAB"));

    var s1 =
        new ImportData.Session(
            "s-1", 0, "10:10", "11:05", "", "XCS 501", List.of("fac-nk"), "A1", null,
            Map.of("text", "XCS 501\n(NK)\n017 (CR)"));
    var s2 =
        new ImportData.Session(
            "s-2", 0, "11:05", "12:00", null, "TCS 502", List.of("fac-rr"), "A1", null,
            Map.of("text", "TCS 502\n224 (LT)"));
    var s3 =
        new ImportData.Session(
            "s-3", 1, "14:10", "16:00", "", "PCS 502", List.of(), "A1", "G1",
            Map.of("text", "PCS 502\n302-A (LAB)"));

    var mapped =
        TimetableAutoMapper.apply(
            new ImportData.Extraction(List.of(s1, s2, s3), List.of(), Map.of()),
            oldRegister,
            aliases,
            List.of());

    assertThat(mapped.sessions().get(0).roomId()).isEqualTo("room-cr-104");
    assertThat(mapped.sessions().get(0).facultyIds()).containsExactly("fac-nk");
    assertThat(mapped.sessions().get(0).subject()).isEqualTo("XCS 501");
    assertThat(mapped.sessions().get(0).section()).isEqualTo("A1");
    assertThat(mapped.sessions().get(1).roomId()).isEqualTo("room-lt-301");
    assertThat(mapped.sessions().get(2).roomId()).isEqualTo("room-lab-11");
  }

  @Test
  void rejectsWrongCategoryMappingsAndLeavesElectivesUnresolved() {
    var rooms =
        List.of(
            new RoomCandidate("wrong-cr-302a", "302-A", "CLASSROOM"),
            new RoomCandidate("wrong-cr-102b", "TCL 2", "CLASSROOM"),
            new RoomCandidate("room-tcl-2", "TCL 2", "LAB"));
    var misconfiguredAliases =
        List.of(
            new RoomAlias("wrong-cr-302a", "302-A", "LAB"),
            new RoomAlias("wrong-cr-102b", "102-B", "LAB"));

    var lab302a =
        new ImportData.Session(
            0, "14:10", "16:00", null, "PCS 502", List.of(), Map.of("text", "PCS 502\n302-A (LAB)"));
    var lab102b =
        new ImportData.Session(
            1, "14:10", "16:00", null, "PCS 503", List.of(), Map.of("text", "PCS 503\n102-B (LAB)"));
    var elective =
        new ImportData.Session(
            2, "10:10", "11:05", null, "ELECTIVE - I", List.of(), Map.of("text", "ELECTIVE - I"));

    var mapped =
        TimetableAutoMapper.apply(
            new ImportData.Extraction(List.of(lab302a, lab102b, elective), List.of(), Map.of()),
            rooms,
            misconfiguredAliases,
            List.of());

    // Wrong-category CLASSROOM candidates must never be selected for LAB sources
    assertThat(mapped.sessions().get(0).roomId()).isNull();
    // 102-B (LAB) must resolve to the LAB candidate (room-tcl-2), never wrong-cr-102b
    assertThat(mapped.sessions().get(1).roomId()).isEqualTo("room-tcl-2");
    // Elective without room stays unresolved
    assertThat(mapped.sessions().get(2).roomId()).isNull();
  }

  @Test
  void leavesSlashSeparatedFacultyWithoutInitialsUnresolvedAndMapsExplicitInitialsAndSingleFaculty() {
    var rooms =
        List.of(
            new RoomCandidate("room-529", "529", "LT"),
            new RoomCandidate("room-302-a", "302-A", "LAB"),
            new RoomCandidate("room-017", "017", "CLASSROOM"),
            new RoomCandidate("room-224", "224", "LT"));
    var faculty =
        List.of(
            new TimetableAutoMapper.FacultyCandidate("fac-tashi", "Ms. Tashi Negi", "UNMAPPED"),
            new TimetableAutoMapper.FacultyCandidate("fac-rachit", "Mr. Rachit Rawat", "UNMAPPED"),
            new TimetableAutoMapper.FacultyCandidate("fac-rr", "Mr. Rachit Rastogi", "UNMAPPED"),
            new TimetableAutoMapper.FacultyCandidate("fac-nk", "Ms. Neelam Kathait", "UNMAPPED"),
            new TimetableAutoMapper.FacultyCandidate("fac-hn", "Mr. Himanshu Namdev", "UNMAPPED"));

    var cecAudi =
        new ImportData.Session(
            0, "16:00", "16:55", null, "CEC", List.of(), Map.of("text", "CEC\n(G2)\n529\n(AUDI)"));
    var slashLabNoInitials =
        new ImportData.Session(
            1,
            "14:10",
            "16:00",
            null,
            "PCS 502",
            List.of(),
            Map.of(
                "text", "PCS 502\n302-A (LAB)",
                "faculty_hint", "Ms. Tashi Negi / Mr. Rachit Rawat"));
    var explicitInitials =
        new ImportData.Session(
            2,
            "08:00",
            "08:55",
            null,
            "XCS 501",
            List.of(),
            Map.of(
                "text", "XCS 501\n(NK)\n017 (CR)",
                "faculty_hint", "Mr. Rachit Rastogi / Ms. Neelam Kathait"));
    var singleUnambiguous =
        new ImportData.Session(
            3,
            "11:05",
            "12:00",
            null,
            "TCS 504",
            List.of(),
            Map.of(
                "text", "TCS 504\n224 (LT)",
                "faculty_hint", "Mr. Himanshu Namdev"));

    var mapped =
        TimetableAutoMapper.apply(
            new ImportData.Extraction(
                List.of(cecAudi, slashLabNoInitials, explicitInitials, singleUnambiguous),
                List.of(),
                Map.of()),
            rooms,
            faculty);

    assertThat(mapped.sessions().get(0).roomId()).isEqualTo("room-529");
    assertThat(mapped.sessions().get(1).roomId()).isEqualTo("room-302-a");
    assertThat(mapped.sessions().get(1).facultyIds()).isEmpty();
    assertThat(mapped.sessions().get(2).roomId()).isEqualTo("room-017");
    assertThat(mapped.sessions().get(2).facultyIds()).containsExactly("fac-nk");
    assertThat(mapped.sessions().get(3).roomId()).isEqualTo("room-224");
    assertThat(mapped.sessions().get(3).facultyIds()).containsExactly("fac-hn");
  }

  @Test
  void distinguishesCombinedMultiSectionClassesFromDuplicatesAndClashes() {
    var a1 =
        new ImportData.Session(
            0, "11:05", "12:00", "r-224", "TCS 504", List.of("fac-himanshu"), "A1", null, Map.of());
    var a2 =
        new ImportData.Session(
            0, "11:05", "12:00", "r-224", "TCS 504", List.of("fac-himanshu"), "A2", null, Map.of());
    var dupA1 =
        new ImportData.Session(
            0, "11:05", "12:00", "r-224", "TCS 504", List.of("fac-himanshu"), "A1", null, Map.of());
    var diffSubject =
        new ImportData.Session(
            0, "11:05", "12:00", "r-224", "TCS 502", List.of("fac-himanshu"), "A2", null, Map.of());
    var adjacent =
        new ImportData.Session(
            0, "10:10", "11:05", "r-224", "TCS 504", List.of("fac-himanshu"), "A2", null, Map.of());

    assertThat(TimetableService.isCombinedClass(a1, a2)).isTrue();
    assertThat(TimetableService.isCombinedClass(a1, dupA1)).isFalse();
    assertThat(TimetableService.isCombinedClass(a1, diffSubject)).isFalse();
    assertThat(TimetableService.isCombinedClass(a1, adjacent)).isFalse();
  }

  @Test
  void allowsParallelElectivesInSameSectionButRejectsSameSubjectOrCoreOverlap() {
    var elec584 =
        new ImportData.Session(
            0, "12:00", "12:55", "r-114", "TCS 584", List.of("fac-1"), "A1", null,
            Map.of("elective_group", "ELECTIVE"));
    var elec595 =
        new ImportData.Session(
            0, "12:00", "12:55", "r-115", "TCS 595", List.of("fac-2"), "A1", null,
            Map.of("elective_group", "ELECTIVE"));
    var elec584Dup =
        new ImportData.Session(
            0, "12:00", "12:55", "r-116", "TCS 584", List.of("fac-3"), "A1", null,
            Map.of("elective_group", "ELECTIVE"));
    var coreClass =
        new ImportData.Session(
            0, "12:00", "12:55", "r-106", "TCS 502", List.of("fac-4"), "A1", null, Map.of());
    var elecG1a =
        new ImportData.Session(
            0, "12:00", "12:55", "r-114", "TCS 584", List.of("fac-1"), "A1", "G1",
            Map.of("elective_group", "ELECTIVE"));
    var elecG1b =
        new ImportData.Session(
            0, "12:00", "12:55", "r-115", "TCS 595", List.of("fac-2"), "A1", "G1",
            Map.of("elective_group", "ELECTIVE"));

    assertThat(TimetableService.isSectionConflict(elec584, elec595)).isFalse();
    assertThat(TimetableService.isSectionConflict(elec584, elec584Dup)).isTrue();
    assertThat(TimetableService.isSectionConflict(elec584, coreClass)).isTrue();
    assertThat(TimetableService.isSectionConflict(elecG1a, elecG1b)).isTrue();
  }

  @Test
  void remapClearsStaleMultiFacultyAutoAssignmentsButPreservesInitialsAndManualEdits() {
    var rooms = List.of(new RoomCandidate("r-302a", "302-A", "LAB"));
    var faculty =
        List.of(
            new TimetableAutoMapper.FacultyCandidate("fac-tashi", "Ms. Tashi Negi", "UNMAPPED"),
            new TimetableAutoMapper.FacultyCandidate("fac-rachit", "Mr. Rachit Rawat", "UNMAPPED"),
            new TimetableAutoMapper.FacultyCandidate("fac-nk", "Ms. Neelam Kathait", "UNMAPPED"));

    var staleSlash =
        new ImportData.Session(
            "s-stale",
            1,
            "14:10",
            "16:00",
            "r-302a",
            "PCS 502",
            List.of("fac-tashi", "fac-rachit"),
            "A1",
            null,
            Map.of("text", "PCS 502\n302-A (LAB)", "faculty_hint", "Ms. Tashi Negi / Mr. Rachit Rawat"));
    var manualSlash =
        new ImportData.Session(
            "s-manual",
            1,
            "14:10",
            "16:00",
            "r-302a",
            "PCS 502",
            List.of("fac-tashi", "fac-rachit"),
            "C1",
            null,
            Map.of(
                "text", "PCS 502\n302-A (LAB)",
                "faculty_hint", "Ms. Tashi Negi / Mr. Rachit Rawat",
                "manual", true));
    var explicitInitials =
        new ImportData.Session(
            "s-init",
            0,
            "08:00",
            "08:55",
            "r-302a",
            "XCS 501",
            List.of("fac-nk"),
            "A1",
            null,
            Map.of("text", "XCS 501\n(NK)\n017 (CR)", "faculty_hint", "Mr. Rachit Rastogi / Ms. Neelam Kathait"));

    var remapped =
        TimetableAutoMapper.apply(
            new ImportData.Extraction(
                List.of(staleSlash, manualSlash, explicitInitials), List.of(), Map.of()),
            rooms,
            faculty);

    assertThat(remapped.sessions().get(0).facultyIds()).isEmpty();
    assertThat(remapped.sessions().get(1).facultyIds()).containsExactly("fac-tashi", "fac-rachit");
    assertThat(remapped.sessions().get(2).facultyIds()).containsExactly("fac-nk");
  }

  @Test
  void standardPeriodPresetsMatchGehuP1ThroughP10AndExcludeBreaks() {
    var lookup =
        new in.quickslot.availability.TimetableLookup() {
          @Override
          public List<in.quickslot.availability.BusyInterval> busy(
              String roomId, java.time.LocalDate date) {
            return List.of();
          }

          @Override
          public boolean covered(String roomId, java.time.LocalDate date) {
            return false;
          }
        };
    var presets = lookup.periodPresets(java.time.LocalDate.of(2026, 7, 13));
    assertThat(presets).hasSize(10);
    assertThat(presets.get(0)).isEqualTo(new in.quickslot.availability.TimetableLookup.PeriodPreset("P1", "08:00", "08:55"));
    assertThat(presets.get(1)).isEqualTo(new in.quickslot.availability.TimetableLookup.PeriodPreset("P2", "08:55", "09:50"));
    assertThat(presets.get(2)).isEqualTo(new in.quickslot.availability.TimetableLookup.PeriodPreset("P3", "10:10", "11:05"));
    assertThat(presets.get(6)).isEqualTo(new in.quickslot.availability.TimetableLookup.PeriodPreset("P7", "14:10", "15:05"));
    assertThat(presets.get(9)).isEqualTo(new in.quickslot.availability.TimetableLookup.PeriodPreset("P10", "16:55", "17:50"));
    // Break windows 09:50-10:10 and 13:50-14:10 are preserved
    assertThat(presets)
        .noneMatch(p -> "09:50".equals(p.startTime()) || "13:50".equals(p.startTime()));
  }
}
