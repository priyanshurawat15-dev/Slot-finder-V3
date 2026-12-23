package in.quickslot.requests;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import in.quickslot.availability.AvailabilityService;
import in.quickslot.identity.AuthService;
import in.quickslot.inventory.Room;
import in.quickslot.inventory.RoomRepository;
import in.quickslot.shared.*;
import java.time.*;
import java.util.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RequestService {
  private final JdbcTemplate jdbc;
  private final RequestRepository requests;
  private final RoomRepository rooms;
  private final AvailabilityService availability;
  private final AuditService audit;
  private final WriteLock lock;
  private final ObjectMapper json;

  public RequestService(
      JdbcTemplate jdbc,
      RequestRepository requests,
      RoomRepository rooms,
      AvailabilityService availability,
      AuditService audit,
      WriteLock lock,
      ObjectMapper json) {
    this.jdbc = jdbc;
    this.requests = requests;
    this.rooms = rooms;
    this.availability = availability;
    this.audit = audit;
    this.lock = lock;
    this.json = json;
  }

  public boolean isAllocated(AuthenticatedUser user, Room room) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM allocations WHERE user_id=? AND room_id=?)",
            Boolean.class,
            user.id(),
            room.id()));
  }

  public boolean isHodForDepartment(AuthenticatedUser user, String department) {
    if (department == null) return false;
    Boolean exists =
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM department_hods WHERE user_id=? AND department=? AND campus_id=? AND active=true)",
            Boolean.class,
            user.id(),
            department,
            user.campusId());
    if (Boolean.TRUE.equals(exists)) return true;
    return user.hasRole("HOD") && department.equalsIgnoreCase(user.department());
  }

  public boolean canDecide(AuthenticatedUser user, Room room) {
    if (!user.campusId().equals(room.campusId())) return false;
    if (user.hasRole("HOD")) return isHodForDepartment(user, room.department());
    if (user.hasRole("COORDINATOR") || user.hasRole("ADMIN")) {
      return isAllocated(user, room);
    }
    return false;
  }

  public List<Map<String, ?>> list(AuthenticatedUser user) {
    return requests.all().stream()
        .filter(
            item ->
                item.requesterId().equals(user.id())
                    || canDecide(user, rooms.get(item.roomId()))
                    || (user.hasRole("ADMIN")
                        && user.campusId().equals(rooms.get(item.roomId()).campusId())))
        .map(this::view)
        .toList();
  }

  public Map<String, ?> get(AuthenticatedUser user, String id) {
    BookingRequest item = requests.get(id, false);
    Room room = rooms.get(item.roomId());
    if (!item.requesterId().equals(user.id())
        && !canDecide(user, room)
        && !(user.hasRole("ADMIN") && user.campusId().equals(room.campusId()))) {
      throw new ApiException(403, "You do not have permission to view this request.");
    }
    return view(item);
  }

  public Map<String, ?> view(BookingRequest item) {
    var output = new LinkedHashMap<String, Object>();
    output.put("id", item.id());
    output.put("requester_id", item.requesterId());
    output.put(
        "requester_name",
        jdbc.queryForObject(
            "SELECT full_name FROM users WHERE id=?", String.class, item.requesterId()));
    output.put("room_id", item.roomId());
    output.put("room_code", rooms.get(item.roomId()).code());
    output.put("date", item.date());
    output.put("start_time", item.startTime());
    output.put("end_time", item.endTime());
    output.put("purpose", item.purpose());
    output.put("attendance", item.attendance());
    output.put("status", item.status());
    output.put("participant_group", item.participantGroup() != null ? item.participantGroup() : "");
    output.put("required_equipment", item.requiredEquipment() != null ? item.requiredEquipment() : "");
    output.put("club_id", item.clubId() != null ? item.clubId() : "");
    String clubName = "";
    if (item.clubId() != null && !item.clubId().isBlank()) {
      var names = jdbc.queryForList("SELECT name FROM clubs WHERE id=?", String.class, item.clubId());
      if (!names.isEmpty()) clubName = names.get(0);
    }
    output.put("club_name", clubName);
    output.put(
        "history",
        jdbc.query(
            "SELECT d.action,d.reason,d.created_at,u.full_name FROM decisions d JOIN users u ON"
                + " u.id=d.actor_id WHERE request_id=? ORDER BY d.created_at,d.id",
            (row, index) ->
                Map.of(
                    "action",
                    row.getString("action"),
                    "reason",
                    row.getString("reason"),
                    "created_at",
                    row.getObject("created_at", OffsetDateTime.class),
                    "actor_name",
                    row.getString("full_name")),
            item.id()));
    return output;
  }

  private List<AuthenticatedUser> reviewers(Room room, String except) {
    var allocated = jdbc
        .query(
            "SELECT * FROM users WHERE active AND campus_id=? AND id<>?",
            AuthService::user,
            room.campusId(),
            except)
        .stream()
        .filter(user -> isAllocated(user, room))
        .toList();
    if (!allocated.isEmpty()) return allocated;

    var deptHods = jdbc.query(
        "SELECT u.* FROM users u JOIN department_hods dh ON dh.user_id = u.id "
            + "WHERE u.active AND dh.active AND dh.campus_id=? AND dh.department=? AND u.id<>?",
        AuthService::user,
        room.campusId(),
        room.department(),
        except);
    if (!deptHods.isEmpty()) return deptHods;

    return jdbc.query(
        "SELECT * FROM users WHERE active AND campus_id=? AND role='HOD' AND department=? AND id<>?",
        AuthService::user,
        room.campusId(),
        room.department(),
        except);
  }

  private String fingerprint(Object value) {
    try {
      return AuthService.hash(json.writeValueAsString(value));
    } catch (JsonProcessingException error) {
      throw new IllegalArgumentException(error);
    }
  }

  private static String scopedIdempotencyKey(String prefix, String rawKey) {
    if (rawKey == null) return null;
    if (rawKey.isBlank() || rawKey.length() > 140) {
      throw new ApiException(422, "Invalid idempotency key.");
    }
    return prefix + rawKey;
  }

  private Optional<String> repeated(AuthenticatedUser user, String key, String fingerprint) {
    if (key == null) return Optional.empty();
    if (key.length() > 150 || key.isBlank())
      throw new ApiException(422, "Invalid idempotency key.");
    var entries =
        jdbc.queryForList(
            "SELECT * FROM idempotency_records WHERE user_id=? AND key=?", user.id(), key);
    if (entries.isEmpty()) return Optional.empty();
    var entry = entries.get(0);
    if (!entry.get("payload_hash").equals(fingerprint))
      throw new ApiException(409, "Idempotency key was used for different input.");
    return Optional.of(entry.get("request_id").toString());
  }

  private void remember(AuthenticatedUser user, String key, String fingerprint, String id) {
    if (key != null)
      jdbc.update(
          "INSERT INTO idempotency_records(user_id,key,payload_hash,request_id) VALUES (?,?,?,?)",
          user.id(),
          key,
          fingerprint,
          id);
  }

  private void event(AuthenticatedUser user, String id, String action, String reason) {
    jdbc.update(
        "INSERT INTO decisions(id,request_id,actor_id,action,reason) VALUES (?,?,?,?,?)",
        UUID.randomUUID().toString(),
        id,
        user.id(),
        action,
        reason);
    audit.record(user, "REQUEST_" + action, id, Map.of("reason", reason));
  }

  private void notify(String userId, String requestId, String message) {
    jdbc.update(
        "INSERT INTO notifications(id,user_id,request_id,message) VALUES (?,?,?,?)",
        UUID.randomUUID().toString(),
        userId,
        requestId,
        message);
  }

  private void ensureNoRequesterConflict(
      String requesterId,
      LocalDate date,
      LocalTime startTime,
      LocalTime endTime,
      String excludeRequestId) {
    var overlappingApproved =
        excludeRequestId == null
            ? jdbc.queryForList(
                "SELECT id FROM booking_requests WHERE requester_id=? AND status='APPROVED' "
                    + "AND date=? AND start_time < ? AND end_time > ? LIMIT 1",
                String.class,
                requesterId,
                date,
                endTime,
                startTime)
            : jdbc.queryForList(
                "SELECT id FROM booking_requests WHERE requester_id=? AND status='APPROVED' "
                    + "AND date=? AND start_time < ? AND end_time > ? AND id<>? LIMIT 1",
                String.class,
                requesterId,
                date,
                endTime,
                startTime,
                excludeRequestId);
    if (!overlappingApproved.isEmpty()) {
      throw new ApiException(
          409, "Requester already has an approved booking during this time window.");
    }
    var mappedFacultyIds =
        jdbc.queryForList(
            "SELECT timetable_faculty_id FROM faculty_account_mappings WHERE user_id=? AND status='MAPPED'",
            String.class,
            requesterId);
    for (String facId : mappedFacultyIds) {
      if (availability.isFacultyBusy(facId, date, startTime, endTime)) {
        throw new ApiException(
            409, "Faculty member is already scheduled for a class during this time window.");
      }
    }
  }

  @Transactional
  public Map<String, ?> submit(AuthenticatedUser user, RequestInput input, String rawKey) {
    if (user.roles().contains("STUDENT") && user.roles().size() == 1)
      throw new ApiException(403, "Students are not permitted to submit room booking requests.");
    boolean hasBookingRole = user.roles().stream()
        .anyMatch(r -> Set.of("FACULTY", "CLUB_HEAD", "COORDINATOR", "HOD", "ADMIN").contains(r));
    if (!hasBookingRole)
      throw new ApiException(403, "Only faculty, club heads, coordinators, and HODs may request rooms.");
    if (input.purpose().strip().length() < 3)
      throw new ApiException(422, "Describe the purpose in at least three characters.");
    AvailabilityService.validateWindow(input.startTime(), input.endTime());
    if (input.startTime().getMinute() != 0
        || input.endTime().getMinute() != 0
        || input.startTime().getSecond() != 0
        || input.endTime().getSecond() != 0
        || input.startTime().getNano() != 0
        || input.endTime().getNano() != 0) {
      throw new ApiException(422, "Bookings must start and end on the hour.");
    }
    if (input.startTime().isBefore(LocalTime.of(8, 0))
        || input.endTime().isAfter(LocalTime.of(20, 0)))
      throw new ApiException(422, "Booking hours are 08:00–20:00.");
    Room room = rooms.get(input.roomId());
    if (!room.active() || !room.campusId().equals(user.campusId()))
      throw new ApiException(404, "Room not found.");
    if (!AvailabilityService.isPhysicallyVerified(room))
      throw new ApiException(
          422, "Room physical details and capacity must be verified before booking.");
    if (input.attendance() > room.capacity())
      throw new ApiException(422, "Attendance exceeds room capacity.");

    var closureReason =
        availability.activeClosureReason(
            room.id(), input.date(), input.startTime(), input.endTime());
    if (closureReason.isPresent()) {
      throw new ApiException(
          409, "The room is closed during this time window: " + closureReason.get());
    }
    String slotState =
        availability.state(room.id(), input.date(), input.startTime(), input.endTime());
    if ("CLOSED".equals(slotState)) {
      throw new ApiException(409, "The room is closed during this time window.");
    }
    if ("OCCUPIED".equals(slotState)) {
      throw new ApiException(409, "The room is occupied or booked during this time window.");
    }
    ensureNoRequesterConflict(
        user.id(), input.date(), input.startTime(), input.endTime(), null);

    // Validate Club Head and Club ID
    String clubId = input.clubId() != null && !input.clubId().isBlank() ? input.clubId().strip() : null;
    if (clubId == null && user.roles().contains("CLUB_HEAD")) {
      var managed = jdbc.queryForList(
          "SELECT c.id FROM clubs c JOIN club_managers cm ON cm.club_id=c.id WHERE cm.user_id=? AND c.verified=true LIMIT 1",
          String.class,
          user.id());
      if (!managed.isEmpty()) {
        clubId = managed.get(0);
      }
    }
    if (clubId != null) {
      var clubRows = jdbc.queryForList("SELECT verified, campus_id FROM clubs WHERE id=?", clubId);
      if (clubRows.isEmpty()) {
        throw new ApiException(404, "Club not found.");
      }
      var clubRow = clubRows.get(0);
      if (!user.campusId().equals(clubRow.get("campus_id"))) {
        throw new ApiException(403, "Club belongs to another campus.");
      }
      boolean verified = Boolean.TRUE.equals(clubRow.get("verified"));
      if (!verified) {
        throw new ApiException(403, "This club is not verified for room bookings.");
      }
      if (!user.hasRole("ADMIN")) {
        Boolean isManager = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM club_managers WHERE club_id=? AND user_id=?)",
            Boolean.class,
            clubId,
            user.id());
        if (!Boolean.TRUE.equals(isManager)) {
          throw new ApiException(403, "You are not an authorized manager for this club.");
        }
      }
    }

    lock.acquire();
    String key = scopedIdempotencyKey("submit:", rawKey);
    String fingerprint = fingerprint(input);
    var repeated = repeated(user, key, fingerprint);
    if (repeated.isPresent()) return view(requests.get(repeated.get(), false));
    if (!input
        .date()
        .atTime(input.startTime())
        .atZone(AvailabilityService.INDIA)
        .isAfter(ZonedDateTime.now(AvailabilityService.INDIA)))
      throw new ApiException(422, "Choose a future time.");
    var reviewers = reviewers(room, user.id());
    if (reviewers.isEmpty()) throw new ApiException(409, "No reviewer is assigned to this room.");
    String id = UUID.randomUUID().toString();
    String partGroup = input.participantGroup() != null ? input.participantGroup().strip() : "";
    String reqEquip = input.requiredEquipment() != null ? input.requiredEquipment().strip() : "";
    jdbc.update(
        "INSERT INTO"
            + " booking_requests(id,requester_id,room_id,date,start_time,end_time,purpose,attendance,participant_group,required_equipment,club_id)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
        id,
        user.id(),
        room.id(),
        input.date(),
        input.startTime(),
        input.endTime(),
        input.purpose().strip(),
        input.attendance(),
        partGroup,
        reqEquip,
        clubId);
    event(user, id, "SUBMITTED", "");
    reviewers.forEach(reviewer -> notify(reviewer.id(), id, "New room request for " + room.code()));
    remember(user, key, fingerprint, id);
    return view(requests.get(id, false));
  }

  @Transactional
  public Map<String, ?> decide(
      AuthenticatedUser user, String id, String action, String reason, String rawKey) {
    if (!Set.of("approve", "reject", "forward", "withdraw", "cancel").contains(action))
      throw new ApiException(404, "Unknown action.");
    lock.acquire();
    BookingRequest item = requests.get(id, true);
    Room room = rooms.get(item.roomId());
    boolean owner = item.requesterId().equals(user.id());
    boolean authority = canDecide(user, room);
    String key = scopedIdempotencyKey("decision:", rawKey);
    String fingerprint = fingerprint(List.of(id, action, reason));
    var repeated = repeated(user, key, fingerprint);
    if (repeated.isPresent()) return view(requests.get(repeated.get(), false));

    if (Set.of("approve", "reject", "forward").contains(action)) {
      if (!authority || owner)
        throw new ApiException(403, "An independent authorized reviewer must decide this request.");
      if (!Set.of("PENDING", "FORWARDED").contains(item.status()))
        throw new ApiException(409, "Request has already been decided.");
      if (item.status().equals("FORWARDED") && (!user.hasRole("HOD") || !isHodForDepartment(user, room.department())))
        throw new ApiException(403, "Forwarded requests require HOD decision for the room's department.");
      if (item.status().equals("PENDING") && !isAllocated(user, room))
        throw new ApiException(403, "Normal pending requests must be reviewed by the allocated venue coordinator.");
      if (action.equals("forward") && !item.status().equals("PENDING"))
        throw new ApiException(409, "Only pending requests may be forwarded.");
      if (action.equals("forward") && (!user.hasRole("COORDINATOR") || !isAllocated(user, room)))
        throw new ApiException(403, "Only the responsible coordinator may forward.");
      if (Set.of("reject", "forward").contains(action) && reason.isBlank())
        throw new ApiException(422, "Provide a reason.");
    } else if (action.equals("withdraw")) {
      if (!owner) throw new ApiException(403, "Only the requester may withdraw.");
      if (!Set.of("PENDING", "FORWARDED").contains(item.status()))
        throw new ApiException(409, "Only pending requests may be withdrawn.");
    } else {
      if (!owner && !authority)
        throw new ApiException(403, "Not authorized to cancel this booking.");
      if (!item.status().equals("APPROVED"))
        throw new ApiException(409, "Only approved bookings may be cancelled.");
      if (reason.isBlank()) throw new ApiException(422, "Provide a cancellation reason.");
    }

    boolean isUnknownOverride = false;
    if (action.equals("approve")) {
      if (!AvailabilityService.isPhysicallyVerified(room))
        throw new ApiException(409, "Room capacity must be verified before approval.");
      if (!room.active() || item.attendance() > room.capacity())
        throw new ApiException(409, "Room is inactive or capacity has changed.");
      if (!item.date()
          .atTime(item.startTime())
          .atZone(AvailabilityService.INDIA)
          .isAfter(ZonedDateTime.now(AvailabilityService.INDIA)))
        throw new ApiException(409, "Requested time has passed.");

      var closureCount =
          jdbc.queryForObject(
              "SELECT count(*) FROM room_closures WHERE room_id=? AND active=true AND "
                  + "(closure_type='PERMANENT' OR (starts_at < ? AND ends_at > ?))",
              Long.class,
              room.id(),
              item.date().atTime(item.endTime()).atZone(AvailabilityService.INDIA).toOffsetDateTime(),
              item.date().atTime(item.startTime()).atZone(AvailabilityService.INDIA).toOffsetDateTime());
      if (closureCount != null && closureCount > 0) {
        throw new ApiException(409, "The room has an active closure during this time window.");
      }

      String state = availability.state(room.id(), item.date(), item.startTime(), item.endTime());
      if (state.equals("OCCUPIED") || state.equals("CLOSED")) {
        throw new ApiException(409, "The room is occupied or booked during this time window.");
      }
      if (state.equals("UNKNOWN")) {
        if (reason == null || reason.isBlank()) {
          throw new ApiException(
              422,
              "Timetable coverage for Room "
                  + room.code()
                  + " is unverified (UNKNOWN). Manual verification requires an explanatory note confirming the room was verified in person.");
        }
        isUnknownOverride = true;
      }
      ensureNoRequesterConflict(
          item.requesterId(), item.date(), item.startTime(), item.endTime(), id);
      try {
        jdbc.update(
            "INSERT INTO occupancies(id,room_id,starts_at,ends_at,kind,source_id) VALUES"
                + " (?,?,?,?,?,?)",
            UUID.randomUUID().toString(),
            room.id(),
            item.date().atTime(item.startTime()).atZone(AvailabilityService.INDIA).toOffsetDateTime(),
            item.date().atTime(item.endTime()).atZone(AvailabilityService.INDIA).toOffsetDateTime(),
            "BOOKING",
            id);
      } catch (DataIntegrityViolationException conflict) {
        throw new ApiException(
            409, "The room is occupied or booked during this time window.");
      }
    }
    if (action.equals("forward")) {
      var hods = jdbc.query(
          "SELECT u.* FROM users u JOIN department_hods dh ON dh.user_id = u.id "
              + "WHERE u.active AND dh.active AND dh.campus_id=? AND dh.department=? AND u.id<>?",
          AuthService::user,
          room.campusId(),
          room.department(),
          item.requesterId());
      if (hods.isEmpty()) {
        hods = jdbc.query(
            "SELECT * FROM users WHERE active AND campus_id=? AND role='HOD' AND department=? AND id<>?",
            AuthService::user,
            room.campusId(),
            room.department(),
            item.requesterId());
      }
      if (hods.isEmpty()) throw new ApiException(409, "No HOD reviewer is configured.");
      hods.forEach(hod -> notify(hod.id(), id, "Request forwarded for HOD decision: " + reason));
    }
    if (action.equals("cancel")) {
      jdbc.update("UPDATE occupancies SET active=false WHERE source_id=?", id);
      var revs = reviewers(room, user.id());
      revs.forEach(r -> notify(r.id(), id, "Booking cancelled for " + room.code() + ": " + reason));
    }
    if (action.equals("withdraw")) {
      var revs = reviewers(room, user.id());
      revs.forEach(r -> notify(r.id(), id, "Booking request withdrawn for " + room.code()));
    }
    String status =
        switch (action) {
          case "approve" -> "APPROVED";
          case "reject" -> "REJECTED";
          case "forward" -> "FORWARDED";
          case "withdraw" -> "WITHDRAWN";
          default -> "CANCELLED";
        };
    jdbc.update("UPDATE booking_requests SET status=? WHERE id=?", status, id);
    if (action.equals("approve") && isUnknownOverride) {
      jdbc.update(
          "INSERT INTO decisions(id,request_id,actor_id,action,reason) VALUES (?,?,?,?,?)",
          UUID.randomUUID().toString(),
          id,
          user.id(),
          "approve",
          "[Manual verification override]: " + reason);
      audit.record(
          user,
          "REQUEST_APPROVED_UNKNOWN_OVERRIDE",
          id,
          Map.of("reason", reason, "state", "UNKNOWN", "room_code", room.code()));
    } else {
      event(user, id, status, reason);
    }
    notify(
        item.requesterId(),
        id,
        "Request " + status.toLowerCase(Locale.ROOT) + (reason.isBlank() ? "" : ": " + reason));
    remember(user, key, fingerprint, id);
    return view(requests.get(id, false));
  }
}
