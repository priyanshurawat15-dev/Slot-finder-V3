package in.quickslot.requests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import in.quickslot.availability.AvailabilityService;
import in.quickslot.availability.TimetableLookup;
import in.quickslot.inventory.Room;
import in.quickslot.inventory.RoomRepository;
import in.quickslot.shared.ApiErrors;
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
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class Phase5ReliabilityAndErrorsUnitTest {

  private static Room verifiedRoom() {
    return new Room(
        "room-101",
        "CR 101",
        "CLASSROOM",
        "CS Block",
        60,
        "gehu-hill-dehradun",
        "CS",
        true,
        "CSE Timetable",
        "First floor",
        true,
        true,
        false,
        true);
  }

  private static AuthenticatedUser faculty() {
    return new AuthenticatedUser(
        "fac-1", "Dr. Faculty", "fac@gehu.ac.in", "FACULTY", Set.of("FACULTY"), "gehu-hill-dehradun", "CS");
  }

  private static AuthenticatedUser coordinator() {
    return new AuthenticatedUser(
        "coord-1", "Coordinator", "coord@gehu.ac.in", "COORDINATOR", Set.of("COORDINATOR"), "gehu-hill-dehradun", "CS");
  }

  @SuppressWarnings("unchecked")
  private static RequestService service(
      JdbcTemplate jdbc, RequestRepository repo, Room room, TimetableLookup lookup) {
    ObjectProvider<TimetableLookup> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(lookup);
    AvailabilityService availability = new AvailabilityService(jdbc, provider);
    RoomRepository rooms = mock(RoomRepository.class);
    when(rooms.get(room.id())).thenReturn(room);
    return new RequestService(
        jdbc, repo, rooms, availability, mock(AuditService.class), mock(WriteLock.class), new ObjectMapper().findAndRegisterModules());
  }

  @SuppressWarnings("unchecked")
  private static void stubAvailable(JdbcTemplate jdbc, Room room, TimetableLookup lookup, LocalDate date) {
    when(jdbc.query(anyString(), any(RowMapper.class), any(), any(), any())).thenReturn(List.of());
    when(jdbc.query(anyString(), any(RowMapper.class), eq(room.id()))).thenReturn(List.of(true));
    when(jdbc.queryForList("SELECT verified, capacity, building FROM rooms WHERE id=?", room.id()))
        .thenReturn(List.of(Map.of("verified", true, "capacity", 60, "building", "CS Block")));
    when(lookup.covered(room.id(), date)).thenReturn(true);
    when(lookup.busy(room.id(), date)).thenReturn(List.of());
  }

  @Test
  void blankAndOversizedIdempotencyKeysAreRejectedWith422() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room room = verifiedRoom();
    LocalDate date = LocalDate.now().plusDays(2);
    stubAvailable(jdbc, room, lookup, date);

    RequestRepository repo = mock(RequestRepository.class);
    RequestService svc = service(jdbc, repo, room, lookup);
    RequestInput input =
        new RequestInput(room.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0), "Class", 30, null, null, null);

    assertThatThrownBy(() -> svc.submit(faculty(), input, ""))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(422))
        .hasMessage("Invalid idempotency key.");

    assertThatThrownBy(() -> svc.submit(faculty(), input, "   "))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(422));

    assertThatThrownBy(() -> svc.submit(faculty(), input, "k".repeat(141)))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(422));
  }

  @Test
  void idempotencyKeyMismatchThrows409AndFailedDecisionLeavesNoAuditOrNotification() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    TimetableLookup lookup = mock(TimetableLookup.class);
    Room room = verifiedRoom();
    LocalDate date = LocalDate.now().plusDays(2);
    stubAvailable(jdbc, room, lookup, date);

    BookingRequest pending =
        new BookingRequest(
            "req-1", "fac-1", room.id(), date, LocalTime.of(10, 0), LocalTime.of(11, 0), "Class", 30, "PENDING", "", "", null);
    RequestRepository repo = mock(RequestRepository.class);
    when(repo.get("req-1", true)).thenReturn(pending);
    when(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM allocations WHERE user_id=? AND room_id=?)",
            Boolean.class,
            "coord-1",
            room.id()))
        .thenReturn(true);
    when(jdbc.queryForList(
            "SELECT * FROM idempotency_records WHERE user_id=? AND key=?",
            "coord-1",
            "decision:k1"))
        .thenReturn(List.of(Map.of("payload_hash", "different-hash", "request_id", "req-1")));

    ObjectProvider<TimetableLookup> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(lookup);
    AvailabilityService availability = new AvailabilityService(jdbc, provider);
    RoomRepository rooms = mock(RoomRepository.class);
    when(rooms.get(room.id())).thenReturn(room);
    AuditService audit = mock(AuditService.class);
    RequestService svc =
        new RequestService(
            jdbc, repo, rooms, availability, audit, mock(WriteLock.class), new ObjectMapper().findAndRegisterModules());

    assertThatThrownBy(() -> svc.decide(coordinator(), "req-1", "approve", "ok", "k1"))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409))
        .hasMessage("Idempotency key was used for different input.");

    verify(audit, never()).record(any(), anyString(), anyString(), any());
    verify(jdbc, never()).update(
        eq("INSERT INTO notifications(id,user_id,request_id,message) VALUES (?,?,?,?)"),
        any(),
        any(),
        any(),
        any());
  }

  @Test
  void apiErrorsMalformedDoesNotLeakInternalExceptionDetails() {
    ApiErrors errors = new ApiErrors();
    var ex =
        new HttpMessageNotReadableException(
            "JSON parse error: Cannot deserialize value of type `java.time.LocalTime` from String \"bad\"",
            mock(HttpInputMessage.class));

    var response = errors.malformed(ex);
    assertThat(response.getStatusCode().value()).isEqualTo(400);
    @SuppressWarnings("unchecked")
    Map<String, Object> body = (Map<String, Object>) response.getBody();
    assertThat(body).isNotNull();
    assertThat(body.get("detail").toString())
        .doesNotContain("java.time.LocalTime")
        .doesNotContain("Cannot deserialize")
        .contains("Invalid request format");
  }
}
