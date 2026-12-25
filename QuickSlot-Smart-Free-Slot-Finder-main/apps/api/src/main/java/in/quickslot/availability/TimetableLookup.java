package in.quickslot.availability;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

public interface TimetableLookup {
  record PeriodPreset(String label, String startTime, String endTime) {}

  List<BusyInterval> busy(String roomId, LocalDate date);

  boolean covered(String roomId, LocalDate date);

  default boolean isFacultyBusy(String facultyId, LocalDate date, LocalTime start, LocalTime end) {
    return false;
  }

  default List<PeriodPreset> periodPresets(LocalDate date) {
    return List.of(
        new PeriodPreset("P1", "08:00", "08:55"),
        new PeriodPreset("P2", "08:55", "09:50"),
        new PeriodPreset("P3", "10:10", "11:05"),
        new PeriodPreset("P4", "11:05", "12:00"),
        new PeriodPreset("Lab", "14:10", "16:00"),
        new PeriodPreset("Eve", "16:00", "17:50"));
  }
}
