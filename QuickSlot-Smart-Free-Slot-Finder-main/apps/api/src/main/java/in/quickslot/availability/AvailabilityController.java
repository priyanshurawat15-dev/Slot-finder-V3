package in.quickslot.availability;

import in.quickslot.inventory.RoomController;
import in.quickslot.inventory.RoomRepository;
import in.quickslot.shared.ApiException;
import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class AvailabilityController {
  private final AvailabilityService availability;
  private final RoomRepository rooms;

  public AvailabilityController(AvailabilityService availability, RoomRepository rooms) {
    this.availability = availability;
    this.rooms = rooms;
  }

  @GetMapping("/availability")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String, ?> search(
      @RequestParam LocalDate date,
      @RequestParam(value = "start_time", required = false) LocalTime start,
      @RequestParam(value = "end_time", required = false) LocalTime end,
      @RequestParam(value = "kind", required = false) String kind,
      @RequestParam(value = "building", required = false) String building,
      @RequestParam(value = "floor", required = false) String floor,
      @RequestParam(value = "min_capacity", required = false) Integer minCapacity,
      @RequestParam(value = "has_projector", required = false) Boolean hasProjector,
      @RequestParam(value = "has_ac", required = false) Boolean hasAc) {
    LocalTime startTime = start != null ? start : LocalTime.of(8, 0);
    LocalTime endTime = end != null ? end : LocalTime.of(8, 55);
    AvailabilityService.validateWindow(startTime, endTime);

    var filteredRooms = rooms.allRooms().stream().filter(r -> {
      if (kind != null && !kind.isBlank() && !r.kind().equalsIgnoreCase(kind.trim())) return false;
      if (building != null && !building.isBlank() && !r.building().equalsIgnoreCase(building.trim())) return false;
      if (floor != null && !floor.isBlank() && (r.floor() == null || !r.floor().equalsIgnoreCase(floor.trim()))) return false;
      if (minCapacity != null && (r.capacity() == null || r.capacity() < minCapacity)) return false;
      if (hasProjector != null && hasProjector && !r.hasProjector()) return false;
      if (hasAc != null && hasAc && !r.hasAc()) return false;
      return true;
    }).toList();

    return Map.of(
        "date",
        date,
        "rooms",
        filteredRooms.stream().map(r -> availability.room(r, date, startTime, endTime)).toList(),
        "period_presets",
        availability.periodPresets(date),
        "coverage_notice",
        AvailabilityService.NOTICE);
  }

  @GetMapping("/availability/check-clash")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String, ?> checkClash(
      @RequestParam("room_id") String roomId,
      @RequestParam LocalDate date,
      @RequestParam("start_time") LocalTime start,
      @RequestParam("end_time") LocalTime end) {
    AvailabilityService.validateWindow(start, end);
    var room = rooms.get(roomId);
    String state = availability.state(room.id(), date, start, end);
    boolean hasClash = state.equals("OCCUPIED") || state.equals("CLOSED");
    var busyIntervals = availability.busy(room.id(), date);

    return Map.of(
        "room_id", roomId,
        "room_code", room.code(),
        "date", date,
        "start_time", start,
        "end_time", end,
        "state", state,
        "has_clash", hasClash,
        "reason", switch (state) {
          case "CLOSED" -> availability.activeClosureReason(room.id(), date, start, end)
              .map(r -> "Room is closed during this time window: " + r)
              .orElse("Room is closed during this time window.");
          case "OCCUPIED" -> "Selected time slot clashes with an existing class or confirmed booking.";
          case "AVAILABLE" -> "Room is verified free from timetable classes and bookings.";
          default -> "Room availability is unverified for this period.";
        },
        "busy_intervals", busyIntervals
    );
  }

  @GetMapping("/rooms/{id}/schedule")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String, ?> schedule(@PathVariable String id, @RequestParam LocalDate date) {
    var room = rooms.get(id);
    if (!room.active() || !room.campusId().equals("gehu-hill-dehradun"))
      throw new ApiException(404, "Room not found.");
    LocalDate monday = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    var sessions = new ArrayList<Map<String, ?>>();
    for (int day = 0; day < 7; day++) {
      LocalDate current = monday.plusDays(day);
      for (var interval : availability.busy(id, current)) {
        var session = new LinkedHashMap<String, Object>();
        session.put("day_of_week", day);
        session.put("start_time", interval.startTime());
        session.put("end_time", interval.endTime());
        session.put("title", interval.kind());
        session.put("source_label", "Published schedule");
        if (interval.section() != null) session.put("section", interval.section());
        if (interval.group() != null) session.put("group", interval.group());
        sessions.add(session);
      }
    }
    return Map.of(
        "room",
        RoomController.publicView(room),
        "sessions",
        sessions,
        "coverage_notice",
        AvailabilityService.NOTICE);
  }

  @GetMapping("/health")
  public ResponseEntity<Map<String, String>> health() {
    if (availability.isDatabaseHealthy()) {
      return ResponseEntity.ok(
          Map.of("status", "ok", "service", "quickslot-api", "database", "up"));
    }
    return ResponseEntity.status(503)
        .body(Map.of("status", "degraded", "service", "quickslot-api", "database", "down"));
  }
}
