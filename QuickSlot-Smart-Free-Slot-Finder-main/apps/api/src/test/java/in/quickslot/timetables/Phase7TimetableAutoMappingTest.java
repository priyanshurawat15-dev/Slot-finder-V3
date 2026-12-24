package in.quickslot.timetables;

import static org.assertj.core.api.Assertions.assertThat;

import in.quickslot.timetables.TimetableAutoMapper.FacultyCandidate;
import in.quickslot.timetables.TimetableAutoMapper.RoomCandidate;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

class Phase7TimetableAutoMappingTest {

  @Test
  void mapsUnambiguousRoomsAndLeavesUnknownOrAmbiguousUnresolved() {
    var rooms =
        List.of(
            new RoomCandidate("r-017", "017", "CLASSROOM"),
            new RoomCandidate("r-106", "106", "LT"),
            new RoomCandidate("r-cr104", "CR 104", "CLASSROOM"),
            new RoomCandidate("r-dup-a", "201", "CLASSROOM"),
            new RoomCandidate("r-dup-b", "201", "CLASSROOM"));

    var s1 =
        new ImportData.Session(
            0, "10:10", "11:05", null, "XCS 501", List.of(), Map.of("text", "XCS 501\n(NK)\n017 (CR)"));
    var s2 =
        new ImportData.Session(
            0, "11:05", "12:00", null, "TCS 502", List.of(), Map.of("text", "TCS 502\n106 (LT)"));
    var s3 =
        new ImportData.Session(
            1, "14:10", "16:00", null, "PCS 502", List.of(), Map.of("text", "PCS 502\n302-A (LAB)"));
    var s4 =
        new ImportData.Session(
            2, "08:00", "08:55", null, "TCS 504", List.of(), Map.of("text", "TCS 504\n201 (CR)"));
    var s5 =
        new ImportData.Session(
            3, "09:00", "10:00", null, "TCS 503", List.of(), Map.of("text", "TCS 503\nCR-104"));

    var mapped =
        TimetableAutoMapper.apply(
            new ImportData.Extraction(List.of(s1, s2, s3, s4, s5), List.of(), Map.of()),
            rooms,
            List.of());

    assertThat(mapped.sessions().get(0).roomId()).isEqualTo("r-017");
    assertThat(mapped.sessions().get(1).roomId()).isEqualTo("r-106");
    assertThat(mapped.sessions().get(2).roomId()).isNull(); // unknown LAB stays unresolved
    assertThat(mapped.sessions().get(3).roomId()).isNull(); // ambiguous 201 stays unresolved
    assertThat(mapped.sessions().get(4).roomId()).isEqualTo("r-cr104");
  }

  @Test
  void mapsVerifiedUnambiguousFacultyAndSkipsAmbiguousOrMissing() {
    var faculty =
        List.of(
            new FacultyCandidate("fac-himanshu-namdev", "Mr. Himanshu Namdev", "MAPPED"),
            new FacultyCandidate("fac-rachit-rastogi", "Mr. Rachit Rastogi", "UNMAPPED"),
            new FacultyCandidate("fac-neelam-kathait", "Ms. Neelam Kathait", "UNMAPPED"),
            new FacultyCandidate("fac-akash-chauhan", "Mr. Akash Chauhan", "AMBIGUOUS"));

    var sExact =
        new ImportData.Session(
            0,
            "11:05",
            "12:00",
            null,
            "TCS 504",
            List.of(),
            Map.of("text", "TCS 504\n224 (LT)", "faculty_hint", "Mr. Himanshu Namdev"));
    var sInitials =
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
    var sAmbiguous =
        new ImportData.Session(
            1,
            "10:10",
            "11:05",
            null,
            "TCS 599",
            List.of(),
            Map.of("text", "TCS 599\n114 (CR)", "faculty_hint", "Mr. Akash Chauhan"));
    var sUnknown =
        new ImportData.Session(
            2,
            "10:10",
            "11:05",
            null,
            "TCS 503",
            List.of(),
            Map.of("text", "TCS 503\n124 (LT)", "faculty_hint", "Dr. Chandradeep Bhatt"));

    var mapped =
        TimetableAutoMapper.apply(
            new ImportData.Extraction(
                List.of(sExact, sInitials, sAmbiguous, sUnknown), List.of(), Map.of()),
            List.of(),
            faculty);

    assertThat(mapped.sessions().get(0).facultyIds()).containsExactly("fac-himanshu-namdev");
    assertThat(mapped.sessions().get(1).facultyIds()).containsExactly("fac-neelam-kathait");
    assertThat(mapped.sessions().get(2).facultyIds()).isEmpty();
    assertThat(mapped.sessions().get(3).facultyIds()).isEmpty();
  }

