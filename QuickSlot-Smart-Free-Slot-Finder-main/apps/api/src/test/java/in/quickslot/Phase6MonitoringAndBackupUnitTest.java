package in.quickslot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import in.quickslot.availability.AvailabilityController;
import in.quickslot.availability.AvailabilityService;
import in.quickslot.availability.TimetableLookup;
import in.quickslot.inventory.RoomRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

class Phase6MonitoringAndBackupUnitTest {

  @SuppressWarnings("unchecked")
  private static AvailabilityController controller(JdbcTemplate jdbc) {
    ObjectProvider<TimetableLookup> provider = mock(ObjectProvider.class);
    AvailabilityService service = new AvailabilityService(jdbc, provider);
    return new AvailabilityController(service, mock(RoomRepository.class));
  }

  @Test
  void healthReturns200WhenDatabaseIsReachable() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForObject("SELECT 1", Integer.class)).thenReturn(1);

    ResponseEntity<Map<String, String>> response = controller(jdbc).health();
    assertThat(response.getStatusCode().value()).isEqualTo(200);
    assertThat(response.getBody())
        .containsEntry("status", "ok")
        .containsEntry("service", "quickslot-api")
        .containsEntry("database", "up");
  }

  @Test
  void healthReturns503WithoutLeakingInternalDetailsWhenDatabaseIsDown() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForObject("SELECT 1", Integer.class))
        .thenThrow(new QueryTimeoutException("jdbc:postgresql://secret-host:5432/quickslot password=secret"));

    ResponseEntity<Map<String, String>> response = controller(jdbc).health();
    assertThat(response.getStatusCode().value()).isEqualTo(503);
    assertThat(response.getBody())
        .containsEntry("status", "degraded")
        .containsEntry("service", "quickslot-api")
        .containsEntry("database", "down");
    assertThat(response.getBody().toString())
        .doesNotContain("jdbc:")
        .doesNotContain("secret")
        .doesNotContain("QueryTimeoutException");
  }

  @Test
  void backupAndRestoreScriptsEnforceSafetyAndNoHardcodedSecrets() throws Exception {
    Path root = Path.of("").toAbsolutePath();
    while (root != null && !Files.isDirectory(root.resolve("infra"))) {
      root = root.getParent();
    }
    assertThat(root).isNotNull();

    String backup = Files.readString(root.resolve("infra/backup-db.sh"));
    assertThat(backup)
        .contains("pg_dump")
        .contains("--format=custom")
        .contains("pg_restore --list")
        .contains("RETENTION_DAYS")
        .contains("BACKUP_DIR")
        .doesNotContain("PGPASSWORD=");

    String restore = Files.readString(root.resolve("infra/restore-verify.sh"));
    assertThat(restore)
        .contains("quickslot|postgres|template0|template1")
        .contains("pg_restore --exit-on-error")
        .contains("flyway_schema_history")
        .contains("btree_gist")
        .doesNotContain("PGPASSWORD=");
  }
}
