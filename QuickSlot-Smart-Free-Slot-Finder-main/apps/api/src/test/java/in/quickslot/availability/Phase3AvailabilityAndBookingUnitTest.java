package in.quickslot.availability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import in.quickslot.inventory.Room;
import in.quickslot.inventory.RoomRepository;
import in.quickslot.requests.RequestInput;
import in.quickslot.requests.RequestRepository;
import in.quickslot.requests.RequestService;
import in.quickslot.shared.ApiException;
import in.quickslot.shared.AuditService;
import in.quickslot.shared.AuthenticatedUser;
import in.quickslot.shared.WriteLock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class Phase3AvailabilityAndBookingUnitTest {

  private static Room room(boolean verified, Integer capacity, String building) {
    return new Room(
        "room-1",
        "CR 104",
        "CLASSROOM",
        building,
        capacity,
        "gehu-hill-dehradun",
        "CS",
        true,
        "CSE Timetable",
        "First floor",
        true,
        true,
        false,
        verified);
  }

  @SuppressWarnings("unchecked")
  private static AvailabilityService availabilityService(
      JdbcTemplate jdbc, TimetableLookup lookup) {
    ObjectProvider<TimetableLookup> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(lookup);
    return new AvailabilityService(jdbc, provider);
  }

  @SuppressWarnings("unchecked")
  private static void stubNoClosuresOrOccupancies(JdbcTemplate jdbc, Room room) {
    when(jdbc.query(anyString(), any(RowMapper.class), any(), any(), any())).thenReturn(List.of());
    when(jdbc.query(anyString(), any(RowMapper.class), eq(room.id())))
        .thenReturn(List.of(room.active()));
    when(jdbc.queryForList(
            "SELECT verified, capacity, building FROM rooms WHERE id=?", room.id()))
        .thenReturn(
            List.of(
                Map.of(
                    "verified", room.verified(),
                    "capacity", room.capacity() != null ? room.capacity() : 0,
                    "building", room.building() != null ? room.building() : "")));
  }

  @Test
  void publishedCoverageAndVerifiedRoomReturnsAvailable() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room verified = room(true, 60, "CS Block");
    stubNoClosuresOrOccupancies(jdbc, verified);
    LocalDate date = LocalDate.of(2026, 12, 23);
    when(lookup.busy(verified.id(), date)).thenReturn(List.of());
    when(lookup.covered(verified.id(), date)).thenReturn(true);

    AvailabilityService service = availabilityService(jdbc, lookup);
    assertThat(service.state(verified.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0)))
        .isEqualTo("AVAILABLE");
    assertThat(service.room(verified, date, LocalTime.of(10, 0), LocalTime.of(11, 0)).get("state"))
        .isEqualTo("AVAILABLE");
  }

  @Test
  void unpublishedOrExpiredCoverageReturnsUnknown() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room verified = room(true, 60, "CS Block");
    stubNoClosuresOrOccupancies(jdbc, verified);
    LocalDate date = LocalDate.of(2026, 12, 23);
    when(lookup.busy(verified.id(), date)).thenReturn(List.of());
    when(lookup.covered(verified.id(), date)).thenReturn(false);

    AvailabilityService service = availabilityService(jdbc, lookup);
    assertThat(service.state(verified.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0)))
        .isEqualTo("UNKNOWN");
    assertThat(service.room(verified, date, LocalTime.of(10, 0), LocalTime.of(11, 0)).get("state"))
        .isEqualTo("UNKNOWN");
  }

  @Test
  void physicallyUnverifiedRoomReturnsUnknownEvenWhenTimetableCovered() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room unverified = room(false, 60, "CS Block");
    stubNoClosuresOrOccupancies(jdbc, unverified);
    LocalDate date = LocalDate.of(2026, 12, 23);
    when(lookup.busy(unverified.id(), date)).thenReturn(List.of());
    when(lookup.covered(unverified.id(), date)).thenReturn(true);

    AvailabilityService service = availabilityService(jdbc, lookup);
    assertThat(service.state(unverified.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0)))
        .isEqualTo("UNKNOWN");
    Map<String, ?> view =
        service.room(unverified, date, LocalTime.of(10, 0), LocalTime.of(11, 0));
    assertThat(view.get("state")).isEqualTo("UNKNOWN");
    assertThat(view.get("reason").toString()).contains("physical details and capacity");
  }

  @Test
  void missingCapacityRoomReturnsUnknownAndIsRejectedAtSubmission() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room noCapacity = room(true, null, "CS Block");
    stubNoClosuresOrOccupancies(jdbc, noCapacity);
    LocalDate date = LocalDate.of(2026, 12, 23);
    when(lookup.busy(noCapacity.id(), date)).thenReturn(List.of());
    when(lookup.covered(noCapacity.id(), date)).thenReturn(true);

    AvailabilityService availability = availabilityService(jdbc, lookup);
    assertThat(availability.state(noCapacity.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0)))
        .isEqualTo("UNKNOWN");

    RoomRepository rooms = mock(RoomRepository.class);
    when(rooms.get(noCapacity.id())).thenReturn(noCapacity);
    RequestService requests =
        new RequestService(
            jdbc,
            mock(RequestRepository.class),
            rooms,
            availability,
            mock(AuditService.class),
            mock(WriteLock.class),
            new ObjectMapper());

    AuthenticatedUser faculty =
        new AuthenticatedUser(
            "fac-1",
            "Faculty",
            "fac@gehu.ac.in",
            "FACULTY",
            Set.of("FACULTY"),
            "gehu-hill-dehradun",
            "CS");
    RequestInput input =
        new RequestInput(
            noCapacity.id(),
            LocalDate.now().plusDays(2),
            LocalTime.of(10, 0),
            LocalTime.of(11, 0),
            "Department Seminar",
            30,
            null,
            null,
            null);

    assertThatThrownBy(() -> requests.submit(faculty, input, null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(422));

    Room unverified = room(false, 60, "CS Block");
    when(rooms.get(unverified.id())).thenReturn(unverified);
    assertThatThrownBy(() -> requests.submit(faculty, input, null))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(422));
  }

  @Test
  @SuppressWarnings("unchecked")
  void activeClosureAndOccupiedConflictOverrideAvailable() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room verified = room(true, 60, "CS Block");
    LocalDate date = LocalDate.of(2026, 12, 23);
    when(lookup.covered(verified.id(), date)).thenReturn(true);
    when(lookup.busy(verified.id(), date))
        .thenReturn(List.of(new BusyInterval("10:00", "11:00", "CLASS")));
    when(jdbc.query(anyString(), any(RowMapper.class), any(), any(), any())).thenReturn(List.of());
    when(jdbc.query(anyString(), any(RowMapper.class), eq(verified.id())))
        .thenReturn(List.of(true));

    AvailabilityService service = availabilityService(jdbc, lookup);
    assertThat(service.state(verified.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0)))
        .isEqualTo("OCCUPIED");

    when(jdbc.query(anyString(), any(RowMapper.class), eq(verified.id()), any(), any()))
        .thenReturn(List.of("Maintenance work"));
    assertThat(service.state(verified.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0)))
        .isEqualTo("CLOSED");
  }
}