  @Test
  void fifthSemesterCsePdfGroundTruthAudit() throws Exception {
    Path root = Path.of("").toAbsolutePath();
    while (root != null && !Files.isDirectory(root.resolve("data/sources/gehu-dehradun"))) {
      root = root.getParent();
    }
    assertThat(root).isNotNull();
    byte[] bytes =
        Files.readAllBytes(root.resolve("data/sources/gehu-dehradun/B.Tech-C.S.E-V-TT-2.pdf"));
    var extracted = new PdfTimetableAdapter().extract(bytes);

    // Seeded CSE pilot rooms from V2/V12
    List<RoomCandidate> seededRooms = new ArrayList<>();
    for (String cr : List.of("017", "107", "113", "114", "115", "116", "117", "123", "CR 104", "CR 201", "CR 202", "CR 203", "CR 204", "CR 205", "CR 206", "CR 207")) {
      seededRooms.add(new RoomCandidate("room-" + cr, cr, "CLASSROOM"));
    }
    for (String lt : List.of("106", "124", "206", "224", "529", "LT 201", "LT 202", "LT 301", "LT 302")) {
      seededRooms.add(new RoomCandidate("room-" + lt, lt, "LT"));
    }
    for (String lab : List.of("002-A", "002-B", "009", "102-A", "102-B", "121", "209", "302-A", "302-B")) {
      seededRooms.add(new RoomCandidate("room-" + lab, lab, "LAB"));
    }

    // Seeded CSE pilot faculty from V12
    List<FacultyCandidate> seededFaculty =
        List.of(
            new FacultyCandidate("fac-vikrant-sharma", "Dr. Vikrant Sharma", "MAPPED"),
            new FacultyCandidate("fac-akash-chauhan", "Mr. Akash Chauhan", "AMBIGUOUS"),
            new FacultyCandidate("fac-rahul-chauhan", "Mr. Rahul Chauhan", "AMBIGUOUS"),
            new FacultyCandidate("fac-aashish-garg", "Dr. Aashish Garg", "UNMAPPED"),
            new FacultyCandidate("fac-himanshu-namdev", "Mr. Himanshu Namdev", "UNMAPPED"),
            new FacultyCandidate("fac-amrita-tiwari", "Ms. Amrita Tiwari", "UNMAPPED"),
            new FacultyCandidate("fac-priyanka-nautiyal", "Dr. Priyanka Nautiyal", "UNMAPPED"),
            new FacultyCandidate("fac-teekam-singh", "Dr. Teekam Singh", "UNMAPPED"),
            new FacultyCandidate("fac-prateek-srivastava", "Dr. Prateek Srivastava", "UNMAPPED"),
            new FacultyCandidate("fac-ayushi-jain", "Ms. Ayushi Jain", "UNMAPPED"),
            new FacultyCandidate("fac-anupam-singh", "Dr. Anupam Singh", "UNMAPPED"),
            new FacultyCandidate("fac-sudhani-verma", "Ms. Sudhani Verma", "UNMAPPED"),
            new FacultyCandidate("fac-jyoti-joshi", "Dr. Jyoti Joshi", "UNMAPPED"),
            new FacultyCandidate("fac-mohit-payal", "Dr. Mohit Payal", "UNMAPPED"),
            new FacultyCandidate("fac-vivek-chamoli", "Dr. Vivek Chamoli", "UNMAPPED"),
            new FacultyCandidate("fac-seema-gulati", "Dr. Seema Gulati", "UNMAPPED"),
            new FacultyCandidate("fac-ajay-shukla", "Dr. Ajay N. Shukla", "UNMAPPED"),
            new FacultyCandidate("fac-divesh-kumar", "Mr. Divesh Kumar", "UNMAPPED"),
            new FacultyCandidate("fac-aditi-singhal", "Ms. Aditi Singhal", "UNMAPPED"),
            new FacultyCandidate("fac-sameeksha-ahuja", "Ms. Sameeksha Ahuja", "UNMAPPED"),
            new FacultyCandidate("fac-manvi-bohra", "Ms. Manvi Bohra", "UNMAPPED"),
            new FacultyCandidate("fac-swati-joshi", "Ms. Swati Joshi", "UNMAPPED"),
            new FacultyCandidate("fac-nitin-thapliyal", "Mr. Nitin Thapliyal", "UNMAPPED"));

    var mapped = TimetableAutoMapper.apply(extracted, seededRooms, seededFaculty);
    assertThat(mapped.sessions().size()).isGreaterThan(455);

    long resolvedRooms = mapped.sessions().stream().filter(s -> s.roomId() != null).count();
    long unresolvedRooms = mapped.sessions().stream().filter(s -> s.roomId() == null).count();
    long resolvedFaculty = mapped.sessions().stream().filter(s -> !s.facultyIds().isEmpty()).count();
    long unresolvedFaculty = mapped.sessions().stream().filter(s -> s.facultyIds().isEmpty()).count();
    long withSection = mapped.sessions().stream().filter(s -> s.section() != null && !s.section().isBlank()).count();

    Map<String, Integer> duplicates = new HashMap<>();
    for (var s : mapped.sessions()) {
      String key = s.section() + "|" + s.weekday() + "|" + s.startTime() + "|" + s.endTime() + "|" + s.subject();
      duplicates.merge(key, 1, Integer::sum);
    }
    long dupCount = duplicates.values().stream().filter(c -> c > 1).count();

    System.out.printf(
        "CSE-V Ground Truth: total=%d, resolvedRooms=%d, unresolvedRooms=%d, resolvedFaculty=%d, unresolvedFaculty=%d, withSection=%d, duplicateKeys=%d, remainingIssues=%d%n",
        mapped.sessions().size(),
        resolvedRooms,
        unresolvedRooms,
        resolvedFaculty,
        unresolvedFaculty,
        withSection,
        dupCount,
        mapped.issues().size());

    assertThat(resolvedRooms).isEqualTo(mapped.sessions().size());
    assertThat(unresolvedRooms).isZero();
    assertThat(resolvedFaculty).isGreaterThan(50);
    assertThat(withSection).isEqualTo(mapped.sessions().size());
    assertThat(dupCount).isZero();
    assertThat(mapped.sessions()).allSatisfy(s -> {
      assertThat(s.startTime()).isNotBlank();
      assertThat(s.endTime()).isNotBlank();
      assertThat(s.subject()).isNotBlank();
    });

    // 1. Repeated subject across multiple weekdays in Page 1 (Section A1):
    // TCS 504 on Mon, Tue, Thu must ALL resolve consistently to fac-himanshu-namdev
    var p1Tcs504 =
        mapped.sessions().stream()
            .filter(
                s ->
                    Integer.valueOf(1).equals(s.source().get("page"))
                        && "TCS 504".equals(s.subject()))
            .toList();
    assertThat(p1Tcs504).hasSize(3);
    assertThat(p1Tcs504)
        .allSatisfy(s -> assertThat(s.facultyIds()).containsExactly("fac-himanshu-namdev"));

    // 2. Different sections do NOT leak mappings:
    // Page 1 TCS 502 resolves to fac-aashish-garg, whereas Page 16 TCS 502 lists Ms. Himadri Vaidya (not in seededFaculty), so Page 16 must remain empty
    var p1Tcs502 =
        mapped.sessions().stream()
            .filter(
                s ->
                    Integer.valueOf(1).equals(s.source().get("page"))
                        && "TCS 502".equals(s.subject()))
            .toList();
    assertThat(p1Tcs502).isNotEmpty();
    assertThat(p1Tcs502).allSatisfy(s -> assertThat(s.facultyIds()).containsExactly("fac-aashish-garg"));

    var p16Tcs502 =
        mapped.sessions().stream()
            .filter(
                s ->
                    Integer.valueOf(16).equals(s.source().get("page"))
                        && "TCS 502".equals(s.subject()))
            .toList();
    assertThat(p16Tcs502).isNotEmpty();
    assertThat(p16Tcs502).allSatisfy(s -> assertThat(s.facultyIds()).isEmpty());

    // 3. CEC legend extracted (multi-faculty without discriminator stays unresolved)
    var p1Cec =
        mapped.sessions().stream()
            .filter(
                s ->
                    Integer.valueOf(1).equals(s.source().get("page"))
                        && "CEC".equals(s.subject()))
            .toList();
    assertThat(p1Cec).isNotEmpty();
    assertThat(p1Cec)
        .allSatisfy(
            s -> {
              assertThat(String.valueOf(s.source().get("faculty_hint")))
                  .contains("Dr. Aashish Garg");
              assertThat(s.facultyIds()).isEmpty();
            });

    // 4. Leading '/ ' on Page 16 PCS 511 legend is still parsed
    var p16Pcs511 =
        mapped.sessions().stream()
            .filter(
                s ->
                    Integer.valueOf(16).equals(s.source().get("page"))
                        && "PCS 511".equals(s.subject()))
            .toList();
    assertThat(p16Pcs511).isNotEmpty();
    assertThat(p16Pcs511)
        .allSatisfy(
            s ->
              assertThat(String.valueOf(s.source().get("faculty_hint")))
                  .isEqualTo("Dr. Ashok Sahoo"));

    // 6. Parallel ELECTIVE slots expand with their own legend venues (never one common room)
    var p1Electives =
        mapped.sessions().stream()
            .filter(
                s ->
                    Integer.valueOf(1).equals(s.source().get("page"))
                        && "ELECTIVE".equals(s.source().get("elective_group")))
            .toList();
    assertThat(p1Electives).isNotEmpty();
    assertThat(p1Electives)
        .anySatisfy(
            s -> {
              assertThat(s.subject()).isEqualTo("TCS 584");
              assertThat(s.roomId()).isEqualTo("room-114");
            })
        .anySatisfy(
            s -> {
              assertThat(s.subject()).isEqualTo("TCS 595");
              assertThat(s.roomId()).isEqualTo("room-115");
            })
        .anySatisfy(
            s -> {
              assertThat(s.subject()).isEqualTo("TCS 597E");
              assertThat(s.roomId()).isEqualTo("room-124");
            })
        .anySatisfy(
            s -> {
              assertThat(s.subject()).isEqualTo("TCS 509");
              assertThat(s.roomId()).isEqualTo("room-206");
              assertThat(s.facultyIds()).containsExactly("fac-vikrant-sharma");
            });

    // 7. CEC 529 (AUDI) maps to canonical 529 / New Audi
    var cecAudi =
        mapped.sessions().stream()
            .filter(
                s ->
                    "CEC".equals(s.subject())
                        && String.valueOf(s.source().get("text")).contains("529"))
            .toList();
    assertThat(cecAudi).isNotEmpty();
    assertThat(cecAudi).allSatisfy(s -> assertThat(s.roomId()).isEqualTo("room-529"));

    // 8. TCS 564 & PCS 564 (15 sessions across ML1/ML2/ML3) extract hint "Mr. Akash Chauhan"
    // and intentionally stay unresolved because fac-akash-chauhan is flagged AMBIGUOUS
    var sessions564 =
        mapped.sessions().stream()
            .filter(s -> "TCS 564".equals(s.subject()) || "PCS 564".equals(s.subject()))
            .toList();
    assertThat(sessions564).hasSize(15);
    assertThat(sessions564)
        .allSatisfy(
            s -> {
              assertThat(s.source().get("faculty_hint")).isEqualTo("Mr. Akash Chauhan");
              assertThat(s.facultyIds()).isEmpty();
            });
  }

