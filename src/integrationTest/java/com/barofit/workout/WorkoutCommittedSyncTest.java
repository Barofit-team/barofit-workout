package com.barofit.workout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.barofit.WorkoutApplication;
import com.barofit.common.error.BusinessException;
import com.barofit.testsupport.BarofitJwtKeyTestSupport;
import com.barofit.testsupport.BarofitPostgresTestSupport;
import com.barofit.workout.WorkoutDtos.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
    classes = WorkoutApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({BarofitPostgresTestSupport.class, BarofitJwtKeyTestSupport.class})
class WorkoutCommittedSyncTest {
  @Autowired WorkoutSessionService service;
  @Autowired ObjectMapper json;
  @MockitoSpyBean JdbcTemplate jdbc;
  @MockitoBean RoutineSnapshotClient routines;

  private final UUID user = UUID.randomUUID(),
      session = UUID.randomUUID(),
      routine = UUID.randomUUID(),
      set = UUID.randomUUID();
  private final Instant started = Instant.parse("2026-12-15T01:00:00Z");

  private SyncRequest request(long revision, List<SetResult> sets) {
    var snapshot =
        json.readTree(
            "{\"id\":\""
                + routine
                + "\",\"type\":\"USER\",\"exercises\":[{\"sets\":[{\"id\":\""
                + set
                + "\"}]}]}");
    when(routines.fetch(eq(routine), eq("USER"), eq("test-token"))).thenReturn(snapshot);
    return new SyncRequest(
        routine, snapshot, SessionStatus.ACTIVE, revision, started, null, (int) revision, sets);
  }

  @Test
  void committedSetProgressUsesFiveSqlCallsAndStillEnforcesRevisionAndOwnership() {
    service.sync(user, session, request(0, List.of()), "test-token");
    var result =
        new SetResult(
            set, 10, null, List.of(), Map.of(), "", "v1", null, 100., started.plusSeconds(1));
    var next = request(1, List.of(result));
    clearInvocations(jdbc, routines);
    var saved = service.sync(user, session, next, "test-token");
    // JdbcTemplate overloads delegate internally. Count SQL statements, not overload calls.
    long sqlStatements =
        mockingDetails(jdbc).getInvocations().stream()
            .filter(
                i -> List.of("query", "queryForObject", "update").contains(i.getMethod().getName()))
            .filter(i -> i.getRawArguments().length > 0 && i.getRawArguments()[0] instanceof String)
            .map(i -> (String) i.getRawArguments()[0])
            .distinct()
            .count();
    assertThat(sqlStatements).isEqualTo(5);
    verifyNoInteractions(routines);
    assertThat(saved.sets()).containsExactly(result);
    assertThat(service.get(user, session).sets()).containsExactly(result);
    assertThatThrownBy(() -> service.sync(UUID.randomUUID(), session, next, "test-token"))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> service.sync(user, session, request(0, List.of()), "test-token"))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  void cachedExistenceHintCannotBypassDailyPolicyForAnotherSession() {
    var req = request(0, List.of());
    service.sync(user, session, req, "test-token");
    assertThatThrownBy(() -> service.sync(user, UUID.randomUUID(), req, "test-token"))
        .isInstanceOf(BusinessException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM workout.workout_session WHERE user_id=?",
                Integer.class,
                user))
        .isEqualTo(1);
  }

  @Test
  void deletedRowCannotBypassRoutineValidationThroughOldHint() {
    service.sync(user, session, request(0, List.of()), "test-token");
    jdbc.update("DELETE FROM workout.workout_session WHERE id=?", session);
    var req = request(0, List.of());
    when(routines.fetch(eq(routine), eq("USER"), eq("test-token")))
        .thenThrow(new BusinessException(WorkoutErrorCode.ROUTINE_UNAVAILABLE));
    assertThatThrownBy(() -> service.sync(user, session, req, "test-token"))
        .isInstanceOf(BusinessException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM workout.workout_session WHERE id=?", Integer.class, session))
        .isZero();
  }
}
