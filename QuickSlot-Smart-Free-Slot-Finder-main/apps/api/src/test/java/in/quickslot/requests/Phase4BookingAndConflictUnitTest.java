package in.quickslot.requests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import in.quickslot.availability.AvailabilityService;
import in.quickslot.availability.BusyInterval;
import in.quickslot.availability.TimetableLookup;
import in.quickslot.inventory.Room;
import in.quickslot.inventory.RoomRepository;
import in.quickslot.shared.ApiException;
import in.quickslot.shared.AuditService;
import in.quickslot.shared.AuthenticatedUser;
import in.quickslot.shared.WriteLock;
import in.quickslot.timetables.ImportData.Session;
import in.quickslot.timetables.TimetableService;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class Phase4BookingAndConflictUnitTest {

  private static Room verifiedRoom(String id, String code, String dept) {
    return new Room(
        id,
        code,
        "CLASSROOM",
        "CS Block",
        60,
        "gehu-hill-dehradun",
        dept,
        true,
        "CSE Timetable",
        "First floor",
        true,
        true,
        false,
        true);
  }

  private static AuthenticatedUser facultyUser(String id, String dept) {
    return new AuthenticatedUser(
        id, "Dr. Faculty", id + "@gehu.ac.in", "FACULTY", Set.of("FACULTY"), "gehu-hill-dehradun", dept);
  }

  private static AuthenticatedUser coordinatorUser(String id, String dept) {
    return new AuthenticatedUser(
        id, "Coordinator", id + "@gehu.ac.in", "COORDINATOR", Set.of("COORDINATOR"), "gehu-hill-dehradun", dept);
  }

  private static AuthenticatedUser hodUser(String id, String dept) {
    return new AuthenticatedUser(
        id, "HOD", id + "@gehu.ac.in", "HOD", Set.of("HOD"), "gehu-hill-dehradun", dept);
  }

  @SuppressWarnings("unchecked")
  private static AvailabilityService availabilityService(JdbcTemplate jdbc, TimetableLookup lookup) {
    ObjectProvider<TimetableLookup> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(lookup);
    return new AvailabilityService(jdbc, provider);
  }

  @SuppressWarnings("unchecked")
  private static void stubRoomAvailable(JdbcTemplate jdbc, Room room, TimetableLookup lookup, LocalDate date) {
    when(jdbc.query(anyString(), any(RowMapper.class), any(), any(), any())).thenReturn(List.of());
    when(jdbc.query(anyString(), any(RowMapper.class), eq(room.id()))).thenReturn(List.of(true));
    when(jdbc.queryForList("SELECT verified, capacity, building FROM rooms WHERE id=?", room.id()))
        .thenReturn(List.of(Map.of("verified", true, "capacity", 60, "building", "CS Block")));
    when(lookup.covered(room.id(), date)).thenReturn(true);
  }

  @Test
  void sameRoomOverlappingBookingIsBlockedAtSubmitAndApprove() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room room = verifiedRoom("room-101", "CR 101", "CS");
    LocalDate date = LocalDate.now().plusDays(2);

    stubRoomAvailable(jdbc, room, lookup, date);
    when(lookup.busy(room.id(), date))
        .thenReturn(List.of(new BusyInterval("10:00", "12:00", "BOOKING")));

    AvailabilityService availability = availabilityService(jdbc, lookup);
    RoomRepository rooms = mock(RoomRepository.class);
    when(rooms.get(room.id())).thenReturn(room);
    RequestRepository repo = mock(RequestRepository.class);
    RequestService service =
        new RequestService(
            jdbc, repo, rooms, availability, mock(AuditService.class), mock(WriteLock.class), new ObjectMapper().findAndRegisterModules());

    RequestInput overlapping =
        new RequestInput(
            room.id(), date, LocalTime.of(11, 0), LocalTime.of(13, 0), "Overlap Test", 30, null, null, null);

    assertThatThrownBy(() -> service.submit(facultyUser("fac-1", "CS"), overlapping, null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409));

    BookingRequest pending =
        new BookingRequest(
            "req-1",
            "fac-1",
            room.id(),
            date,
            LocalTime.of(11, 0),
            LocalTime.of(13, 0),
            "Overlap Test",
            30,
            "PENDING",
            "",
            "",
            null);
    when(repo.get("req-1", true)).thenReturn(pending);
    when(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM allocations WHERE user_id=? AND room_id=?)",
            Boolean.class,
            "coord-1",
            room.id()))
        .thenReturn(true);

    assertThatThrownBy(() -> service.decide(coordinatorUser("coord-1", "CS"), "req-1", "approve", "ok", null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409));
  }

  @Test
  void adjacentNonOverlappingBookingsAreAllowed() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room room = verifiedRoom("room-101", "CR 101", "CS");
    LocalDate date = LocalDate.now().plusDays(2);

    stubRoomAvailable(jdbc, room, lookup, date);
    when(lookup.busy(room.id(), date))
        .thenReturn(List.of(new BusyInterval("10:00", "11:00", "BOOKING")));

    AvailabilityService availability = availabilityService(jdbc, lookup);
    assertThat(availability.state(room.id(), date, LocalTime.of(11, 0), LocalTime.of(12, 0)))
        .isEqualTo("AVAILABLE");
    assertThat(availability.state(room.id(), date, LocalTime.of(9, 0), LocalTime.of(10, 0)))
        .isEqualTo("AVAILABLE");
  }

  @Test
  void timetableSectionGroupAndCohortConflictsBehaveCorrectly() {
    Session wholeNull = new Session("s1", 0, "10:00", "11:00", "r1", "CS301", List.of("F1"), "A", null, Map.of());
    Session wholeAll = new Session("s2", 0, "10:00", "11:00", "r2", "CS302", List.of("F2"), "A", "ALL", Map.of());
    Session g1 = new Session("s3", 0, "10:00", "11:00", "r3", "CS303", List.of("F3"), "A", "G1", Map.of());
    Session g2 = new Session("s4", 0, "10:00", "11:00", "r4", "CS304", List.of("F4"), "A", "G2", Map.of());
    Session otherSection = new Session("s5", 0, "10:00", "11:00", "r5", "CS305", List.of("F5"), "B", "G1", Map.of());

    // Whole-section conflicts with subgroup in same section
    assertThat(TimetableService.isSectionConflict(wholeNull, g1)).isTrue();
    assertThat(TimetableService.isSectionConflict(wholeAll, g1)).isTrue();
    // G1 and G2 allowed simultaneously
    assertThat(TimetableService.isSectionConflict(g1, g2)).isFalse();
    // Different sections do not conflict
    assertThat(TimetableService.isSectionConflict(g1, otherSection)).isFalse();
    // Cohort matching via scope_key prevents false conflicts across semesters/departments
    assertThat(TimetableService.isSameCohort("B.Tech-CSE-III", "B.Tech-CSE-V")).isFalse();
    assertThat(TimetableService.isSameCohort("CSE-III", "MECH-III")).isFalse();
    assertThat(TimetableService.isSameCohort("B.Tech-CSE-III", "b.tech-cse-iii")).isTrue();
  }

  @Test
  void facultyDoubleBookingBlockedForMappedFacultyAndApprovedBookingsButUnknownNotTreatedAsVerified() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room room = verifiedRoom("room-101", "CR 101", "CS");
    LocalDate date = LocalDate.now().plusDays(2);

    stubRoomAvailable(jdbc, room, lookup, date);
    when(lookup.busy(room.id(), date)).thenReturn(List.of());

    AvailabilityService availability = availabilityService(jdbc, lookup);
    RoomRepository rooms = mock(RoomRepository.class);
    when(rooms.get(room.id())).thenReturn(room);
    RequestRepository repo = mock(RequestRepository.class);
    RequestService service =
        new RequestService(
            jdbc, repo, rooms, availability, mock(AuditService.class), mock(WriteLock.class), new ObjectMapper().findAndRegisterModules());

    AuthenticatedUser mappedFaculty = facultyUser("fac-mapped", "CS");
    when(jdbc.queryForList(
            "SELECT timetable_faculty_id FROM faculty_account_mappings WHERE user_id=? AND status='MAPPED'",
            String.class,
            "fac-mapped"))
        .thenReturn(List.of("tf-1"));
    when(lookup.isFacultyBusy("tf-1", date, LocalTime.of(10, 0), LocalTime.of(11, 0)))
        .thenReturn(true);

    RequestInput input =
        new RequestInput(
            room.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0), "Extra Class", 30, null, null, null);

    // Mapped faculty with overlapping class is blocked
    assertThatThrownBy(() -> service.submit(mappedFaculty, input, null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409))
        .hasMessageContaining("scheduled for a class");

    // Requester with overlapping approved booking is blocked
    AuthenticatedUser otherFac = facultyUser("fac-other", "CS");
    when(jdbc.queryForList(
            "SELECT id FROM booking_requests WHERE requester_id=? AND status='APPROVED' "
                + "AND date=? AND start_time < ? AND end_time > ? LIMIT 1",
            String.class,
            "fac-other",
            date,
            LocalTime.of(11, 0),
            LocalTime.of(10, 0)))
        .thenReturn(List.of("existing-approved-id"));

    assertThatThrownBy(() -> service.submit(otherFac, input, null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409))
        .hasMessageContaining("approved booking");

    // Unmapped/ambiguous faculty is NOT matched by MAPPED query
    AuthenticatedUser unmappedFac = facultyUser("fac-unmapped", "CS");
    when(jdbc.queryForList(
            "SELECT timetable_faculty_id FROM faculty_account_mappings WHERE user_id=? AND status='MAPPED'",
            String.class,
            "fac-unmapped"))
        .thenReturn(List.of());
    when(jdbc.queryForList(
            "SELECT id FROM booking_requests WHERE requester_id=? AND status='APPROVED' "
                + "AND date=? AND start_time < ? AND end_time > ? LIMIT 1",
            String.class,
            "fac-unmapped",
            date,
            LocalTime.of(11, 0),
            LocalTime.of(10, 0)))
        .thenReturn(List.of());
    when(jdbc.query(
            "SELECT * FROM users WHERE active AND campus_id=? AND id<>?",
            in.quickslot.identity.AuthService::user,
            "gehu-hill-dehradun",
            "fac-unmapped"))
        .thenReturn(List.of());
    // Reaches reviewer check (no reviewers stubbed -> 409 "No reviewer is assigned"), proving it did not silently match unmapped faculty
    assertThatThrownBy(() -> service.submit(unmappedFac, input, null))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("No reviewer is assigned");
  }

  @Test
  void coordinatorHodAuthorizationAndInvalidTransitionsEnforced() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room room = verifiedRoom("room-101", "CR 101", "CS");
    LocalDate date = LocalDate.now().plusDays(2);

    stubRoomAvailable(jdbc, room, lookup, date);
    AvailabilityService availability = availabilityService(jdbc, lookup);
    RoomRepository rooms = mock(RoomRepository.class);
    when(rooms.get(room.id())).thenReturn(room);
    RequestRepository repo = mock(RequestRepository.class);
    RequestService service =
        new RequestService(
            jdbc, repo, rooms, availability, mock(AuditService.class), mock(WriteLock.class), new ObjectMapper().findAndRegisterModules());

    BookingRequest pending =
        new BookingRequest(
            "req-p", "fac-1", room.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0), "Class", 30, "PENDING", "", "", null);
    BookingRequest forwarded =
        new BookingRequest(
            "req-f", "fac-1", room.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0), "Class", 30, "FORWARDED", "", "", null);
    BookingRequest approved =
        new BookingRequest(
            "req-a", "fac-1", room.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0), "Class", 30, "APPROVED", "", "", null);
    BookingRequest rejected =
        new BookingRequest(
            "req-r", "fac-1", room.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0), "Class", 30, "REJECTED", "", "", null);

    when(repo.get("req-p", true)).thenReturn(pending);
    when(repo.get("req-f", true)).thenReturn(forwarded);
    when(repo.get("req-a", true)).thenReturn(approved);
    when(repo.get("req-r", true)).thenReturn(rejected);

    AuthenticatedUser coordAllocated = coordinatorUser("coord-1", "CS");
    AuthenticatedUser coordOther = coordinatorUser("coord-2", "CS");
    AuthenticatedUser hodCs = hodUser("hod-cs", "CS");
    AuthenticatedUser hodMech = hodUser("hod-mech", "MECH");

    when(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM allocations WHERE user_id=? AND room_id=?)",
            Boolean.class,
            "coord-1",
            room.id()))
        .thenReturn(true);
    when(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM allocations WHERE user_id=? AND room_id=?)",
            Boolean.class,
            "coord-2",
            room.id()))
        .thenReturn(false);

    // Unallocated coordinator cannot approve pending request
    assertThatThrownBy(() -> service.decide(coordOther, "req-p", "approve", "ok", null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));

    // Unallocated HOD cannot approve unforwarded pending request
    assertThatThrownBy(() -> service.decide(hodCs, "req-p", "approve", "ok", null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));

    // Wrong-department HOD cannot approve forwarded request
    assertThatThrownBy(() -> service.decide(hodMech, "req-f", "approve", "ok", null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));

    // Coordinator cannot approve forwarded request
    assertThatThrownBy(() -> service.decide(coordAllocated, "req-f", "approve", "ok", null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));

    // Invalid state transitions
    assertThatThrownBy(() -> service.decide(coordAllocated, "req-a", "approve", "dup", null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409));
    assertThatThrownBy(() -> service.decide(coordAllocated, "req-r", "approve", "after reject", null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409));
    assertThatThrownBy(() -> service.decide(facultyUser("fac-1", "CS"), "req-a", "withdraw", "", null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409));
    assertThatThrownBy(() -> service.decide(coordAllocated, "req-p", "cancel", "not approved", null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409));
  }

  @Test
  void dbExclusionConstraintViolationMapsToConflict() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room room = verifiedRoom("room-101", "CR 101", "CS");
    LocalDate date = LocalDate.now().plusDays(2);

    stubRoomAvailable(jdbc, room, lookup, date);
    when(lookup.busy(room.id(), date)).thenReturn(List.of());
    AvailabilityService availability = availabilityService(jdbc, lookup);
    RoomRepository rooms = mock(RoomRepository.class);
    when(rooms.get(room.id())).thenReturn(room);
    RequestRepository repo = mock(RequestRepository.class);
    RequestService service =
        new RequestService(
            jdbc, repo, rooms, availability, mock(AuditService.class), mock(WriteLock.class), new ObjectMapper().findAndRegisterModules());

    BookingRequest pending =
        new BookingRequest(
            "req-p", "fac-1", room.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0), "Class", 30, "PENDING", "", "", null);
    when(repo.get("req-p", true)).thenReturn(pending);
    when(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM allocations WHERE user_id=? AND room_id=?)",
            Boolean.class,
            "coord-1",
            room.id()))
        .thenReturn(true);
    when(jdbc.update(
            eq("INSERT INTO occupancies(id,room_id,starts_at,ends_at,kind,source_id) VALUES (?,?,?,?,?,?)"),
            any(),
            eq(room.id()),
            any(),
            any(),
            eq("BOOKING"),
            eq("req-p")))
        .thenThrow(new DataIntegrityViolationException("no_overlapping_occupancies"));

    assertThatThrownBy(() -> service.decide(coordinatorUser("coord-1", "CS"), "req-p", "approve", "ok", null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409));
  }
}