  @Test
  void extractsMultipleSemestersDynamicallyWithoutHardcoding() throws Exception {
    Path root = Path.of("").toAbsolutePath();
    while (root != null && !Files.isDirectory(root.resolve("data/sources/gehu-dehradun"))) {
      root = root.getParent();
    }
    assertThat(root).isNotNull();

    var sem3 =
        new PdfTimetableAdapter()
            .extract(Files.readAllBytes(root.resolve("data/sources/gehu-dehradun/B.Tech-C.S.E-III-Sem-TT-3.pdf")));
    assertThat(sem3.metadata()).containsEntry("Semester", "III");
    assertThat(sem3.sessions()).isNotEmpty();
    assertThat(sem3.sessions()).allSatisfy(s -> assertThat(s.section()).isNotBlank());

    var sem7 =
        new PdfTimetableAdapter()
            .extract(Files.readAllBytes(root.resolve("data/sources/gehu-dehradun/B.Tech-C.S.E-VII-TT-1.pdf")));
    assertThat(sem7.metadata()).containsEntry("Semester", "VII");
    assertThat(sem7.sessions()).isNotEmpty();
    assertThat(sem7.sessions()).allSatisfy(s -> assertThat(s.section()).isNotBlank());
  }

  @Test
  void multiPageSectionSharesLegendAcrossPagesAndDeduplicatesRepeatedSessions() throws Exception {
    byte[] pdfBytes;
    try (var doc = new PDDocument()) {
      var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
      // Page 1: Section C1, MON session (no legend on page 1)
      drawTimetablePage(
          doc,
          font,
          "Course Name: B.Tech C.S.E  Semester: IV  Section: C1",
          "MON",
          "TCS 401\n017 (CR)",
          List.of());
      // Page 2: Continuation of Section C1 (no Section header repeated), repeats MON session + adds TUE + legend
      drawTimetablePage(
          doc,
          font,
          "Course Name: B.Tech C.S.E  Semester: IV",
          "MON",
          "TCS 401\n017 (CR)",
          List.of());
      drawTimetablePage(
          doc,
          font,
          "Course Name: B.Tech C.S.E  Semester: IV  Section: C1",
          "TUE",
          "TCS 402\n106 (LT)",
          List.of(
              "SUBJECT CODE SUBJECT NAME FACULTY NAME",
              "TCS 401 Automata Theory Dr. Vikrant Sharma",
              "TCS 402 Microprocessors Dr. Aashish Garg"));
      var out = new ByteArrayOutputStream();
      doc.save(out);
      pdfBytes = out.toByteArray();
    }

    var extracted = new PdfTimetableAdapter().extract(pdfBytes);
    var mapped =
        TimetableAutoMapper.apply(
            extracted,
            List.of(
                new RoomCandidate("r-017", "017", "CLASSROOM"),
                new RoomCandidate("r-106", "106", "LT")),
            List.of(
                new FacultyCandidate("fac-vikrant", "Dr. Vikrant Sharma", "MAPPED"),
                new FacultyCandidate("fac-aashish", "Dr. Aashish Garg", "UNMAPPED")));

    // Repeated MON TCS 401 across pages 1 and 2 must be deduplicated to 1 session, plus 1 TUE TCS 402 = 2 total
    assertThat(mapped.sessions()).hasSize(2);
    assertThat(mapped.sessions().get(0).section()).isEqualTo("C1");
    assertThat(mapped.sessions().get(0).facultyIds()).containsExactly("fac-vikrant");
    assertThat(mapped.sessions().get(1).section()).isEqualTo("C1");
    assertThat(mapped.sessions().get(1).facultyIds()).containsExactly("fac-aashish");
  }

