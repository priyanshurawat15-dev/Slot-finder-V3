package in.quickslot.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import in.quickslot.identity.AuthService;
import in.quickslot.shared.ApiException;
import in.quickslot.shared.AuditService;
import in.quickslot.shared.AuthenticatedUser;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;

class Phase2AccountUnitTest {

  private static AuthenticatedUser admin() {
    return new AuthenticatedUser(
        "ADMIN", "Admin User", "admin@gehu.ac.in", "ADMIN", Set.of("ADMIN"), "gehu-hill-dehradun", "CS");
  }

  @Test
  @SuppressWarnings("unchecked")
  void updateAccountRoleChangeSyncsUserRolesAndInvalidatesSessions() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AuthService auth = mock(AuthService.class);
    AuditService audit = mock(AuditService.class);
    AccountManagementService service = new AccountManagementService(jdbc, auth, audit);

    Map<String, Object> existingUser =
        Map.of(
            "id", "user-1",
            "full_name", "Coordinator User",
            "email", "coord@gehu.ac.in",
            "department", "CS",
            "role", "COORDINATOR");
    when(jdbc.queryForList("SELECT * FROM users WHERE id=?", "user-1"))
        .thenReturn(List.of(existingUser));
    when(jdbc.queryForList("SELECT role FROM user_roles WHERE user_id=?", String.class, "user-1"))
        .thenReturn(List.of("COORDINATOR"));
    when(jdbc.queryForList("SELECT role FROM user_roles WHERE user_id=? ORDER BY role", String.class, "user-1"))
        .thenReturn(List.of("FACULTY"));
    when(jdbc.query(eq("SELECT * FROM users WHERE id=?"), any(RowMapper.class), eq("user-1")))
        .thenReturn(
            List.of(
                new java.util.LinkedHashMap<>(
                    Map.of(
                        "id", "user-1",
                        "full_name", "Coordinator User",
                        "email", "coord@gehu.ac.in",
                        "employee_id", "",
                        "role", "FACULTY",
                        "campus_id", "gehu-hill-dehradun",
                        "department", "CS",
                        "active", true,
                        "status", "ACTIVE",
                        "created_at", Timestamp.from(Instant.now()).toInstant().atOffset(java.time.ZoneOffset.UTC)))));

    service.updateAccount(
        admin(),
        "user-1",
        new AccountManagementService.UpdateAccountInput(null, null, null, "FACULTY", null));

    verify(jdbc).update("DELETE FROM user_roles WHERE user_id=?", "user-1");
    verify(jdbc)
        .update(
            eq(
                "INSERT INTO user_roles (id, user_id, role, department, scope_type) VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING"),
            anyString(),
            eq("user-1"),
            eq("FACULTY"),
            eq("CS"),
            eq("DEPARTMENT"));
    verify(auth).invalidateUserSessions("user-1");
  }

  @Test
  void adminCannotDeactivateOwnAccount() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AuthService auth = mock(AuthService.class);
    AuditService audit = mock(AuditService.class);
    AccountManagementService service = new AccountManagementService(jdbc, auth, audit);

    assertThatThrownBy(() -> service.setStatus(admin(), "ADMIN", "DEACTIVATED"))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(400));
  }

  @Test
  void createAccountRejectsDuplicateEmail() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AuthService auth = mock(AuthService.class);
    AuditService audit = mock(AuditService.class);
    AccountManagementService service = new AccountManagementService(jdbc, auth, audit);

    when(jdbc.queryForObject("SELECT count(*) FROM users WHERE LOWER(email)=?", Integer.class, "dup@gehu.ac.in"))
        .thenReturn(1);

    assertThatThrownBy(
            () ->
                service.createAccount(
                    admin(),
                    new AccountManagementService.CreateAccountInput(
                        "Dup User", "dup@gehu.ac.in", null, "CS", "FACULTY", null, null, false, null)))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(409));
  }

  @Test
  void nonAdminIsRejectedByAccountController() {
    AccountManagementService service = mock(AccountManagementService.class);
    AuthService auth = mock(AuthService.class);
    AccountController controller = new AccountController(service, auth);
    HttpServletRequest req = new MockHttpServletRequest();

    when(auth.admin(req)).thenThrow(new ApiException(403, "Administrator permission required."));

    assertThatThrownBy(() -> controller.listAccounts(null, null, null, null, req))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));
    assertThatThrownBy(
            () ->
                controller.setStatus(
                    "u1", new AccountManagementService.StatusInput("DEACTIVATED"), req))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));
    assertThatThrownBy(
            () ->
                controller.assignHod(
                    new AccountManagementService.HodAssignInput("CS", "u1", "gehu-hill-dehradun"),
                    req))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));
  }
}
