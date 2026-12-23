package in.quickslot.availability;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

public interface TimetableLookup {
  List<BusyInterval> busy(String roomId, LocalDate date);

  boolean covered(String roomId, LocalDate date);

  default boolean isFacultyBusy(String facultyId, LocalDate date, LocalTime start, LocalTime end) {
    return false;
  }
}
