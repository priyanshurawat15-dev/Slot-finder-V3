package in.quickslot.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import in.quickslot.identity.ApiAccessConfiguration;
import in.quickslot.identity.AuthService;
import in.quickslot.shared.ApiException;
import in.quickslot.shared.AuthenticatedUser;
import in.quickslot.timetables.TimetableController;
import in.quickslot.timetables.TimetableService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

class Phase1SecurityUnitTest {

  @Test
  void bootstrapAdminRejectsWhenTokenNotConfiguredEvenWithZeroAdmins() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AuthService service = new AuthService(jdbc, false, "");

    assertThatThrownBy(
            () ->
                service.bootstrapAdmin(
                    "Attacker", "attacker@evil.test", "StrongPass123!", null, "CS", null))
        .isInstanceOf(ApiException.class)
        .satisfies(
            ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));
  }

  @Test
  void bootstrapAdminRejectsInvalidTokenAndAcceptsValidTokenWithZeroAdmins() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForObject(
            "SELECT count(*) FROM users WHERE role='ADMIN' AND active", Integer.class))
        .thenReturn(0);
    AuthService service = new AuthService(jdbc, false, "secret-bootstrap-token");

    assertThatThrownBy(
            () ->
                service.bootstrapAdmin(
                    "Attacker", "attacker@evil.test", "StrongPass123!", null, "CS", "wrong-token"))
        .isInstanceOf(ApiException.class)
        .satisfies(
            ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));

    Map<String, Object> result =
        service.bootstrapAdmin(
            "Legit Admin",
            "admin@gehu.ac.in",
            "StrongPass123!",
            "EMP001",
            "CS",
            "secret-bootstrap-token");
    assertThat(result.get("success")).isEqualTo(true);
    assertThat(result.get("role")).isEqualTo("ADMIN");
    verify(jdbc)
        .update(
            eq(
                "INSERT INTO users (id, full_name, email, password_hash, role, campus_id, department, active, status, employee_id, activated_at)"
                    + " VALUES (?, ?, ?, ?, 'ADMIN', 'gehu-hill-dehradun', ?, true, 'ACTIVE', ?, now())"),
            anyString(),
            eq("Legit Admin"),
            eq("admin@gehu.ac.in"),
            anyString(),
            eq("CS"),
            eq("EMP001"));

    // Existing-admin lock: even with valid token, rejects when an active admin already exists
    when(jdbc.queryForObject(
            "SELECT count(*) FROM users WHERE role='ADMIN' AND active", Integer.class))
        .thenReturn(1);
    assertThatThrownBy(
            () ->
                service.bootstrapAdmin(
                    "Second Admin",
                    "second@gehu.ac.in",
                    "StrongPass123!",
                    "EMP002",
                    "CS",
                    "secret-bootstrap-token"))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));
  }

  @Test
  void facultyTimetableEndpointsEnforceStaffRoles() {
    TimetableService timetableService = mock(TimetableService.class);
    AuthService authService = mock(AuthService.class);
    TimetableController controller =
        new TimetableController(timetableService, authService, new ObjectMapper());
    HttpServletRequest req = new MockHttpServletRequest();

    for (String nonStaff : List.of("STUDENT", "CLUB_HEAD")) {
      when(authService.require(req))
          .thenReturn(
              new AuthenticatedUser(
                  nonStaff, nonStaff, "u@gehu.ac.in", nonStaff, Set.of(nonStaff), "gehu-hill-dehradun", "CS"));
      assertThatThrownBy(() -> controller.teachers(req))
          .isInstanceOf(ApiException.class)
          .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));
      assertThatThrownBy(() -> controller.teacher("fac-1", LocalDate.now(), req))
          .isInstanceOf(ApiException.class)
          .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(403));
    }

    for (String staff : List.of("FACULTY", "COORDINATOR", "HOD", "ADMIN")) {
      AuthenticatedUser user =
          new AuthenticatedUser(
              staff, staff, "s@gehu.ac.in", staff, Set.of(staff), "gehu-hill-dehradun", "CS");
      when(authService.require(req)).thenReturn(user);
      when(timetableService.teachers(user)).thenReturn(List.of());
      when(timetableService.teacherSchedule(eq("fac-1"), any(), eq(user))).thenReturn(Map.of());

      assertThat(controller.teachers(req)).isEqualTo(List.of());
      assertThat(controller.teacher("fac-1", LocalDate.now(), req)).isEqualTo(Map.of());
    }
  }

  @Test
  void apiAccessInterceptorRequiresAuthForDemoEndpoints() throws Exception {
    AuthService authService = mock(AuthService.class);
    when(authService.require(any())).thenThrow(new ApiException(401, "Please sign in."));

    final HandlerInterceptor[] captured = new HandlerInterceptor[1];
    InterceptorRegistry registry =
        new InterceptorRegistry() {
          @Override
          public InterceptorRegistration addInterceptor(HandlerInterceptor interceptor) {
            captured[0] = interceptor;
            return super.addInterceptor(interceptor);
          }
        };
    new ApiAccessConfiguration(authService).addInterceptors(registry);

    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/demo/fcfs");
    HttpServletResponse res = new MockHttpServletResponse();
    HandlerMethod handler = mock(HandlerMethod.class);

    assertThatThrownBy(() -> captured[0].preHandle(req, res, handler))
        .isInstanceOf(ApiException.class)
        .satisfies(ex -> assertThat(((ApiException) ex).status()).isEqualTo(401));
  }
}