  private static void drawTimetablePage(
      PDDocument doc,
      PDType1Font font,
      String header,
      String dayLabel,
      String cellText,
      List<String> legendLines)
      throws Exception {
    var page = new PDPage(PDRectangle.A4);
    doc.addPage(page);
    try (var cs = new PDPageContentStream(doc, page)) {
      cs.beginText();
      cs.setFont(font, 10);
      cs.newLineAtOffset(40, 800);
      cs.showText(header);
      cs.endText();

      float left = 40, mid = 120, right = 550;
      float top = 760, hdrBottom = 730, rowBottom = 680;
      cs.moveTo(left, top); cs.lineTo(right, top); cs.stroke();
      cs.moveTo(left, hdrBottom); cs.lineTo(right, hdrBottom); cs.stroke();
      cs.moveTo(left, rowBottom); cs.lineTo(right, rowBottom); cs.stroke();
      cs.moveTo(left, top); cs.lineTo(left, rowBottom); cs.stroke();
      cs.moveTo(mid, top); cs.lineTo(mid, rowBottom); cs.stroke();
      cs.moveTo(right, top); cs.lineTo(right, rowBottom); cs.stroke();

      cs.beginText();
      cs.setFont(font, 9);
      cs.newLineAtOffset(50, 742);
      cs.showText("DAY / TIME");
      cs.newLineAtOffset(100, 0);
      cs.showText("09:00 - 10:00");
      cs.endText();

      cs.beginText();
      cs.setFont(font, 9);
      cs.newLineAtOffset(50, 702);
      cs.showText(dayLabel);
      cs.endText();

      float y = 710;
      for (String line : cellText.split("\n")) {
        cs.beginText();
        cs.setFont(font, 9);
        cs.newLineAtOffset(130, y);
        cs.showText(line);
        cs.endText();
        y -= 12;
      }

      float ly = 640;
      for (String line : legendLines) {
        cs.beginText();
        cs.setFont(font, 9);
        cs.newLineAtOffset(40, ly);
        cs.showText(line);
        cs.endText();
        ly -= 14;
      }
    }
  }
}
