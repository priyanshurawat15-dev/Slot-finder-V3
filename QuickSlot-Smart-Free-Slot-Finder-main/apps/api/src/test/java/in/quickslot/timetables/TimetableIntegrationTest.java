package in.quickslot.timetables;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import in.quickslot.identity.AuthService;
import in.quickslot.shared.ApiException;
import in.quickslot.shared.AuthenticatedUser;
import jakarta.servlet.http.Cookie;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "TEST_DATABASE_URL", matches = "jdbc:postgresql:.*")
class TimetableIntegrationTest {
  private static final String SCHEMA =
      "test_timetables_" + UUID.randomUUID().toString().replace("-", "");
  private static final String URL = System.getenv("TEST_DATABASE_URL");
  private static final String USER =
      System.getenv().getOrDefault("TEST_DATABASE_USER", "quickslot");
  private static final String PASSWORD = System.getenv().getOrDefault("TEST_DATABASE_PASSWORD", "");
  private final AuthenticatedUser admin =
      new AuthenticatedUser(
          "admin", "Administrator", "admin@test.invalid", "ADMIN", "gehu-hill-dehradun", "CS");
  @Autowired TimetableService service;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @Autowired MockMvc mvc;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) throws Exception {
    try (var connection = DriverManager.getConnection(URL, USER, PASSWORD);
        var command = connection.createStatement()) {
      command.execute("CREATE SCHEMA " + SCHEMA);
      command.execute("CREATE EXTENSION IF NOT EXISTS btree_gist");
    }
    registry.add(
        "spring.datasource.url",
        () -> URL + (URL.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA + ",public");
    registry.add("spring.datasource.username", () -> USER);
    registry.add("spring.datasource.password", () -> PASSWORD);
    registry.add("spring.flyway.default-schema", () -> SCHEMA);
    registry.add("spring.flyway.schemas", () -> SCHEMA);
    registry.add("quickslot.demo-seed", () -> false);
  }

  @AfterAll
  static void cleanup() throws Exception {
    try (var connection = DriverManager.getConnection(URL, USER, PASSWORD);
        var command = connection.createStatement()) {
      command.execute("DROP SCHEMA " + SCHEMA + " CASCADE");
    }
  }

  @BeforeEach
  void prepare() {
    jdbc.execute("TRUNCATE users,rooms,timetable_scopes,timetable_faculty CASCADE");
    jdbc.update(
        "INSERT INTO users(id,full_name,email,password_hash,role) VALUES"
            + " ('admin','Administrator','admin@test.invalid','unused','ADMIN')");
    jdbc.update(
        "INSERT INTO rooms(id,code,kind,building,capacity) VALUES"
            + " ('room','017','CLASSROOM','Main',40)");
    service.addFaculty("F001", "Faculty", admin);
  }

  private ImportData.Session session(String start, String end) {
    return new ImportData.Session(
        "session",
        0,
        start,
        end,
        "room",
        "CS301",
        List.of("F001"),
        Map.of("page", 1, "text", "source cell"));
  }

  private String draft(String scope, LocalDate from, LocalDate until) throws Exception {
    return draftFor(admin, scope, from, until);
  }

  private String draftFor(AuthenticatedUser user, String scope, LocalDate from, LocalDate until)
      throws Exception {
    try (var document = TimetableAdaptersTest.template()) {
      return service
          .upload(
              user,
              "template.docx",
              TimetableAdaptersTest.bytes(document),
              scope,
              from,
              until,
              List.of())
          .get("id")
          .toString();
    }
  }

  private String reviewed(String scope, LocalDate from, LocalDate until, String start, String end)
      throws Exception {
    String id = draft(scope, from, until);
    service.review(
        id,
        new TimetableService.Review(0, List.of(session(start, end)), List.of("room"), true),
        admin);
    return id;
  }

  private Cookie sessionFor(String role, String campus) {
    String userId = UUID.randomUUID().toString();
    String token = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO users(id,full_name,email,password_hash,role,campus_id) VALUES (?,?,?,?,?,?)",
        userId,
        role,
        userId + "@test.invalid",
        "unused",
        role,
        campus);
    jdbc.update(
        "INSERT INTO login_sessions(token_hash,user_id,csrf_token,expires_at) VALUES (?,?,?,?)",
        AuthService.hash(token),
        userId,
        UUID.randomUUID().toString(),
        OffsetDateTime.now().plusHours(1));
    return new Cookie(AuthService.COOKIE, token);
  }

  @Test
  void teacherLookupIsRestrictedToStaffAndCampusWhileRoomSchedulesStayPublic() throws Exception {
    String revision =
        reviewed("CSE-V", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31), "09:00", "10:00");
    service.publish(revision, 1, admin);
    String teachers = "/api/timetables/teachers";
    String schedule = teachers + "/F001/schedule";
    mvc.perform(get(teachers)).andExpect(status().isUnauthorized());
    mvc.perform(get(schedule).param("date", "2026-10-05")).andExpect(status().isUnauthorized());
    for (String role : List.of("STUDENT", "CLUB_HEAD")) {
      var cookie = sessionFor(role, "gehu-hill-dehradun");
      mvc.perform(get(teachers).cookie(cookie)).andExpect(status().isForbidden());
      mvc.perform(get(schedule).param("date", "2026-10-05").cookie(cookie))
          .andExpect(status().isForbidden());
    }
    for (String role : List.of("FACULTY", "COORDINATOR", "HOD", "ADMIN")) {
      var cookie = sessionFor(role, "gehu-hill-dehradun");
      mvc.perform(get(teachers).cookie(cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$[0].id").value("F001"));
      mvc.perform(get(schedule).param("date", "2026-10-05").cookie(cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.sessions[0].subject").value("CS301"));
    }
    var otherCampus = sessionFor("FACULTY", "other-campus");
    mvc.perform(get(teachers).cookie(otherCampus))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$").isEmpty());
    mvc.perform(get(schedule).param("date", "2026-10-05").cookie(otherCampus))
        .andExpect(status().isNotFound());
    mvc.perform(get("/api/rooms/room/schedule").param("date", "2026-10-05"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessions[0].title").value("CLASS"))
        .andExpect(jsonPath("$.sessions[0].subject").doesNotExist())
        .andExpect(jsonPath("$.sessions[0].faculty_ids").doesNotExist())
        .andExpect(jsonPath("$.sessions[0].requester_name").doesNotExist());
  }

  @Test
  void draftIssuesAndStaleEditsCannotPublishAndSourceIsRetained() throws Exception {
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    String id = draft("CSE-V", from, until);
    assertThatThrownBy(() -> service.publish(id, 0, admin)).isInstanceOf(ApiException.class);
    var payload =
        new TimetableService.Review(0, List.of(session("09:00", "10:00")), List.of("room"), true);
    service.review(id, payload, admin);
    assertThatThrownBy(() -> service.review(id, payload, admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("changed");
    assertThatThrownBy(() -> service.publish(id, 0, admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("changed");
    service.publish(id, 1, admin);
    assertThat(service.source(id, admin).content()).isNotEmpty();
    assertThat(service.teacherSchedule("F001", LocalDate.of(2026, 10, 5), admin).get("sessions"))
        .asList()
        .hasSize(1);
  }

  @Test
  void replacementPreservesUnrelatedScopeHistoricalDatesAndFutureTail() throws Exception {
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    String original = reviewed("CSE-V", from, until, "09:00", "10:00");
    service.publish(original, 1, admin);
    String unrelated = reviewed("CSE-III", from, until, "11:00", "12:00");
    service.publish(unrelated, 1, admin);
    String next =
        reviewed("CSE-V", LocalDate.of(2026, 10, 1), LocalDate.of(2026, 11, 1), "10:00", "11:00");
    service.publish(next, 1, admin);
    assertThat(service.busy("room", LocalDate.of(2026, 10, 5)))
        .extracting(value -> value.startTime())
        .containsExactlyInAnyOrder("10:00", "11:00");
    assertThat(service.busy("room", LocalDate.of(2026, 11, 2)))
        .extracting(value -> value.startTime())
        .containsExactlyInAnyOrder("09:00", "11:00");
    assertThat(service.busy("room", LocalDate.of(2026, 9, 28)))
        .extracting(value -> value.startTime())
        .containsExactlyInAnyOrder("09:00", "11:00");
    assertThat(service.covered("room", LocalDate.of(2026, 10, 5))).isTrue();
    assertThat(service.covered("missing", LocalDate.of(2026, 10, 5))).isFalse();
  }

  @Test
  void publicationCannotOverrideApprovedBookingAndRejectedPublishIsAtomic() throws Exception {
    String id =
        reviewed("CSE-V", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31), "09:00", "10:00");
    jdbc.update(
        "INSERT INTO occupancies(id,room_id,starts_at,ends_at,kind,source_id) VALUES"
            + " ('booking','room',?,?,'BOOKING','booking')",
        OffsetDateTime.parse("2026-10-05T09:30:00+05:30"),
        OffsetDateTime.parse("2026-10-05T10:30:00+05:30"));
    assertThatThrownBy(() -> service.publish(id, 1, admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("approved booking");
    assertThat(service.detail(id, admin).get("status")).isEqualTo("REVIEWED");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM timetable_publications", Integer.class))
        .isZero();
  }
  @Test
  void concurrentPublicationOfConflictingScopesHasOneWinner() throws Exception {
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    String a = reviewed("CSE-V", from, until, "09:00", "10:00"),
        b = reviewed("CSE-III", from, until, "09:30", "10:30");
    var executor = Executors.newFixedThreadPool(2);
    try {
      List<Callable<Boolean>> jobs = List.of(() -> attemptPublish(a), () -> attemptPublish(b));
      var results = executor.invokeAll(jobs);
      assertThat(
              results.stream()
                  .filter(
                      result -> {
                        try {
                          return result.get();
                        } catch (Exception error) {
                          throw new RuntimeException(error);
                        }
                      })
                  .count())
          .isEqualTo(1);
    } finally {
      executor.shutdown();
    }
    assertThat(jdbc.queryForObject("SELECT count(*) FROM timetable_publications", Integer.class))
        .isEqualTo(1);
  }

  private boolean attemptPublish(String id) {
    try {
      service.publish(id, 1, admin);
      return true;
    } catch (ApiException error) {
      return false;
    }
  }

  @Test
  void onlineSessionPreservedWithoutRoomIdAndDoesNotOccupyPhysicalRooms() throws Exception {
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    String id = draft("CSE-ONLINE", from, until);

    var onlineSession =
        new ImportData.Session(
            "online-1",
            0,
            "10:00",
            "11:00",
            null,
            "ONLINE - Cloud Computing",
            List.of("F001"),
            "A",
            "G1",
            Map.of("delivery_mode", "ONLINE", "section", "A", "group", "G1"));

    service.review(
        id,
        new TimetableService.Review(0, List.of(onlineSession), List.of(), true),
        admin);

    var reviewedDetail = service.detail(id, admin);
    @SuppressWarnings("unchecked")
    var sessions = (List<ImportData.Session>) reviewedDetail.get("sessions");
    assertThat(sessions).hasSize(1);
    assertThat(sessions.get(0).roomId()).isNull();
    assertThat(sessions.get(0).section()).isEqualTo("A");
    assertThat(sessions.get(0).group()).isEqualTo("G1");
    assertThat(sessions.get(0).isOnline()).isTrue();

    service.publish(id, 1, admin);

    LocalDate testDate = LocalDate.of(2026, 10, 5); // Monday (weekday 0)
    // Physical room "room" must NOT be occupied by this online session!
    assertThat(service.busy("room", testDate)).isEmpty();

    // Teacher Finder must return ONLINE location without error and include section/group
    var cookie = sessionFor("FACULTY", "gehu-hill-dehradun");
    mvc.perform(get("/api/timetables/teachers/F001/schedule").param("date", "2026-10-05").cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessions[0].subject").value("ONLINE - Cloud Computing"))
        .andExpect(jsonPath("$.sessions[0].room_id").doesNotExist())
        .andExpect(jsonPath("$.sessions[0].room_code").value("ONLINE"))
        .andExpect(jsonPath("$.sessions[0].location").value("ONLINE"))
        .andExpect(jsonPath("$.sessions[0].building").value("ONLINE"))
        .andExpect(jsonPath("$.sessions[0].section").value("A"))
        .andExpect(jsonPath("$.sessions[0].group").value("G1"));
  }

  @Test
  void physicalAndOnlineCoexistAtSameTimeWithoutRoomConflictAndExposeSectionGroup() throws Exception {
    service.addFaculty("F002", "Second Faculty", admin);
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    String id = draft("CSE-MIXED", from, until);

    var physicalSession =
        new ImportData.Session(
            "phys-1",
            0,
            "09:00",
            "10:00",
            "room",
            "CS301-Physical",
            List.of("F001"),
            "B",
            "G2",
            Map.of("section", "B", "group", "G2"));

    var onlineSession =
        new ImportData.Session(
            "online-2",
            0,
            "09:00",
            "10:00",
            null,
            "SWAYAM - AI Ethics",
            List.of("F002"),
            "B",
            "G1",
            Map.of("delivery_mode", "ONLINE", "section", "B", "group", "G1"));

    service.review(
        id,
        new TimetableService.Review(0, List.of(physicalSession, onlineSession), List.of("room"), true),
        admin);

    service.publish(id, 1, admin);

    LocalDate testDate = LocalDate.of(2026, 10, 5);
    // Physical room busy interval must only include the physical session
    var busy = service.busy("room", testDate);
    assertThat(busy).hasSize(1);
    assertThat(busy.get(0).startTime()).isEqualTo("09:00");
    assertThat(busy.get(0).endTime()).isEqualTo("10:00");
    assertThat(busy.get(0).section()).isEqualTo("B");
    assertThat(busy.get(0).group()).isEqualTo("G2");

    // Room schedule endpoint exposes section and group for the physical session
    mvc.perform(get("/api/rooms/room/schedule").param("date", "2026-10-05"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessions[0].title").value("CLASS"))
        .andExpect(jsonPath("$.sessions[0].section").value("B"))
        .andExpect(jsonPath("$.sessions[0].group").value("G2"));
  }

  @Test
  void validationEnforcesOperatingHoursAndRejectsMissingRoomForPhysicalSessions() throws Exception {
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    String id = draft("CSE-VALIDATE", from, until);

    // 1. Physical session without roomId is rejected with 422
    var missingRoomSession =
        new ImportData.Session(
            "bad-1",
            0,
            "09:00",
            "10:00",
            null,
            "PHYSICAL - No Room Assigned",
            List.of("F001"),
            "A",
            "G1",
            Map.of());

    assertThatThrownBy(
            () ->
                service.review(
                    id,
                    new TimetableService.Review(0, List.of(missingRoomSession), List.of("room"), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("approved campus room ID");

    // 2. Online session before operating hours (07:00) is rejected with 422
    var earlyOnlineSession =
        new ImportData.Session(
            "bad-2",
            0,
            "07:00",
            "08:00",
            null,
            "ONLINE - Too Early",
            List.of("F001"),
            "A",
            "G1",
            Map.of("delivery_mode", "ONLINE"));

    assertThatThrownBy(
            () ->
                service.review(
                    id,
                    new TimetableService.Review(0, List.of(earlyOnlineSession), List.of(), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("campus operating hours");

    // 3. Faculty collision between physical and online session is rejected with 422
    var physSession =
        new ImportData.Session(
            "good-1",
            0,
            "11:00",
            "12:00",
            "room",
            "Physics Lab",
            List.of("F001"),
            "A",
            "G1",
            Map.of());

    var clashingOnline =
        new ImportData.Session(
            "bad-3",
            0,
            "11:30",
            "12:30",
            null,
            "ONLINE - Clashing Faculty",
            List.of("F001"),
            "A",
            "G2",
            Map.of("delivery_mode", "ONLINE"));

    assertThatThrownBy(
            () ->
                service.review(
                    id,
                    new TimetableService.Review(
                        0, List.of(physSession, clashingOnline), List.of("room"), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("scheduled for overlapping classes");
  }

  @Test
  void subjectNameAloneDoesNotClassifyAsOnline() throws Exception {
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    String id = draft("CSE-V", from, until);

    // "Online Algorithms" with null roomId and no online metadata must fail validation (422)
    var fakeOnlineSession =
        new ImportData.Session(
            "s1",
            0,
            "10:00",
            "11:00",
            null,
            "Online Algorithms",
            List.of("F001"),
            "A",
            "G1",
            Map.of());

    assertThatThrownBy(
            () ->
                service.review(
                    id,
                    new TimetableService.Review(0, List.of(fakeOnlineSession), List.of("room"), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("approved campus room ID");

    // But with an approved room ID, "Online Algorithms" succeeds
    var validSession =
        new ImportData.Session(
            "s2",
            0,
            "10:00",
            "11:00",
            "room",
            "Online Algorithms",
            List.of("F001"),
            "A",
            "G1",
            Map.of());

    var reviewed =
        service.review(
            id,
            new TimetableService.Review(0, List.of(validSession), List.of("room"), true),
            admin);
    assertThat(reviewed).isNotNull();
  }

  @Test
  void crossScopeFacultyConflictsAreRejectedAcrossAllSessionTypes() throws Exception {
    jdbc.update(
        "INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room2','018','CLASSROOM','Main',40)"
            + " ON CONFLICT DO NOTHING");

    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);

    // 1. Physical - Physical cross-scope faculty conflict (different rooms, same faculty, overlapping time)
    String scope1 = draft("CSE-III", from, until);
    var s1 =
        new ImportData.Session(
            "s1",
            0,
            "09:00",
            "10:00",
            "room",
            "Data Structures",
            List.of("F001"),
            "A",
            null,
            Map.of());
    service.review(
        scope1,
        new TimetableService.Review(0, List.of(s1), List.of("room"), true),
        admin);
    service.publish(scope1, 1, admin);

    String scope2 = draft("CSE-V", from, until);
    var s2 =
        new ImportData.Session(
            "s2",
            0,
            "09:30",
            "10:30",
            "room2",
            "Operating Systems",
            List.of("F001"),
            "B",
            null,
            Map.of());
    service.review(
        scope2,
        new TimetableService.Review(0, List.of(s2), List.of("room2"), true),
        admin);

    assertThatThrownBy(() -> service.publish(scope2, 1, admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("Timetable conflicts with another published scope ('CSE-III') for faculty member 'Faculty'");

    // 2. Physical - Online cross-scope faculty conflict (Scope 1 physical, Scope 3 online)
    String scope3 = draft("CSE-VII", from, until);
    var s3 =
        new ImportData.Session(
            "s3",
            0,
            "09:30",
            "10:30",
            null,
            "Cloud Computing",
            List.of("F001"),
            "C",
            null,
            Map.of("delivery_mode", "ONLINE"));
    service.review(
        scope3,
        new TimetableService.Review(0, List.of(s3), List.of(), true),
        admin);

    assertThatThrownBy(() -> service.publish(scope3, 1, admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("Timetable conflicts with another published scope ('CSE-III') for faculty member 'Faculty'");

    // 3. Online - Online cross-scope faculty conflict
    // First, clear and publish an online scope
    jdbc.execute("TRUNCATE timetable_publications, timetable_revisions CASCADE");
    String onlineScope1 = draft("ONLINE-SCOPE-1", from, until);
    var os1 =
        new ImportData.Session(
            "os1",
            1, // Tuesday
            "14:00",
            "15:00",
            null,
            "Online AI",
            List.of("F001"),
            "A",
            null,
            Map.of("delivery_mode", "ONLINE"));
    service.review(
        onlineScope1,
        new TimetableService.Review(0, List.of(os1), List.of(), true),
        admin);
    service.publish(onlineScope1, 1, admin);

    String onlineScope2 = draft("ONLINE-SCOPE-2", from, until);
    var os2 =
        new ImportData.Session(
            "os2",
            1, // Tuesday
            "14:30",
            "15:30",
            null,
            "Online ML",
            List.of("F001"),
            "B",
            null,
            Map.of("delivery_mode", "ONLINE"));
    service.review(
        onlineScope2,
        new TimetableService.Review(0, List.of(os2), List.of(), true),
        admin);

    assertThatThrownBy(() -> service.publish(onlineScope2, 1, admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("Timetable conflicts with another published scope ('ONLINE-SCOPE-1') for faculty member 'Faculty'");

    // 4. Non-overlapping sessions across scopes publish successfully
    String nonOverlapScope = draft("CSE-NON-OVERLAP", from, until);
    var nos =
        new ImportData.Session(
            "nos",
            1, // Tuesday
            "16:00",
            "17:00",
            "room",
            "Compiler Design",
            List.of("F001"),
            "A",
            null,
            Map.of());
    service.review(
        nonOverlapScope,
        new TimetableService.Review(0, List.of(nos), List.of("room"), true),
        admin);
    var published = service.publish(nonOverlapScope, 1, admin);
    assertThat(published).isNotNull();
    assertThat(published.get("status")).isEqualTo("PUBLISHED");
  }

  /**
   * Under the current schema (V2__timetables.sql), timetable_faculty.id is a global primary key
   * bound to a single campus_id, preventing the same faculty ID from being registered across campuses.
   * This test verifies cross-campus timetable isolation: distinct campuses (e.g. Dehradun and Bhimtal)
   * can publish simultaneous sessions for their approved faculty at the identical weekday and time window
   * without cross-campus scope interference or false conflicts.
   */
  @Test
  void crossCampusTimetableIsolationAllowsSimultaneousSchedules() throws Exception {
    var adminOther =
        new AuthenticatedUser(
            "admin2", "Admin Other", "admin2@test.invalid", "ADMIN", "gehu-bhimtal", "CS");
    jdbc.update(
        "INSERT INTO users(id,full_name,email,password_hash,role,campus_id) VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING",
        "admin2",
        "Admin Other",
        "admin2@test.invalid",
        "unused",
        "ADMIN",
        "gehu-bhimtal");
    jdbc.update(
        "INSERT INTO rooms(id,code,kind,building,capacity,campus_id) VALUES ('room-bhimtal','017','CLASSROOM','Main',40,'gehu-bhimtal')"
            + " ON CONFLICT DO NOTHING");
    service.addFaculty("F-BHIMTAL", "Faculty Bhimtal", adminOther);

    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);

    // Publish Scope 1 on gehu-hill-dehradun for F001, Monday 09:00-10:00
    String scopeDehradun = draft("CSE-DEHRADUN", from, until);
    var s1 =
        new ImportData.Session(
            "s1",
            0,
            "09:00",
            "10:00",
            "room",
            "Algorithms",
            List.of("F001"),
            "A",
            null,
            Map.of());
    service.review(
        scopeDehradun,
        new TimetableService.Review(0, List.of(s1), List.of("room"), true),
        admin);
    var pub1 = service.publish(scopeDehradun, 1, admin);
    assertThat(pub1.get("status")).isEqualTo("PUBLISHED");

    // Publish Scope 2 on gehu-bhimtal for F-BHIMTAL, Monday 09:00-10:00 (exact same weekday & time)
    String scopeBhimtal = draftFor(adminOther, "CSE-BHIMTAL", from, until);
    var s2 =
        new ImportData.Session(
            "s2",
            0,
            "09:00",
            "10:00",
            "room-bhimtal",
            "Algorithms Bhimtal",
            List.of("F-BHIMTAL"),
            "B",
            null,
            Map.of());
    service.review(
        scopeBhimtal,
        new TimetableService.Review(0, List.of(s2), List.of("room-bhimtal"), true),
        adminOther);

    var pub2 = service.publish(scopeBhimtal, 1, adminOther);
    assertThat(pub2.get("status")).isEqualTo("PUBLISHED");
  }

  @Test
  void multiFacultySessionRejectsConflictWhenOneCoTeacherOverlaps() throws Exception {
    service.addFaculty("F002", "Second Faculty", admin);
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);

    // Scope 1: Faculty F001 teaching solo on Monday 10:00-11:00 in "room"
    String scope1 = draft("CSE-SOLO", from, until);
    var s1 =
        new ImportData.Session(
            "s1",
            0,
            "10:00",
            "11:00",
            "room",
            "Computer Networks",
            List.of("F001"),
            "A",
            null,
            Map.of());
    service.review(
        scope1,
        new TimetableService.Review(0, List.of(s1), List.of("room"), true),
        admin);
    service.publish(scope1, 1, admin);

    // Scope 2: Co-taught session with F002 and F001 overlapping time on Monday 10:30-11:30 in "room2"
    jdbc.update(
        "INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room2','018','CLASSROOM','Main',40)"
            + " ON CONFLICT DO NOTHING");
    String scope2 = draft("CSE-COTAUGHT", from, until);
    var s2 =
        new ImportData.Session(
            "s2",
            0,
            "10:30",
            "11:30",
            "room2",
            "Networks Lab",
            List.of("F002", "F001"),
            "B",
            null,
            Map.of());
    service.review(
        scope2,
        new TimetableService.Review(0, List.of(s2), List.of("room2"), true),
        admin);

    assertThatThrownBy(() -> service.publish(scope2, 1, admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("Timetable conflicts with another published scope ('CSE-SOLO') for faculty member 'Faculty'");
  }

  @Test
  void sameFacultyOverlappingTimesWithinSameCampusAndOverlappingDateWindowsRejected() throws Exception {
    jdbc.update(
        "INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room2','018','CLASSROOM','Main',40)"
            + " ON CONFLICT DO NOTHING");

    var from1 = LocalDate.of(2026, 7, 1);
    var until1 = LocalDate.of(2026, 12, 31);
    var from2 = LocalDate.of(2026, 9, 1);
    var until2 = LocalDate.of(2026, 11, 30); // fully inside [from1, until1]

    String scope1 = draft("SCOPE-A", from1, until1);
    var s1 =
        new ImportData.Session(
            "s1",
            0,
            "09:00",
            "10:00",
            "room",
            "Operating Systems",
            List.of("F001"),
            "A",
            null,
            Map.of());
    service.review(
        scope1,
        new TimetableService.Review(0, List.of(s1), List.of("room"), true),
        admin);
    service.publish(scope1, 1, admin);

    String scope2 = draft("SCOPE-B", from2, until2);
    var s2 =
        new ImportData.Session(
            "s2",
            0,
            "09:30",
            "10:30",
            "room2",
            "Database Systems",
            List.of("F001"),
            "B",
            null,
            Map.of());
    service.review(
        scope2,
        new TimetableService.Review(0, List.of(s2), List.of("room2"), true),
        admin);

    assertThatThrownBy(() -> service.publish(scope2, 1, admin))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("Timetable conflicts with another published scope ('SCOPE-A') for faculty member 'Faculty'");
  }

  @Test
  void sameFacultyOverlappingTimesWithinSameCampusNonOverlappingDateWindowsAllowed() throws Exception {
    var springFrom = LocalDate.of(2026, 1, 1);
    var springUntil = LocalDate.of(2026, 6, 30);
    var autumnFrom = LocalDate.of(2026, 7, 1);
    var autumnUntil = LocalDate.of(2026, 12, 31);

    String springScope = draft("TERM-SPRING", springFrom, springUntil);
    var springSession =
        new ImportData.Session(
            "s-spring",
            0,
            "09:00",
            "10:00",
            "room",
            "Spring Course",
            List.of("F001"),
            "A",
            null,
            Map.of());
    service.review(
        springScope,
        new TimetableService.Review(0, List.of(springSession), List.of("room"), true),
        admin);
    var springPub = service.publish(springScope, 1, admin);
    assertThat(springPub.get("status")).isEqualTo("PUBLISHED");

    // Same faculty, same room, same weekday and time slot, but non-overlapping date window
    String autumnScope = draft("TERM-AUTUMN", autumnFrom, autumnUntil);
    var autumnSession =
        new ImportData.Session(
            "s-autumn",
            0,
            "09:00",
            "10:00",
            "room",
            "Autumn Course",
            List.of("F001"),
            "A",
            null,
            Map.of());
    service.review(
        autumnScope,
        new TimetableService.Review(0, List.of(autumnSession), List.of("room"), true),
        admin);
    var autumnPub = service.publish(autumnScope, 1, admin);
    assertThat(autumnPub.get("status")).isEqualTo("PUBLISHED");
  }

  @Test
  void expiredPublicationDoesNotCauseFalseConflictWhenPublishingNewRevision() throws Exception {
    var expiredFrom = LocalDate.of(2025, 7, 1);
    var expiredUntil = LocalDate.of(2025, 12, 31);
    var currentFrom = LocalDate.of(2026, 7, 1);
    var currentUntil = LocalDate.of(2026, 12, 31);

    String expiredScope = draft("PAST-YEAR-2025", expiredFrom, expiredUntil);
    var expiredSession =
        new ImportData.Session(
            "s-past",
            0,
            "09:00",
            "10:00",
            "room",
            "Past Year Course",
            List.of("F001"),
            "A",
            null,
            Map.of());
    service.review(
        expiredScope,
        new TimetableService.Review(0, List.of(expiredSession), List.of("room"), true),
        admin);
    var expiredPub = service.publish(expiredScope, 1, admin);
    assertThat(expiredPub.get("status")).isEqualTo("PUBLISHED");

    // New publication in 2026 with same faculty, room, day and time must not conflict with expired 2025 publication
    String currentScope = draft("CURRENT-YEAR-2026", currentFrom, currentUntil);
    var currentSession =
        new ImportData.Session(
            "s-current",
            0,
            "09:00",
            "10:00",
            "room",
            "Current Year Course",
            List.of("F001"),
            "A",
            null,
            Map.of());
    service.review(
        currentScope,
        new TimetableService.Review(0, List.of(currentSession), List.of("room"), true),
        admin);
    var currentPub = service.publish(currentScope, 1, admin);
    assertThat(currentPub.get("status")).isEqualTo("PUBLISHED");
  }

  @Test
  void onlineSessionWithNullOrEmptyFacultyDoesNotCrashTeacherSchedule() throws Exception {
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    String id = draft("CSE-FACULTY-NULL", from, until);

    var onlineEmptyFaculty =
        new ImportData.Session(
            "online-empty",
            0,
            "10:00",
            "11:00",
            null,
            "MOOC Autonomous Study",
            List.of(),
            "A",
            null,
            Map.of("delivery_mode", "ONLINE"));

    var onlineNullFaculty =
        new ImportData.Session(
            "online-null",
            0,
            "11:00",
            "12:00",
            null,
            "Swayam Asynchronous",
            null,
            "A",
            null,
            Map.of("delivery_mode", "ONLINE"));

    var facultySession =
        new ImportData.Session(
            "phys-f001",
            0,
            "14:00",
            "15:00",
            "room",
            "Operating Systems",
            List.of("F001"),
            "A",
            null,
            Map.of());

    String jsonSessions = json.writeValueAsString(List.of(onlineEmptyFaculty, onlineNullFaculty, facultySession));
    String scopeId = jdbc.queryForObject("SELECT scope_id FROM timetable_revisions WHERE id=?", String.class, id);
    jdbc.update(
        "UPDATE timetable_revisions SET sessions=?::jsonb, status='PUBLISHED', published_at=now(), valid_from=?, valid_until=? WHERE id=?",
        jsonSessions, from, until, id);
    jdbc.update(
        "INSERT INTO timetable_publications(id, scope_id, revision_id, valid_from, valid_until) VALUES (?, ?, ?, ?, ?)",
        UUID.randomUUID().toString(), scopeId, id, from, until);

    var cookie = sessionFor("FACULTY", "gehu-hill-dehradun");
    LocalDate testDate = LocalDate.of(2026, 10, 5); // Monday

    // Querying F001 should not crash despite online sessions with empty or null facultyIds
    mvc.perform(get("/api/timetables/teachers/F001/schedule").param("date", testDate.toString()).cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessions").isArray())
        .andExpect(jsonPath("$.sessions[0].subject").value("Operating Systems"));

    // Querying an unrelated faculty should also not crash and return empty sessions
    service.addFaculty("F003", "Third Faculty", admin);
    mvc.perform(get("/api/timetables/teachers/F003/schedule").param("date", testDate.toString()).cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessions").isArray())
        .andExpect(jsonPath("$.sessions").isEmpty());
  }

  @Test
  void missingRoomLookupDoesNotCrashTeacherScheduleAndReturnsFallback() throws Exception {
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    String id = draft("CSE-MISSING-ROOM", from, until);

    var missingRoomSession =
        new ImportData.Session(
            "missing-room-s",
            0,
            "10:00",
            "11:00",
            "room-deleted-999",
            "Ghost Room Lecture",
            List.of("F001"),
            "A",
            null,
            Map.of());

    String jsonSessions = json.writeValueAsString(List.of(missingRoomSession));
    String scopeId = jdbc.queryForObject("SELECT scope_id FROM timetable_revisions WHERE id=?", String.class, id);
    jdbc.update(
        "UPDATE timetable_revisions SET sessions=?::jsonb, status='PUBLISHED', published_at=now(), valid_from=?, valid_until=? WHERE id=?",
        jsonSessions, from, until, id);
    jdbc.update(
        "INSERT INTO timetable_publications(id, scope_id, revision_id, valid_from, valid_until) VALUES (?, ?, ?, ?, ?)",
        UUID.randomUUID().toString(), scopeId, id, from, until);

    var cookie = sessionFor("FACULTY", "gehu-hill-dehradun");
    LocalDate testDate = LocalDate.of(2026, 10, 5); // Monday

    mvc.perform(get("/api/timetables/teachers/F001/schedule").param("date", testDate.toString()).cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessions[0].subject").value("Ghost Room Lecture"))
        .andExpect(jsonPath("$.sessions[0].room_id").value("room-deleted-999"))
        .andExpect(jsonPath("$.sessions[0].room_code").value("room-deleted-999"))
        .andExpect(jsonPath("$.sessions[0].building").value("Unassigned"))
        .andExpect(jsonPath("$.sessions[0].location").value("Room room-deleted-999 (Unassigned)"));
  }

  private ImportData.Session sectionSession(
      String id,
      String start,
      String end,
      String roomId,
      String subject,
      String facultyId,
      String section,
      String group) {
    Map<String, Object> source = new java.util.HashMap<>();
    if (section != null) source.put("section", section);
    if (group != null) source.put("group", group);
    if (roomId == null) source.put("delivery_mode", "ONLINE");
    return new ImportData.Session(
        id,
        0,
        start,
        end,
        roomId,
        subject,
        facultyId != null ? List.of(facultyId) : List.of(),
        section,
        group,
        source);
  }

  @Test
  void sameSectionOverlappingTimeDifferentRoomsAndFacultyFailsValidation() throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room-2','018','CLASSROOM','Main',40)");
    service.addFaculty("F002", "Second Faculty", admin);
    var s1 = sectionSession("s1", "09:00", "10:00", "room", "Data Structures", "F001", "A", null);
    var s2 = sectionSession("s2", "09:30", "10:30", "room-2", "Operating Systems", "F002", "A", null);

    String id = draft("CSE-SEC-CONFLICT", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31));
    assertThatThrownBy(
            () ->
                service.review(
                    id,
                    new TimetableService.Review(0, List.of(s1, s2), List.of("room", "room-2"), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .matches(ex -> ((ApiException) ex).status() == 422)
        .hasMessage(
            "Section 'A' is scheduled for overlapping classes on weekday 0 (09:00-10:00 'Data Structures' and 09:30-10:30 'Operating Systems')");
  }

  @Test
  void differentSectionsOverlappingTimeAllowed() throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room-2','018','CLASSROOM','Main',40)");
    service.addFaculty("F002", "Second Faculty", admin);
    var s1 = sectionSession("s1", "09:00", "10:00", "room", "Data Structures", "F001", "A", null);
    var s2 = sectionSession("s2", "09:00", "10:00", "room-2", "Operating Systems", "F002", "B", null);

    String id = draft("CSE-SEC-DIFF", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31));
    var review =
        service.review(
            id,
            new TimetableService.Review(0, List.of(s1, s2), List.of("room", "room-2"), true),
            admin);
    assertThat(review.get("status")).isEqualTo("REVIEWED");
  }

  @Test
  void nullOrBlankSectionValuesDoNotTriggerSectionConflict() throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room-2','018','CLASSROOM','Main',40)");
    service.addFaculty("F002", "Second Faculty", admin);
    service.addFaculty("F003", "Third Faculty", admin);
    var s1 = sectionSession("s1", "09:00", "10:00", "room", "Data Structures", "F001", null, null);
    var s2 = sectionSession("s2", "09:00", "10:00", null, "Online Cloud", "F002", "   ", null);
    var s3 = sectionSession("s3", "09:00", "10:00", "room-2", "Algorithms", "F003", "A", null);

    String id = draft("CSE-SEC-NULL", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31));
    var review =
        service.review(
            id,
            new TimetableService.Review(0, List.of(s1, s2, s3), List.of("room", "room-2"), true),
            admin);
    assertThat(review.get("status")).isEqualTo("REVIEWED");
  }

  @Test
  void differentExplicitSubgroupsG1AndG2AllowedConcurrently() throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room-2','018','CLASSROOM','Main',40)");
    service.addFaculty("F002", "Second Faculty", admin);
    var s1 = sectionSession("s1", "09:00", "10:00", "room", "Data Structures Lab", "F001", "A", "G1");
    var s2 = sectionSession("s2", "09:00", "10:00", "room-2", "Networks Lab", "F002", "A", "G2");

    String id = draft("CSE-SUBGROUP-DIFF", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31));
    var review =
        service.review(
            id,
            new TimetableService.Review(0, List.of(s1, s2), List.of("room", "room-2"), true),
            admin);
    assertThat(review.get("status")).isEqualTo("REVIEWED");
  }

  @Test
  void sameSubgroupG1VsG1TriggersConflict() throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room-2','018','CLASSROOM','Main',40)");
    service.addFaculty("F002", "Second Faculty", admin);
    var s1 = sectionSession("s1", "09:00", "10:00", "room", "Data Structures Lab", "F001", "A", "G1");
    var s2 = sectionSession("s2", "09:30", "10:30", "room-2", "Networks Lab", "F002", "A", "G1");

    String id = draft("CSE-SUBGROUP-SAME", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31));
    assertThatThrownBy(
            () ->
                service.review(
                    id,
                    new TimetableService.Review(0, List.of(s1, s2), List.of("room", "room-2"), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .matches(ex -> ((ApiException) ex).status() == 422)
        .hasMessageContaining("Section 'A' is scheduled for overlapping classes");
  }

  @Test
  void wholeSectionNullGroupVsG1TriggersConflict() throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room-2','018','CLASSROOM','Main',40)");
    service.addFaculty("F002", "Second Faculty", admin);
    var s1 = sectionSession("s1", "09:00", "10:00", "room", "Data Structures Lecture", "F001", "A", null);
    var s2 = sectionSession("s2", "09:30", "10:30", "room-2", "Networks Lab", "F002", "A", "G1");

    String id = draft("CSE-WHOLE-VS-G1", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31));
    assertThatThrownBy(
            () ->
                service.review(
                    id,
                    new TimetableService.Review(0, List.of(s1, s2), List.of("room", "room-2"), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .matches(ex -> ((ApiException) ex).status() == 422)
        .hasMessageContaining("Section 'A' is scheduled for overlapping classes");
  }

  @Test
  void nullGroupVsAllGroupTriggersConflict() throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room-2','018','CLASSROOM','Main',40)");
    service.addFaculty("F002", "Second Faculty", admin);
    var s1 = sectionSession("s1", "09:00", "10:00", "room", "Data Structures Lecture", "F001", "A", null);
    var s2 = sectionSession("s2", "09:30", "10:30", "room-2", "Mathematics Lecture", "F002", "A", "ALL");

    String id = draft("CSE-NULL-VS-ALL", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31));
    assertThatThrownBy(
            () ->
                service.review(
                    id,
                    new TimetableService.Review(0, List.of(s1, s2), List.of("room", "room-2"), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .matches(ex -> ((ApiException) ex).status() == 422)
        .hasMessageContaining("Section 'A' is scheduled for overlapping classes");
  }

  @Test
  void group1VariationsNormalizeAndTriggerConflict() throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room-2','018','CLASSROOM','Main',40)");
    service.addFaculty("F002", "Second Faculty", admin);
    var s1 = sectionSession("s1", "09:00", "10:00", "room", "Data Structures Lab", "F001", "A", "Group 1");
    var s2 = sectionSession("s2", "09:30", "10:30", "room-2", "Networks Lab", "F002", "a", "g1");

    String id = draft("CSE-GRP-NORM", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31));
    assertThatThrownBy(
            () ->
                service.review(
                    id,
                    new TimetableService.Review(0, List.of(s1, s2), List.of("room", "room-2"), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .matches(ex -> ((ApiException) ex).status() == 422)
        .hasMessageContaining("Section 'A' is scheduled for overlapping classes");
  }

  @Test
  void differentSemestersWithSameSectionLetterDoNotConflictAcrossScopes() throws Exception {
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('room-2','018','CLASSROOM','Main',40)");
    service.addFaculty("F002", "Second Faculty", admin);

    var s1 = sectionSession("sem3-s1", "09:00", "10:00", "room", "Data Structures", "F001", "A", null);
    String id1 = draft("CSE-SEM3", from, until);
    service.review(id1, new TimetableService.Review(0, List.of(s1), List.of("room"), true), admin);
    service.publish(id1, 1, admin);

    var s2 = sectionSession("sem5-s1", "09:00", "10:00", "room-2", "Compiler Design", "F002", "A", null);
    String id2 = draft("CSE-SEM5", from, until);
    service.review(id2, new TimetableService.Review(0, List.of(s2), List.of("room-2"), true), admin);
    var pubResult = service.publish(id2, 1, admin);
    assertThat(pubResult.get("status")).isEqualTo("PUBLISHED");
  }

  @Test
  void combinedMultiSectionSemesterVPdfUploadReviewPublishAndAvailability() throws Exception {
    java.nio.file.Path root = java.nio.file.Path.of("").toAbsolutePath();
    while (root != null && !java.nio.file.Files.isDirectory(root.resolve("data/sources/gehu-dehradun"))) {
      root = root.getParent();
    }
    assertThat(root).isNotNull();
    byte[] pdfBytes =
        java.nio.file.Files.readAllBytes(
            root.resolve("data/sources/gehu-dehradun/B.Tech-C.S.E-V-TT-2.pdf"));

    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('r-106','106','LT','Main',120)");
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('r-224','224','LT','Main',120)");
    service.addFaculty("fac-himanshu", "Mr. Himanshu Namdev", admin);
    service.addFaculty("fac-aashish", "Dr. Aashish Garg", admin);

    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    var uploaded =
        service.upload(admin, "B.Tech-C.S.E-V-TT-2.pdf", pdfBytes, "BTECH-CSE-V", from, until, List.of());
    String draftId = uploaded.get("id").toString();

    // Reload from PostgreSQL and verify sessions, sections, metadata, roomId, facultyIds, and faculty_hint
    var reloaded = service.detail(draftId, admin);
    assertThat(reloaded.get("status")).isEqualTo("DRAFT");
    @SuppressWarnings("unchecked")
    var sessions = (List<ImportData.Session>) reloaded.get("sessions");
    assertThat(sessions).hasSize(554);
    assertThat(sessions).allSatisfy(s -> {
      assertThat(s.section()).isNotBlank();
      assertThat(s.startTime()).isNotBlank();
      assertThat(s.endTime()).isNotBlank();
      assertThat(s.subject()).isNotBlank();
      assertThat(s.source().get("course")).isEqualTo("B.Tech C.S.E");
      assertThat(s.source().get("semester")).isEqualTo("V");
    });

    // Verify no duplicate (section, weekday, time, subject) keys after ELECTIVE expansion
    var uniqueKeys = new java.util.HashSet<String>();
    for (var s : sessions) {
      String key = s.section() + "|" + s.weekday() + "|" + s.startTime() + "|" + s.endTime() + "|" + s.subject();
      assertThat(uniqueKeys.add(key)).as("Duplicate session key: %s", key).isTrue();
    }

    // Verify expanded ELECTIVE sessions retain distinct subjects, sections, and faculty/venue hints
    var a1Electives =
        sessions.stream()
            .filter(s -> "A1".equals(s.section()) && "ELECTIVE".equals(s.source().get("elective_group")))
            .toList();
    assertThat(a1Electives).isNotEmpty();
    assertThat(a1Electives)
        .extracting(ImportData.Session::subject)
        .contains("TCS 584", "TCS 595", "TCS 597E", "TCS 509");
    assertThat(a1Electives)
        .allSatisfy(s -> {
          assertThat(s.source().get("faculty_hint")).isNotNull();
          assertThat(s.source().get("venue_hint")).isNotNull();
        });

    var a1Tcs504 =
        sessions.stream()
            .filter(s -> "A1".equals(s.section()) && "TCS 504".equals(s.subject()))
            .toList();
    assertThat(a1Tcs504).hasSize(3);
    assertThat(a1Tcs504)
        .extracting(ImportData.Session::roomId)
        .containsExactlyInAnyOrder("r-224", "r-224", "r-106");
    assertThat(a1Tcs504)
        .allSatisfy(
            s -> {
              assertThat(s.facultyIds()).containsExactly("fac-himanshu");
              assertThat(s.source().get("faculty_hint")).isEqualTo("Mr. Himanshu Namdev");
            });

    // Review & publish clean subset (including manual correction of another section's session)
    var a2First =
        sessions.stream()
            .filter(s -> "A2".equals(s.section()) && s.roomId() != null)
            .findFirst()
            .orElseThrow();
    var a2Corrected =
        new ImportData.Session(
            a2First.id(),
            a2First.weekday(),
            a2First.startTime(),
            a2First.endTime(),
            "room",
            "TCS 502",
            List.of("fac-aashish"),
            "A2",
            a2First.group(),
            a2First.source());

    List<ImportData.Session> reviewedList = new java.util.ArrayList<>(a1Tcs504);
    reviewedList.add(a2Corrected);

    service.review(
        draftId,
        new TimetableService.Review(0, reviewedList, List.of("room", "r-106", "r-224"), true),
        admin);
    var published = service.publish(draftId, 1, admin);
    assertThat(published.get("status")).isEqualTo("PUBLISHED");

    // Verify availability and teacher schedule reflect published sessions
    LocalDate monday = LocalDate.of(2026, 7, 13);
    assertThat(service.covered("r-224", monday)).isTrue();
    assertThat(service.busy("r-224", monday))
        .anyMatch(b -> "11:05".equals(b.startTime()) && "12:00".equals(b.endTime()));
    assertThat(service.isFacultyBusy("fac-himanshu", monday, java.time.LocalTime.of(11, 5), java.time.LocalTime.of(12, 0)))
        .isTrue();

    // Re-upload creates a new draft revision without overwriting the published window
    var secondDraft =
        service.upload(admin, "B.Tech-C.S.E-V-TT-2.pdf", pdfBytes, "BTECH-CSE-V", from, until, List.of());
    assertThat(secondDraft.get("id")).isNotEqualTo(draftId);
    assertThat(secondDraft.get("status")).isEqualTo("DRAFT");
    assertThat(service.covered("r-224", monday)).isTrue();
  }

  @Test
  void facultyAutoDiscoveryCreatesPendingWithoutUsersLinksExistingIsIdempotentAndRemapsOnVerify()
      throws Exception {
    java.nio.file.Path root = java.nio.file.Path.of("").toAbsolutePath();
    while (root != null && !java.nio.file.Files.isDirectory(root.resolve("data/sources/gehu-dehradun"))) {
      root = root.getParent();
    }
    assertThat(root).isNotNull();
    byte[] pdfBytes =
        java.nio.file.Files.readAllBytes(
            root.resolve("data/sources/gehu-dehradun/B.Tech-C.S.E-V-TT-2.pdf"));

    // Existing verified faculty member before upload
    service.addFaculty("fac-aashish-verified", "Dr. Aashish Garg", admin);
    Integer usersBefore = jdbc.queryForObject("SELECT count(*) FROM users", Integer.class);

    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    var draft1 =
        service.upload(admin, "B.Tech-C.S.E-V-TT-2.pdf", pdfBytes, "BTECH-CSE-DISCOVERY", from, until, List.of());

    // Discovered faculty must NOT create any login accounts in users
    Integer usersAfter = jdbc.queryForObject("SELECT count(*) FROM users", Integer.class);
    assertThat(usersAfter).isEqualTo(usersBefore);

    var teachersAfterFirst = service.teachers(admin);
    assertThat(teachersAfterFirst.size()).isGreaterThan(10);

    // Existing verified faculty was linked (not duplicated) and kept VERIFIED
    var aashishMatches =
        teachersAfterFirst.stream()
            .filter(t -> "Dr. Aashish Garg".equals(t.get("name")))
            .toList();
    assertThat(aashishMatches).hasSize(1);
    assertThat(aashishMatches.get(0).get("id")).isEqualTo("fac-aashish-verified");
    assertThat(aashishMatches.get(0).get("verification_status")).isEqualTo("VERIFIED");

    // Newly discovered faculty starts as PENDING
    var himanshu =
        teachersAfterFirst.stream()
            .filter(t -> "Mr. Himanshu Namdev".equals(t.get("name")))
            .findFirst()
            .orElseThrow();
    assertThat(himanshu.get("verification_status")).isEqualTo("PENDING");

    // Repeated PDF import is idempotent (same faculty count, no duplicates)
    service.upload(admin, "B.Tech-C.S.E-V-TT-2.pdf", pdfBytes, "BTECH-CSE-DISCOVERY-2", from, until, List.of());
    assertThat(service.teachers(admin)).hasSize(teachersAfterFirst.size());

    // Verifying a pending faculty updates status to VERIFIED and safely remaps drafts
    var updated =
        service.updateFaculty(
            String.valueOf(himanshu.get("id")), "Mr. Himanshu Namdev", "VERIFIED", admin);
    assertThat(updated.get("verification_status")).isEqualTo("VERIFIED");
    assertThat(service.detail(draft1.get("id").toString(), admin).get("status")).isEqualTo("DRAFT");
  }

  @Test
  void gehuRoomChartAliasesMapOldAndNewNamesToSameCanonicalRoomWithoutDuplicates() {
    jdbc.update(
        "INSERT INTO rooms(id,code,kind,building,capacity,campus_id,active,verified) VALUES "
            + "('r-017-canon','017','CLASSROOM','CS Block',60,'gehu-hill-dehradun',true,true),"
            + "('r-cr104-legacy','CR 104','CLASSROOM','CS Block',60,'gehu-hill-dehradun',false,true) "
            + "ON CONFLICT DO NOTHING");
    jdbc.update(
        "UPDATE rooms SET canonical_room_id='r-017-canon', active=false WHERE id='r-cr104-legacy'");
    jdbc.update(
        "INSERT INTO room_aliases(id,campus_id,room_id,alias_code,alias_kind,source) VALUES "
            + "('alias-cr104','gehu-hill-dehradun','r-017-canon','CR 104','CLASSROOM','ROOM-CHART.pdf'),"
            + "('alias-017','gehu-hill-dehradun','r-017-canon','017','CLASSROOM','ROOM-CHART.pdf') "
            + "ON CONFLICT DO NOTHING");

    var extraction =
        new ImportData.Extraction(
            List.of(
                new ImportData.Session(
                    0, "10:10", "11:05", null, "TCS 501", List.of(), Map.of("text", "TCS 501\nCR 104")),
                new ImportData.Session(
                    1, "11:05", "12:00", null, "TCS 502", List.of(), Map.of("text", "TCS 502\n017 (CR)"))),
            List.of(),
            Map.of());
    var mapped =
        TimetableAutoMapper.apply(
            extraction,
            List.of(new TimetableAutoMapper.RoomCandidate("r-017-canon", "017", "CLASSROOM")),
            List.of(new TimetableAutoMapper.RoomAlias("r-017-canon", "CR 104", "CLASSROOM")),
            List.of());

    assertThat(mapped.sessions().get(0).roomId()).isEqualTo("r-017-canon");
    assertThat(mapped.sessions().get(1).roomId()).isEqualTo("r-017-canon");
  }

  @Test
  void remapRevisionPersistsResolvedRoomsForExistingDraftUsingOldRoomNamesAndAliases()
      throws Exception {
    byte[] pdfBytes;
    try (var doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
      var font =
          new org.apache.pdfbox.pdmodel.font.PDType1Font(
              org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA);
      String[][] pages = {
        {"MON", "TCS 401\n113 (CR)", "TCS 401 Automata Theory Dr. Vikrant Sharma"},
        {"TUE", "TCS 402\n224 (LT)", "TCS 402 Microprocessors Dr. Aashish Garg"},
        {"WED", "TCS 403\n124 (LT)", "TCS 403 Operating Systems Mr. Himanshu Namdev"},
        {"THU", "PCS 401\n302-A (LAB)", "PCS 401 OS Lab Dr. Vikrant Sharma"},
      };
      for (String[] p : pages) {
        var page =
            new org.apache.pdfbox.pdmodel.PDPage(
                org.apache.pdfbox.pdmodel.common.PDRectangle.A4);
        doc.addPage(page);
        try (var cs = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page)) {
          cs.beginText();
          cs.setFont(font, 10);
          cs.newLineAtOffset(40, 800);
          cs.showText("Course Name: B.Tech C.S.E  Semester: IV  Section: C1");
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
          cs.showText(p[0]);
          cs.endText();

          float y = 710;
          for (String line : p[1].split("\n")) {
            cs.beginText();
            cs.setFont(font, 9);
            cs.newLineAtOffset(130, y);
            cs.showText(line);
            cs.endText();
            y -= 12;
          }

          cs.beginText();
          cs.setFont(font, 9);
          cs.newLineAtOffset(40, 640);
          cs.showText("SUBJECT CODE SUBJECT NAME FACULTY NAME");
          cs.endText();
          cs.beginText();
          cs.setFont(font, 9);
          cs.newLineAtOffset(40, 626);
          cs.showText(p[2]);
          cs.endText();
        }
      }
      var out = new java.io.ByteArrayOutputStream();
      doc.save(out);
      pdfBytes = out.toByteArray();
    }

    // Upload before canonical/alias rooms exist in register so sessions start unresolved
    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    var draft =
        service.upload(admin, "B.Tech-CSE-IV-Sem.pdf", pdfBytes, "BTECH-CSE-IV-REMAP-TEST", from, until, List.of());
    String draftId = String.valueOf(draft.get("id"));
    @SuppressWarnings("unchecked")
    var initialSessions = (List<ImportData.Session>) draft.get("sessions");
    assertThat(initialSessions).hasSize(4);
    assertThat(initialSessions).allSatisfy(s -> {
      assertThat(s.roomId()).isNull();
      assertThat(s.facultyIds()).hasSize(1);
    });
    Map<String, List<String>> facultyBefore = new java.util.HashMap<>();
    initialSessions.forEach(s -> facultyBefore.put(s.subject(), s.facultyIds()));

    // Register old room names and V14-style aliases after import
    jdbc.update(
        "INSERT INTO rooms(id,code,kind,building,capacity,campus_id,active,verified) VALUES "
            + "('room-cr-201','CR 201','CLASSROOM','CS Block',60,'gehu-hill-dehradun',true,true),"
            + "('room-lt-301','LT 301','LT','CS Block',120,'gehu-hill-dehradun',true,true),"
            + "('room-lt-201','LT 201','LT','CS Block',120,'gehu-hill-dehradun',true,true),"
            + "('room-lab-11','LAB 11','LAB','CS Block',40,'gehu-hill-dehradun',true,true) "
            + "ON CONFLICT DO NOTHING");
    jdbc.update(
        "INSERT INTO room_aliases(id,campus_id,room_id,alias_code,alias_kind,source) VALUES "
            + "('a-113','gehu-hill-dehradun','room-cr-201','113','CLASSROOM','ROOM-CHART.pdf'),"
            + "('a-224','gehu-hill-dehradun','room-lt-301','224','LT','ROOM-CHART.pdf'),"
            + "('a-124','gehu-hill-dehradun','room-lt-201','124','LT','ROOM-CHART.pdf'),"
            + "('a-302a','gehu-hill-dehradun','room-lab-11','302-A','LAB','ROOM-CHART.pdf') "
            + "ON CONFLICT DO NOTHING");

    // Re-run auto-mapping on existing draft and verify persisted room IDs & preserved metadata
    var remapped = service.remapRevision(draftId, admin);
    var persisted = service.detail(draftId, admin);
    @SuppressWarnings("unchecked")
    var sessions = (List<ImportData.Session>) persisted.get("sessions");
    assertThat(sessions).hasSize(4);
    assertThat(sessions.stream().filter(s -> "TCS 401".equals(s.subject())).findFirst().orElseThrow().roomId())
        .isEqualTo("room-cr-201");
    assertThat(sessions.stream().filter(s -> "TCS 402".equals(s.subject())).findFirst().orElseThrow().roomId())
        .isEqualTo("room-lt-301");
    assertThat(sessions.stream().filter(s -> "TCS 403".equals(s.subject())).findFirst().orElseThrow().roomId())
        .isEqualTo("room-lt-201");
    assertThat(sessions.stream().filter(s -> "PCS 401".equals(s.subject())).findFirst().orElseThrow().roomId())
        .isEqualTo("room-lab-11");
    for (var s : sessions) {
      assertThat(s.section()).isEqualTo("C1");
      assertThat(s.facultyIds()).isEqualTo(facultyBefore.get(s.subject()));
    }
    assertThat(remapped.get("version")).isEqualTo(1);
  }

  @Test
  void ambiguousFacultyRequiresExplicitAdminResolutionBeforeRemappingDrafts() throws Exception {
    service.addFaculty("fac-akash-chauhan", "Mr. Akash Chauhan", admin);
    service.addFaculty("fac-rahul-chauhan", "Mr. Rahul Chauhan", admin);
    jdbc.update(
        "UPDATE faculty_account_mappings SET status='AMBIGUOUS', "
            + "notes='Multiple faculty matches with surname Chauhan in CSE directory' "
            + "WHERE timetable_faculty_id IN ('fac-akash-chauhan', 'fac-rahul-chauhan')");

    byte[] pdfBytes;
    try (var doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
      var font =
          new org.apache.pdfbox.pdmodel.font.PDType1Font(
              org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA);
      var page =
          new org.apache.pdfbox.pdmodel.PDPage(
              org.apache.pdfbox.pdmodel.common.PDRectangle.A4);
      doc.addPage(page);
      try (var cs = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page)) {
        cs.beginText();
        cs.setFont(font, 10);
        cs.newLineAtOffset(40, 800);
        cs.showText("Course Name: B.Tech C.S.E  Semester: V  Section: ML1");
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
        cs.showText("MON");
        cs.endText();

        cs.beginText();
        cs.setFont(font, 9);
        cs.newLineAtOffset(130, 710);
        cs.showText("TCS 564");
        cs.endText();

        cs.beginText();
        cs.setFont(font, 9);
        cs.newLineAtOffset(40, 640);
        cs.showText("SUBJECT CODE SUBJECT NAME FACULTY NAME");
        cs.endText();
        cs.beginText();
        cs.setFont(font, 9);
        cs.newLineAtOffset(40, 626);
        cs.showText("TCS 564 NLP and CV Mr. Akash Chauhan");
        cs.endText();
      }
      var out = new java.io.ByteArrayOutputStream();
      doc.save(out);
      pdfBytes = out.toByteArray();
    }

    Integer usersBefore = jdbc.queryForObject("SELECT count(*) FROM users", Integer.class);
    var draft =
        service.upload(
            admin,
            "ml1.pdf",
            pdfBytes,
            "BTECH-CSE-ML1-AMBIGUOUS",
            LocalDate.of(2026, 7, 1),
            LocalDate.of(2026, 12, 31),
            List.of());
    String draftId = String.valueOf(draft.get("id"));
    @SuppressWarnings("unchecked")
    var beforeSessions = (List<ImportData.Session>) draft.get("sessions");
    assertThat(beforeSessions).hasSize(1);
    assertThat(beforeSessions.get(0).facultyIds()).isEmpty();

    var candidates = service.facultyResolutionCandidates("fac-akash-chauhan", admin);
    @SuppressWarnings("unchecked")
    var conflicting = (List<Map<String, Object>>) candidates.get("conflicting_faculty");
    assertThat(conflicting)
        .extracting(m -> m.get("id"))
        .contains("fac-rahul-chauhan");

    // Admin explicitly confirms distinct directory identity without creating users
    var resolved =
        service.resolveFacultyMapping(
            "fac-akash-chauhan", "UNMAPPED", null, "Confirmed distinct from Rahul Chauhan", admin);
    assertThat(resolved.get("mapping_status")).isEqualTo("UNMAPPED");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class))
        .isEqualTo(usersBefore);

    @SuppressWarnings("unchecked")
    var afterSessions = (List<ImportData.Session>) service.detail(draftId, admin).get("sessions");
    assertThat(afterSessions.get(0).facultyIds()).containsExactly("fac-akash-chauhan");
  }

  @Test
  void evidenceBasedVerificationSeparatesTimetableConfirmationFromInstitutionalVerification()
      throws Exception {
    service.addFaculty("fac-aashish-verified", "Dr. Aashish Garg", admin);
    service.addFaculty("fac-akash-chauhan", "Mr. Akash Chauhan", admin);
    jdbc.update(
        "UPDATE faculty_account_mappings SET status='AMBIGUOUS' WHERE timetable_faculty_id='fac-akash-chauhan'");

    byte[] pdfBytes;
    try (var doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
      var font =
          new org.apache.pdfbox.pdmodel.font.PDType1Font(
              org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA);
      var page =
          new org.apache.pdfbox.pdmodel.PDPage(
              org.apache.pdfbox.pdmodel.common.PDRectangle.A4);
      doc.addPage(page);
      try (var cs = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page)) {
        cs.beginText();
        cs.setFont(font, 10);
        cs.newLineAtOffset(40, 800);
        cs.showText("Course Name: B.Tech C.S.E  Semester: VI  Section: B2");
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
        cs.showText("MON");
        cs.endText();

        cs.beginText();
        cs.setFont(font, 9);
        cs.newLineAtOffset(130, 710);
        cs.showText("TCS 601");
        cs.endText();

        cs.beginText();
        cs.setFont(font, 9);
        cs.newLineAtOffset(40, 640);
        cs.showText("SUBJECT CODE SUBJECT NAME FACULTY NAME");
        cs.endText();
        cs.beginText();
        cs.setFont(font, 9);
        cs.newLineAtOffset(40, 626);
        cs.showText("TCS 601 Compiler Design Ms. New Teacher");
        cs.endText();
        cs.beginText();
        cs.setFont(font, 9);
        cs.newLineAtOffset(40, 612);
        cs.showText("TCS 602 Distributed Systems Dr. Aashish Garg");
        cs.endText();
      }
      var out = new java.io.ByteArrayOutputStream();
      doc.save(out);
      pdfBytes = out.toByteArray();
    }

    Integer usersBefore = jdbc.queryForObject("SELECT count(*) FROM users", Integer.class);
    service.upload(
        admin,
        "custom-sem-vi.pdf",
        pdfBytes,
        "BTECH-CSE-VI-EVIDENCE",
        LocalDate.of(2026, 7, 1),
        LocalDate.of(2026, 12, 31),
        List.of());

    // Never creates login accounts
    assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class))
        .isEqualTo(usersBefore);

    var teachers = service.teachers(admin);
    var newTeacher =
        teachers.stream()
            .filter(t -> "Ms. New Teacher".equals(t.get("name")))
            .findFirst()
            .orElseThrow();
    assertThat(newTeacher.get("verification_status")).isEqualTo("PENDING");
    assertThat(newTeacher.get("mapping_status")).isEqualTo("UNMAPPED");
    @SuppressWarnings("unchecked")
    var evidence = (List<String>) newTeacher.get("evidence_sources");
    assertThat(evidence).contains("custom-sem-vi.pdf");

    // Bulk confirm transitions unambiguous PENDING -> TIMETABLE_CONFIRMED (never VERIFIED)
    var bulk = service.bulkConfirmEvidence(List.of(), admin);
    assertThat(bulk.get("confirmed_count")).isEqualTo(1);
    var confirmed =
        service.teachers(admin).stream()
            .filter(t -> newTeacher.get("id").equals(t.get("id")))
            .findFirst()
            .orElseThrow();
    assertThat(confirmed.get("verification_status")).isEqualTo("TIMETABLE_CONFIRMED");
    assertThat(confirmed.get("mapping_status")).isEqualTo("UNMAPPED");
    assertThat(confirmed.get("evidence_confirmed_at")).isNotNull();
    assertThat(confirmed.get("verified_at")).isNull();

    // Institutional verification is an explicit separate step
    var verified =
        service.updateFaculty(
            String.valueOf(newTeacher.get("id")), "Ms. New Teacher", "VERIFIED", admin);
    assertThat(verified.get("verification_status")).isEqualTo("VERIFIED");
    assertThat(verified.get("verified_at")).isNotNull();
  }

  @Test
  void reviewAllowsCombinedMultiSectionAndAdjacentSessionsButRejectsDuplicatesAndClashes()
      throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('r-224','224','LT','Main',120)");
    service.addFaculty("fac-himanshu", "Mr. Himanshu Namdev", admin);
    service.addFaculty("fac-aashish", "Dr. Aashish Garg", admin);

    String draftId = draft("BTECH-CSE-REVIEW-VALIDATION", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31));

    // 1. Combined multi-section class (A1 + A2 in r-224 at 11:05-12:00) + adjacent slot (10:10-11:05) -> valid
    var a1Adjacent =
        new ImportData.Session(
            0, "10:10", "11:05", "r-224", "TCS 502", List.of("fac-aashish"), "A1", null, Map.of());
    var a1Combined =
        new ImportData.Session(
            0, "11:05", "12:00", "r-224", "TCS 504", List.of("fac-himanshu"), "A1", null, Map.of());
    var a2Combined =
        new ImportData.Session(
            0, "11:05", "12:00", "r-224", "TCS 504", List.of("fac-himanshu"), "A2", null, Map.of());

    var reviewed =
        service.review(
            draftId,
            new TimetableService.Review(
                0, List.of(a1Adjacent, a1Combined, a2Combined), List.of("r-224"), true),
            admin);
    assertThat(reviewed.get("status")).isEqualTo("REVIEWED");

    // 2. Duplicate session in the same section -> 422
    var dupA1 =
        new ImportData.Session(
            0, "11:05", "12:00", "r-224", "TCS 504", List.of("fac-himanshu"), "A1", null, Map.of());
    assertThatThrownBy(
            () ->
                service.review(
                    draftId,
                    new TimetableService.Review(1, List.of(a1Combined, dupA1), List.of("r-224"), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .satisfies(
            ex -> {
              var apiEx = (ApiException) ex;
              assertThat(apiEx.status()).isEqualTo(422);
              assertThat(apiEx.getMessage()).contains("Duplicate timetable session");
            });

    // 3. Genuine overlapping clash in the same room (different subject) -> 422
    var clashing =
        new ImportData.Session(
            0, "11:30", "12:25", "r-224", "TCS 503", List.of("fac-aashish"), "B1", null, Map.of());
    assertThatThrownBy(
            () ->
                service.review(
                    draftId,
                    new TimetableService.Review(
                        1, List.of(a1Combined, clashing), List.of("r-224"), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .satisfies(
            ex -> {
              var apiEx = (ApiException) ex;
              assertThat(apiEx.status()).isEqualTo(422);
              assertThat(apiEx.getMessage()).contains("Sessions overlap in one room");
            });

    // 4. Parallel electives in the same section (different subjects, rooms, teachers) -> valid
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('r-114','114','CLASSROOM','Main',60)");
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('r-115','115','CLASSROOM','Main',60)");
    var elec584 =
        new ImportData.Session(
            0, "12:00", "12:55", "r-114", "TCS 584", List.of("fac-himanshu"), "A1", null,
            Map.of("elective_group", "ELECTIVE"));
    var elec595 =
        new ImportData.Session(
            0, "12:00", "12:55", "r-115", "TCS 595", List.of("fac-aashish"), "A1", null,
            Map.of("elective_group", "ELECTIVE"));
    var elecReviewed =
        service.review(
            draftId,
            new TimetableService.Review(
                1, List.of(elec584, elec595), List.of("r-114", "r-115"), true),
            admin);
    assertThat(elecReviewed.get("status")).isEqualTo("REVIEWED");

    // 5. Ordinary overlapping classes in same section (non-elective) -> 422
    var ordinaryCore =
        new ImportData.Session(
            0, "12:00", "12:55", "r-115", "TCS 502", List.of("fac-aashish"), "A1", null, Map.of());
    assertThatThrownBy(
            () ->
                service.review(
                    draftId,
                    new TimetableService.Review(
                        2, List.of(elec584, ordinaryCore), List.of("r-114", "r-115"), true),
                    admin))
        .isInstanceOf(ApiException.class)
        .satisfies(
            ex -> {
              var apiEx = (ApiException) ex;
              assertThat(apiEx.status()).isEqualTo(422);
              assertThat(apiEx.getMessage()).contains("Section 'A1' is scheduled for overlapping classes");
            });
  }

  @Test
  void remapClearsStaleSlashFacultyClashOnExistingDraftWithoutAffectingManualAssignments()
      throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('r-302a','302-A','LAB','Main',40)");
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('r-002a','002-A','LAB','Main',40)");
    service.addFaculty("fac-tashi", "Ms. Tashi Negi", admin);
    service.addFaculty("fac-manika", "Ms. Manika Manwal", admin);
    service.addFaculty("fac-rachit-rawat", "Mr. Rachit Rawat", admin);

    String draftId =
        draft("BTECH-CSE-STALE-FACULTY", LocalDate.of(2026, 7, 1), LocalDate.of(2026, 12, 31));
    var sA1 =
        new ImportData.Session(
            "s-a1", 1, "14:10", "16:00", "r-302a", "PCS 502",
            List.of("fac-tashi", "fac-rachit-rawat"), "A1", null,
            Map.of("text", "PCS 502\n302-A (LAB)", "faculty_hint", "Ms. Tashi Negi / Mr. Rachit Rawat"));
    var sC1 =
        new ImportData.Session(
            "s-c1", 1, "14:10", "16:00", "r-002a", "PCS 502",
            List.of("fac-manika", "fac-rachit-rawat"), "C1", null,
            Map.of("text", "PCS 502\n002-A (LAB)", "faculty_hint", "Ms. Manika Manwal / Mr. Rachit Rawat"));

    jdbc.update(
        "UPDATE timetable_revisions SET sessions=?::jsonb WHERE id=?",
        json.writeValueAsString(List.of(sA1, sC1)),
        draftId);

    var remapped = service.remapRevision(draftId, admin);
    @SuppressWarnings("unchecked")
    var sessions = (List<ImportData.Session>) remapped.get("sessions");
    assertThat(sessions).hasSize(2);
    assertThat(sessions).allSatisfy(s -> assertThat(s.facultyIds()).isEmpty());
  }

  @Test
  void reviewAndPublishSupportUnresolvedFacultyWithExplicitAcknowledgementAndWarnTeacherLookup()
      throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('r-106','106','LT','Main',120)");
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity) VALUES ('r-302a','302-A','LAB','Main',40)");
    service.addFaculty("fac-aashish", "Dr. Aashish Garg", admin);
    service.addFaculty("fac-aayush", "Mr. Aayush Kumar", admin);

    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    String draftId = draft("BTECH-CSE-INCOMPLETE-FAC", from, until);

    var resolved =
        new ImportData.Session(
            "s-res", 0, "10:10", "11:05", "r-106", "TCS 502", List.of("fac-aashish"), "A1", null, Map.of());
    var unresolved =
        new ImportData.Session(
            "s-unres", 0, "14:10", "16:00", "r-302a", "CEC", List.of(), "A1", "G1",
            Map.of("faculty_hint", "Dr. Aashish Garg / Mr. Aayush Kumar"));

    var reviewed =
        service.review(
            draftId,
            new TimetableService.Review(0, List.of(resolved, unresolved), List.of("r-106", "r-302a"), true),
            admin);
    assertThat(reviewed.get("status")).isEqualTo("REVIEWED");
    @SuppressWarnings("unchecked")
    var issues = (List<ImportData.Issue>) reviewed.get("issues");
    assertThat(issues).hasSize(1);
    assertThat(issues.get(0).code()).isEqualTo("UNRESOLVED_FACULTY");
    @SuppressWarnings("unchecked")
    var reviewedSessions = (List<ImportData.Session>) reviewed.get("sessions");
    assertThat(reviewedSessions.get(1).source().get("faculty_hint"))
        .isEqualTo("Dr. Aashish Garg / Mr. Aayush Kumar");

    // Publishing without explicit incomplete-faculty acknowledgement is rejected (409)
    assertThatThrownBy(() -> service.publish(draftId, 1, admin))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409));

    // Publishing with explicit acknowledgement succeeds
    var published = service.publish(draftId, 1, true, admin);
    assertThat(published.get("status")).isEqualTo("PUBLISHED");

    // Teacher Lookup warns about incomplete coverage
    LocalDate monday = LocalDate.of(2026, 7, 13);
    var schedule = service.teacherSchedule("fac-aashish", monday, admin);
    assertThat(schedule.get("incomplete_faculty_coverage")).isEqualTo(true);
    assertThat(schedule.get("unassigned_hint_sessions")).isEqualTo(1);
    assertThat(String.valueOf(schedule.get("notice"))).contains("Incomplete timetable coverage");
  }

  @Test
  void periodPresetsReflectActivePublishedTimetableTimingsAndAvailability() throws Exception {
    jdbc.update("INSERT INTO rooms(id,code,kind,building,capacity,verified) VALUES ('r-preset-301','301-P','CLASSROOM','Main',60,true)");
    service.addFaculty("fac-p1", "Dr. P1 Faculty", admin);

    var from = LocalDate.of(2026, 7, 1);
    var until = LocalDate.of(2026, 12, 31);
    String draftId = draft("BTECH-CSE-PRESETS", from, until);

    // Multi-period lab spanning P1+P2 (08:00-09:50) + afternoon lab (14:10-16:00)
    var morningLab = new ImportData.Session("p12", 0, "08:00", "09:50", "r-preset-301", "PCS 501", List.of("fac-p1"), "A1", null, Map.of());
    var afternoonLab = new ImportData.Session("lab", 0, "14:10", "16:00", "r-preset-301", "PCS 502", List.of("fac-p1"), "A1", null, Map.of());

    service.review(draftId, new TimetableService.Review(0, List.of(morningLab, afternoonLab), List.of("r-preset-301"), true), admin);
    service.publish(draftId, 1, admin);

    LocalDate monday = LocalDate.of(2026, 7, 13);
    var presets = service.periodPresets(monday);
    assertThat(presets)
        .extracting(
            in.quickslot.availability.TimetableLookup.PeriodPreset::label,
            in.quickslot.availability.TimetableLookup.PeriodPreset::startTime,
            in.quickslot.availability.TimetableLookup.PeriodPreset::endTime)
        .containsExactly(
            tuple("P1", "08:00", "08:55"),
            tuple("P2", "08:55", "09:50"),
            tuple("P3", "10:10", "11:05"),
            tuple("P4", "11:05", "12:00"),
            tuple("P5", "12:00", "12:55"),
            tuple("P6", "12:55", "13:50"),
            tuple("P7", "14:10", "15:05"),
            tuple("P8", "15:05", "16:00"),
            tuple("P9", "16:00", "16:55"),
            tuple("P10", "16:55", "17:50"));

    // P1 (08:00-08:55), P2 (08:55-09:50), and custom overlap (09:00-09:30) are all OCCUPIED by 08:00-09:50
    mvc.perform(get("/api/availability?date=2026-07-13&start_time=08:00&end_time=08:55"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.period_presets.length()").value(10))
        .andExpect(jsonPath("$.period_presets[0].label").value("P1"))
        .andExpect(jsonPath("$.rooms[?(@.id=='r-preset-301')].state").value(org.hamcrest.Matchers.contains("OCCUPIED")));
    mvc.perform(get("/api/availability?date=2026-07-13&start_time=08:55&end_time=09:50"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.rooms[?(@.id=='r-preset-301')].state").value(org.hamcrest.Matchers.contains("OCCUPIED")));
    mvc.perform(get("/api/availability?date=2026-07-13&start_time=09:00&end_time=09:30"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.rooms[?(@.id=='r-preset-301')].state").value(org.hamcrest.Matchers.contains("OCCUPIED")));
    // P3 (10:10-11:05) after break is AVAILABLE
    mvc.perform(get("/api/availability?date=2026-07-13&start_time=10:10&end_time=11:05"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.rooms[?(@.id=='r-preset-301')].state").value(org.hamcrest.Matchers.contains("AVAILABLE")));
  }
}
