package in.quickslot.timetables;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class Phase7FacultyAutoDiscoveryUnitTest {

  @Test
  void extractsAndDeduplicatesNormalizedFacultyAcrossSectionsAndSemesters() {
    var s1 =
        new ImportData.Session(
            0,
            "10:10",
            "11:05",
            null,
            "XCS 501",
            List.of(),
            "A1",
            null,
            Map.of(
                "semester", "V",
                "section", "A1",
                "faculty_hint", "Mr. Rachit Rastogi / Ms. Neelam Kathait"));
    var s2 =
        new ImportData.Session(
            1,
            "10:10",
            "11:05",
            null,
            "XCS 501",
            List.of(),
            "A2",
            null,
            Map.of(
                "semester", "V",
                "section", "A2",
                "faculty_hint", "Rachit   Rastogi / Dr. Vikrant Sharma (206 (LT))"));
    var s3 =
        new ImportData.Session(
            2,
            "11:05",
            "12:00",
            null,
            "TCS 301",
            List.of(),
            "B",
            null,
            Map.of(
                "semester", "III",
                "section", "B",
                "faculty_hint", "Dr. Vikrant Sharma"));

    var discovered = FacultyDiscoveryService.extractFromSessions(List.of(s1, s2, s3));
    assertThat(discovered).hasSize(3);

    var rachit =
        discovered.stream()
            .filter(d -> "RACHIT RASTOGI".equals(d.normalizedName()))
            .findFirst()
            .orElseThrow();
    assertThat(rachit.initials()).isEqualTo("RR");
    assertThat(rachit.subjects()).containsExactly("XCS 501");
    assertThat(rachit.sections()).containsExactly("Sem V - A1", "Sem V - A2");

    var vikrant =
        discovered.stream()
            .filter(d -> "VIKRANT SHARMA".equals(d.normalizedName()))
            .findFirst()
            .orElseThrow();
    assertThat(vikrant.initials()).isEqualTo("VS");
    assertThat(vikrant.subjects()).containsExactly("XCS 501", "TCS 301");
    assertThat(vikrant.sections()).containsExactly("Sem V - A2", "Sem III - B");
  }

  @Test
  void initialsDisambiguateMultipleFacultyWithoutGuessing() {
    var faculty =
        List.of(
            new TimetableAutoMapper.FacultyCandidate("fac-rr", "Mr. Rachit Rastogi", "UNMAPPED"),
            new TimetableAutoMapper.FacultyCandidate("fac-nk", "Ms. Neelam Kathait", "UNMAPPED"));

    var cellNk =
        new ImportData.Session(
            0,
            "10:10",
            "11:05",
            null,
            "XCS 501",
            List.of(),
            Map.of(
                "text", "XCS 501\n(NK)\n017 (CR)",
                "faculty_hint", "Mr. Rachit Rastogi / Ms. Neelam Kathait"));
    var cellRr =
        new ImportData.Session(
            2,
            "10:10",
            "11:05",
            null,
            "XCS 501",
            List.of(),
            Map.of(
                "text", "XCS 501\n(RR)\n017 (CR)",
                "faculty_hint", "Mr. Rachit Rastogi / Ms. Neelam Kathait"));
    var cellNoInitials =
        new ImportData.Session(
            4,
            "10:10",
            "11:05",
            null,
            "XCS 501",
            List.of(),
            Map.of(
                "text", "XCS 501\n017 (CR)",
                "faculty_hint", "Mr. Rachit Rastogi / Ms. Neelam Kathait"));

    var mapped =
        TimetableAutoMapper.apply(
            new ImportData.Extraction(List.of(cellNk, cellRr, cellNoInitials), List.of(), Map.of()),
            List.of(),
            faculty);

    assertThat(mapped.sessions().get(0).facultyIds()).containsExactly("fac-nk");
    assertThat(mapped.sessions().get(1).facultyIds()).containsExactly("fac-rr");
    assertThat(mapped.sessions().get(2).facultyIds()).isEmpty();
  }

  @Test
  void sameInitialsCollisionAndPlaceholdersAreHandledSafelyWithoutGuessing() {
    var faculty =
        List.of(
            new TimetableAutoMapper.FacultyCandidate("fac-ac1", "Dr. Akash Chauhan", "UNMAPPED"),
            new TimetableAutoMapper.FacultyCandidate("fac-ac2", "Mr. Ankit Chauhan", "UNMAPPED"),
            new TimetableAutoMapper.FacultyCandidate("fac-vs", "Dr. Vikrant Sharma", "UNMAPPED"));

    var ambiguousInitialsCell =
        new ImportData.Session(
            0,
            "10:10",
            "11:05",
            null,
            "TCS 502",
            List.of(),
            Map.of(
                "text", "TCS 502\n(AC)\n017 (CR)",
                "faculty_hint", "Dr. Akash Chauhan / Mr. Ankit Chauhan"));
    var singleTeacherCell =
        new ImportData.Session(
            1,
            "11:05",
            "12:00",
            null,
            "TCS 301",
            List.of(),
            Map.of(
                "text", "TCS 301\n206 (LT)",
                "faculty_hint", "Dr. Vikrant Sharma"));
    var placeholderSession =
        new ImportData.Session(
            2,
            "12:00",
            "12:55",
            null,
            "PBL",
            List.of(),
            Map.of("faculty_hint", "TBA / N/A"));

    var mapped =
        TimetableAutoMapper.apply(
            new ImportData.Extraction(
                List.of(ambiguousInitialsCell, singleTeacherCell), List.of(), Map.of()),
            List.of(),
            faculty);

    assertThat(mapped.sessions().get(0).facultyIds()).isEmpty();
    assertThat(mapped.sessions().get(1).facultyIds()).containsExactly("fac-vs");

    var discovered = FacultyDiscoveryService.extractFromSessions(List.of(placeholderSession));
    assertThat(discovered).isEmpty();
  }
}
