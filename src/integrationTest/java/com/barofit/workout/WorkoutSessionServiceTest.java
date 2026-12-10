package com.barofit.workout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

import com.barofit.WorkoutApplication;
import com.barofit.common.error.BusinessException;
import com.barofit.testsupport.BarofitJwtKeyTestSupport;
import com.barofit.testsupport.BarofitPostgresTestSupport;
import com.barofit.workout.WorkoutDtos.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
    classes = WorkoutApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({BarofitPostgresTestSupport.class, BarofitJwtKeyTestSupport.class})
@Transactional
class WorkoutSessionServiceTest {

  @Autowired WorkoutSessionService service;
  @Autowired WeeklyWorkoutProgressService progress;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @MockitoBean RoutineSnapshotClient routines;

  @Test
  void olderOfflineSnapshotAcceptsOnlyNewDefaultFields() {
    UUID user = UUID.randomUUID(), routineId = UUID.randomUUID(), setId = UUID.randomUUID();
    var old =
        json.readTree(
            "{\"id\":\"%s\",\"type\":\"USER\",\"exercises\":[{\"sets\":[{\"id\":\"%s\"}]}]}"
                .formatted(routineId, setId));
    var current =
        json.readTree(
            "{\"id\":\"%s\",\"type\":\"USER\",\"interExerciseRestSeconds\":60,\"exercises\":[{\"sets\":[{\"id\":\"%s\",\"timeLimitSeconds\":null}]}]}"
                .formatted(routineId, setId));
    when(routines.fetch(eq(routineId), eq("USER"), eq("test-token"))).thenReturn(current);
    var request =
        new SyncRequest(
            routineId,
            old,
            SessionStatus.ACTIVE,
            0L,
            Instant.parse("2026-10-20T09:00:00Z"),
            null,
            0,
            List.of());
    var saved = service.sync(user, UUID.randomUUID(), request, "test-token");
    assertThat(saved.routineSnapshot()).isEqualTo(old);
    var changed =
        json.readTree(
            current
                .toString()
                .replace("\"interExerciseRestSeconds\":60", "\"interExerciseRestSeconds\":80"));
    when(routines.fetch(eq(routineId), eq("USER"), eq("test-token"))).thenReturn(changed);
    assertThatThrownBy(() -> service.sync(user, UUID.randomUUID(), request, "test-token"))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  void legacyRequestSerializationDoesNotChangeWhenRestIsMissing() {
    var request =
        new SyncRequest(
            UUID.randomUUID(),
            json.readTree("{}"),
            SessionStatus.ACTIVE,
            0L,
            Instant.parse("2026-10-20T09:00:00Z"),
            null,
            0,
            List.of());
    assertThat(json.writeValueAsString(request)).doesNotContain("restDurationSeconds");
  }

  @Test
  void offlineCompletionCanBeRetriedButNotChanged() {
    UUID user = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    UUID routineId = UUID.randomUUID();
    UUID setId = UUID.randomUUID();
    Instant start = Instant.parse("2026-10-20T09:00:00Z");
    var snapshot =
        json.readTree(
            """
            {"id":"%s","type":"USER","exercises":[{"exerciseId":"push-up","sets":[{"id":"%s"}]}]}
            """
                .formatted(routineId, setId));
    when(routines.fetch(eq(routineId), eq("USER"), eq("test-token"))).thenReturn(snapshot);
    SetResult set =
        new SetResult(
            setId,
            12,
            null,
            List.of("HIP_DROP"),
            Map.of("HIP_DROP", 10),
            "골반을 곧게",
            "mobile-stream-1.0",
            "sample-model",
            92.8,
            start.plusSeconds(30));
    SyncRequest request =
        new SyncRequest(
            routineId,
            snapshot,
            SessionStatus.COMPLETED,
            3L,
            start,
            start.plusSeconds(60),
            45,
            List.of(set),
            10);

    assertThat(service.sync(user, sessionId, request, "test-token").sets()).hasSize(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM workout.analytics_completion_outbox WHERE session_id=?",
                Integer.class,
                sessionId))
        .isEqualTo(1);
    assertThat(service.get(user, sessionId).sets().getFirst().errorCounts())
        .containsEntry("HIP_DROP", 10);
    assertThat(service.get(user, sessionId).restDurationSeconds()).isEqualTo(10);
    assertThat(service.sync(user, sessionId, request, "test-token").sets()).hasSize(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM workout.analytics_completion_outbox WHERE session_id=?",
                Integer.class,
                sessionId))
        .isEqualTo(1);
    assertThat(service.get(user, sessionId).status()).isEqualTo(SessionStatus.COMPLETED);
    assertThatThrownBy(() -> service.get(UUID.randomUUID(), sessionId))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() ->
            service.sync(
                user,
                sessionId,
                new SyncRequest(
                    routineId,
                    snapshot,
                    SessionStatus.COMPLETED,
                    4L,
                    start,
                    start.plusSeconds(60),
                    45,
                    List.of(set)),
                "test-token"))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  void pauseAndResumeRejectStaleRevision() {
    UUID user = UUID.randomUUID(), sessionId = UUID.randomUUID(), routineId = UUID.randomUUID();
    UUID setId = UUID.randomUUID();
    Instant start = Instant.parse("2026-10-20T09:00:00Z");
    var snapshot =
        json.readTree(
            """
            {"id":"%s","type":"USER","exercises":[{"exerciseId":"plank","sets":[{"id":"%s"}]}]}
            """
                .formatted(routineId, setId));
    when(routines.fetch(eq(routineId), eq("USER"), eq("test-token"))).thenReturn(snapshot);
    SyncRequest active =
        new SyncRequest(routineId, snapshot, SessionStatus.ACTIVE, 0L, start, null, 0, List.of());
    service.sync(user, sessionId, active, "test-token");
    service.sync(
        user,
        sessionId,
        new SyncRequest(routineId, snapshot, SessionStatus.PAUSED, 1L, start, null, 20, List.of()),
        "test-token");
    assertThat(service.get(user, sessionId).status()).isEqualTo(SessionStatus.PAUSED);
    assertThatThrownBy(() -> service.sync(user, sessionId, active, "test-token"))
        .isInstanceOf(BusinessException.class);
    var changedSnapshot =
        json.readTree(
            """
            {"id":"%s","type":"USER","name":"수정됨","exercises":[{"exerciseId":"plank","sets":[{"id":"%s"}]}]}
            """
                .formatted(routineId, setId));
    assertThatThrownBy(() ->
            service.sync(
                user,
                sessionId,
                new SyncRequest(
                    routineId,
                    changedSnapshot,
                    SessionStatus.ACTIVE,
                    2L,
                    start,
                    null,
                    20,
                    List.of()),
                "test-token"))
        .isInstanceOf(BusinessException.class);
    service.sync(
        user,
        sessionId,
        new SyncRequest(routineId, snapshot, SessionStatus.ACTIVE, 2L, start, null, 20, List.of()),
        "test-token");
    assertThat(service.get(user, sessionId).status()).isEqualTo(SessionStatus.ACTIVE);
  }

  @Test
  void weeklyProgressUsesFinishedSessionSetThresholdAndSeoulEndDate() {
    UUID user = UUID.randomUUID(), routineId = UUID.randomUUID();
    UUID[] ids = {UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()};
    Instant start = Instant.parse("2026-10-18T14:55:00Z");
    var snapshot =
        json.readTree(
            """
            {"id":"%s","type":"USER","exercises":[{"sets":[{"id":"%s"},{"id":"%s"},{"id":"%s"}]}]}
            """
                .formatted(routineId, ids[0], ids[1], ids[2]));
    when(routines.fetch(eq(routineId), eq("USER"), eq("test-token"))).thenReturn(snapshot);
    var first =
        new SetResult(
            ids[0], 10, null, List.of(), Map.of(), null, null, null, null, start.plusSeconds(30));
    var second =
        new SetResult(
            ids[1], 10, null, List.of(), Map.of(), null, null, null, null, start.plusSeconds(60));
    var third =
        new SetResult(
            ids[2], null, 20, List.of(), Map.of(), null, null, null, null, start.plusSeconds(90));
    LocalDate week = LocalDate.parse("2026-10-19");
    UUID interrupted = UUID.randomUUID();
    service.sync(
        user,
        interrupted,
        new SyncRequest(
            routineId,
            snapshot,
            SessionStatus.ACTIVE,
            0L,
            start,
            null,
            90,
            List.of(first, second, third)),
        "test-token");
    assertThat(progress.get(user, week).completedDates()).isEmpty();
    service.sync(
        user,
        interrupted,
        new SyncRequest(
            routineId,
            snapshot,
            SessionStatus.ABANDONED,
            1L,
            start,
            start.plusSeconds(600),
            90,
            List.of(first, second)),
        "test-token");
    assertThat(progress.get(user, week).completedDates()).isEmpty();
    service.sync(
        user,
        UUID.randomUUID(),
        new SyncRequest(
            routineId,
            snapshot,
            SessionStatus.COMPLETED,
            0L,
            start,
            start.plusSeconds(600),
            90,
            List.of(first, second, third)),
        "test-token");
    assertThatThrownBy(() ->
            service.sync(
                user,
                UUID.randomUUID(),
                new SyncRequest(
                    routineId,
                    snapshot,
                    SessionStatus.COMPLETED,
                    0L,
                    start,
                    start.plusSeconds(660),
                    90,
                    List.of(first, second, third)),
                "test-token"))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("이미 완료");
    assertThat(progress.get(user, week).completedDates()).containsExactly(week);
    var weekly = progress.currentWeeklyStreak(user, 1);
    assertThat(weekly.streakWeeks())
        .isEqualTo(
            WeeklyWorkoutProgressService.weeklyStreak(weekly.asOf(), java.util.Set.of(week), 1));
    assertThat(progress.currentWeeklyStreak(UUID.randomUUID(), 1).streakWeeks()).isZero();
    assertThat(progress.get(UUID.randomUUID(), week).completedDates()).isEmpty();
  }

  @Test
  void threeExerciseRoutineNeedsTwoFullyPerformedExercises() {
    UUID user = UUID.randomUUID(), routineId = UUID.randomUUID();
    UUID[] ids = {UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()};
    Instant start = Instant.parse("2026-10-20T09:00:00Z");
    var snapshot =
        json.readTree(
            """
            {"id":"%s","type":"USER","exercises":[
                {"exerciseId":"push-up","sets":[{"id":"%s"},{"id":"%s"}]},
                {"exerciseId":"squat","sets":[{"id":"%s"}]},
                {"exerciseId":"plank","sets":[{"id":"%s"}]}
            ]}
            """
                .formatted(routineId, ids[0], ids[1], ids[2], ids[3]));
    when(routines.fetch(eq(routineId), eq("USER"), eq("test-token"))).thenReturn(snapshot);
    SetResult first =
        new SetResult(
            ids[0], 10, null, List.of(), Map.of(), null, null, null, null, start.plusSeconds(30));
    SetResult second =
        new SetResult(
            ids[1], 10, null, List.of(), Map.of(), null, null, null, null, start.plusSeconds(60));
    SetResult third =
        new SetResult(
            ids[2], 10, null, List.of(), Map.of(), null, null, null, null, start.plusSeconds(90));
    LocalDate week = LocalDate.parse("2026-10-19");
    UUID incomplete = UUID.randomUUID();
    service.sync(
        user,
        incomplete,
        new SyncRequest(
            routineId,
            snapshot,
            SessionStatus.ABANDONED,
            0L,
            start,
            start.plusSeconds(600),
            90,
            List.of(first, third)),
        "test-token");
    assertThat(progress.get(user, week).completedDates()).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM workout.analytics_completion_outbox WHERE session_id=?",
                Integer.class,
                incomplete))
        .isZero();

    UUID complete = UUID.randomUUID();
    service.sync(
        user,
        complete,
        new SyncRequest(
            routineId,
            snapshot,
            SessionStatus.COMPLETED,
            0L,
            start,
            start.plusSeconds(600),
            90,
            List.of(first, second, third)),
        "test-token");
    assertThat(progress.get(user, week).completedDates())
        .containsExactly(LocalDate.parse("2026-10-20"));
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM workout.analytics_completion_outbox WHERE session_id=?",
                Integer.class,
                complete))
        .isEqualTo(1);
  }

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  void rejectsClientSnapshotThatDiffersFromOwnedRoutine() {
    UUID user = UUID.randomUUID(), sessionId = UUID.randomUUID(), routineId = UUID.randomUUID();
    UUID setId = UUID.randomUUID();
    var forged =
        json.readTree(
            """
            {"id":"%s","type":"USER","name":"변조된 이름","exercises":[{"sets":[{"id":"%s"}]}]}
            """
                .formatted(routineId, setId));
    var source =
        json.readTree(
            """
            {"id":"%s","type":"USER","name":"원본 이름","exercises":[{"sets":[{"id":"%s"}]}]}
            """
                .formatted(routineId, setId));
    when(routines.fetch(eq(routineId), eq("USER"), eq("test-token"))).thenReturn(source);
    var request =
        new SyncRequest(
            routineId,
            forged,
            SessionStatus.ACTIVE,
            0L,
            Instant.parse("2026-10-20T09:00:00Z"),
            null,
            0,
            List.of());

    assertThatThrownBy(() -> service.sync(user, sessionId, request, "test-token"))
        .isInstanceOf(BusinessException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM workout.workout_session WHERE id=?",
                Integer.class,
                sessionId))
        .isZero();
  }

  @Test
  void acceptsSameRoutineWithNormalizedJsonNumber() {
    UUID user = UUID.randomUUID(), sessionId = UUID.randomUUID(), routineId = UUID.randomUUID();
    UUID setId = UUID.randomUUID();
    var source =
        json.readTree(
            """
            {"id":"%s","type":"TEMPLATE","createdAt":"2026-10-20T09:00:00.123456Z","updatedAt":"2026-10-20T09:00:00.123456Z","exercises":[{"sets":[{"id":"%s","weightKg":0.0}]}]}
            """
                .formatted(routineId, setId));
    var client =
        json.readTree(
            """
            {"id":"%s","type":"TEMPLATE","createdAt":"2026-10-20T09:00:00.123456789Z","updatedAt":"2026-10-20T09:00:00.123456789Z","exercises":[{"sets":[{"id":"%s","weightKg":0}]}]}
            """
                .formatted(routineId, setId));
    when(routines.fetch(eq(routineId), eq("TEMPLATE"), eq("test-token"))).thenReturn(source);
    var request =
        new SyncRequest(
            routineId,
            client,
            SessionStatus.ACTIVE,
            0L,
            Instant.parse("2026-10-20T09:00:00Z"),
            null,
            0,
            List.of());
    assertThat(service.sync(user, sessionId, request, "test-token").status())
        .isEqualTo(SessionStatus.ACTIVE);
  }

  @Test
  void incrementalReplacementPreservesUnchangedRowsAndAppliesChangesAndRemovals() {
    UUID user = UUID.randomUUID(), session = UUID.randomUUID(), routine = UUID.randomUUID();
    Instant start = Instant.parse("2026-10-20T09:00:00Z");
    List<SetResult> sets =
        java.util.stream.IntStream.range(0, 9)
            .mapToObj(i ->
                new SetResult(
                    UUID.randomUUID(),
                    i % 2 == 0 ? 12 : null,
                    i % 2 == 0 ? null : 30,
                    List.of("GOOD_FORM"),
                    Map.of("HIP_DROP", i),
                    null,
                    "test-model",
                    null,
                    98.0,
                    start.plusSeconds(i + 1)))
            .toList();
    var snapshot =
        json.readTree(
            "{\"id\":\""
                + routine
                + "\",\"type\":\"USER\",\"exercises\":[{\"sets\":"
                + json.writeValueAsString(
                    sets.stream().map(x -> Map.of("id", x.routineSetId())).toList())
                + "}]}");
    when(routines.fetch(eq(routine), eq("USER"), eq("test-token"))).thenReturn(snapshot);
    service.sync(
        user,
        session,
        new SyncRequest(routine, snapshot, SessionStatus.ACTIVE, 0L, start, null, 0, List.of()),
        "test-token");
    var saved =
        service.sync(
            user,
            session,
            new SyncRequest(routine, snapshot, SessionStatus.ACTIVE, 1L, start, null, 30, sets),
            "test-token");
    assertThat(saved.sets()).containsExactlyInAnyOrderElementsOf(sets);
    String rowBefore =
        jdbc.queryForObject(
            "SELECT ctid::text FROM workout.workout_set_result WHERE session_id=? AND routine_set_id=?",
            String.class,
            session,
            sets.getFirst().routineSetId());
    var smaller = sets.subList(0, 3);
    assertThat(
            service
                .sync(
                    user,
                    session,
                    new SyncRequest(
                        routine, snapshot, SessionStatus.ACTIVE, 2L, start, null, 40, smaller),
                    "test-token")
                .sets())
        .containsExactlyInAnyOrderElementsOf(smaller);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM workout.workout_set_result WHERE session_id=?",
                Integer.class,
                session))
        .isEqualTo(3);
    assertThat(
            jdbc.queryForObject(
                "SELECT ctid::text FROM workout.workout_set_result WHERE session_id=? AND routine_set_id=?",
                String.class,
                session,
                sets.getFirst().routineSetId()))
        .isEqualTo(rowBefore);
    var first = sets.getFirst();
    var changed =
        new SetResult(
            first.routineSetId(),
            99,
            null,
            List.of("CORRECTED"),
            Map.of("HIP_DROP", 2),
            "updated",
            "new-model",
            null,
            null,
            first.completedAt());
    var edited = List.of(changed, smaller.get(1), smaller.get(2));
    assertThat(
            service
                .sync(
                    user,
                    session,
                    new SyncRequest(
                        routine, snapshot, SessionStatus.ACTIVE, 3L, start, null, 45, edited),
                    "test-token")
                .sets())
        .containsExactlyInAnyOrderElementsOf(edited);
    assertThat(
            jdbc.queryForObject(
                "SELECT ctid::text FROM workout.workout_set_result WHERE session_id=? AND routine_set_id=?",
                String.class,
                session,
                first.routineSetId()))
        .isNotEqualTo(rowBefore);

    assertThat(
            service
                .sync(
                    user,
                    session,
                    new SyncRequest(
                        routine, snapshot, SessionStatus.ACTIVE, 4L, start, null, 50, List.of()),
                    "test-token")
                .sets())
        .isEmpty();
  }

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  void initialRoutineLookupDoesNotHoldTheWorkoutTransaction() {
    UUID user = UUID.randomUUID(), session = UUID.randomUUID(), routine = UUID.randomUUID();
    var snapshot = json.readTree("{\"id\":\"" + routine + "\",\"type\":\"USER\",\"exercises\":[]}");
    // A valid planned set is needed by the public sync contract.
    snapshot =
        json.readTree(
            "{\"id\":\""
                + routine
                + "\",\"type\":\"USER\",\"exercises\":[{\"sets\":[{\"id\":\""
                + UUID.randomUUID()
                + "\"}]}]}");
    var source = snapshot;
    when(routines.fetch(eq(routine), eq("USER"), eq("test-token")))
        .thenAnswer(invocation -> {
          assertThat(
                  org.springframework.transaction.support.TransactionSynchronizationManager
                      .isActualTransactionActive())
              .isFalse();
          return source;
        });
    var request =
        new SyncRequest(
            routine,
            snapshot,
            SessionStatus.ACTIVE,
            0L,
            Instant.parse("2026-10-20T09:00:00Z"),
            null,
            0,
            List.of());
    assertThat(service.sync(user, session, request, "test-token").id()).isEqualTo(session);
    assertThat(service.get(user, session).revision()).isZero();
    UUID failed = UUID.randomUUID();
    when(routines.fetch(eq(routine), eq("USER"), eq("test-token")))
        .thenThrow(new BusinessException(WorkoutErrorCode.ROUTINE_UNAVAILABLE));
    assertThatThrownBy(() -> service.sync(user, failed, request, "test-token"))
        .isInstanceOf(BusinessException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM workout.workout_session WHERE id=?", Integer.class, failed))
        .isZero();
  }

  @Test
  void maximumSnapshotUsesBoundParametersAndRejectsOversizeWithoutPartialWrites() {
    UUID user = UUID.randomUUID(), routine = UUID.randomUUID(), session = UUID.randomUUID();
    Instant start = Instant.parse("2026-12-10T01:00:00Z");
    var sets =
        java.util.stream.IntStream.range(0, 100)
            .mapToObj(n ->
                new SetResult(
                    UUID.randomUUID(),
                    n,
                    null,
                    List.of("GOOD_FORM"),
                    Map.of("HIP_DROP", n),
                    "quote ' and SQL -- stay data",
                    null,
                    null,
                    null,
                    start.plusSeconds(n + 1)))
            .toList();
    var snapshot =
        json.readTree(
            json.writeValueAsString(
                Map.of(
                    "id",
                    routine.toString(),
                    "type",
                    "USER",
                    "exercises",
                    List.of(
                        Map.of(
                            "sets",
                            sets.stream()
                                .map(set -> Map.of("id", set.routineSetId().toString()))
                                .toList())))));
    when(routines.fetch(eq(routine), eq("USER"), eq("test-token"))).thenReturn(snapshot);
    var saved =
        service.sync(
            user,
            session,
            new SyncRequest(routine, snapshot, SessionStatus.ACTIVE, 0L, start, null, 100, sets),
            "test-token");
    assertThat(saved.sets()).containsExactlyElementsOf(sets);
    var tooMany = new java.util.ArrayList<>(sets);
    tooMany.add(sets.getFirst());
    assertThatThrownBy(() ->
            service.sync(
                user,
                session,
                new SyncRequest(
                    routine, snapshot, SessionStatus.ACTIVE, 1L, start, null, 101, tooMany),
                "test-token"))
        .isInstanceOf(BusinessException.class);
    assertThat(service.get(user, session).sets()).containsExactlyElementsOf(sets);
    assertThat(service.get(user, session).revision()).isZero();
  }

  @Test
  void writeAcknowledgementMatchesPersistedFieldsAndPostgresUuidOrder() {
    UUID user = UUID.randomUUID(), routine = UUID.randomUUID(), session = UUID.randomUUID();
    Instant start = Instant.parse("2026-12-10T01:00:00Z");
    List<UUID> ids =
        List.of(
            UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"),
            UUID.fromString("00000000-0000-0000-0000-000000000000"),
            UUID.fromString("80000000-0000-0000-0000-000000000000"));
    var sets =
        ids.stream()
            .map(id ->
                new SetResult(
                    id,
                    12,
                    null,
                    List.of("GOOD_FORM"),
                    Map.of("HIP_DROP", 2),
                    "한글 ' text",
                    "model",
                    "reference",
                    98.5,
                    start.plusSeconds(1)))
            .toList();
    var snapshot =
        json.readTree(
            json.writeValueAsString(
                Map.of(
                    "id",
                    routine.toString(),
                    "type",
                    "USER",
                    "exercises",
                    List.of(
                        Map.of(
                            "sets",
                            ids.stream().map(id -> Map.of("id", id.toString())).toList())))));
    when(routines.fetch(eq(routine), eq("USER"), eq("test-token"))).thenReturn(snapshot);
    var request =
        new SyncRequest(routine, snapshot, SessionStatus.ACTIVE, 0L, start, null, 30, sets, 15);
    var ack = service.sync(user, session, request, "test-token");
    assertThat(ack).isEqualTo(service.get(user, session));
    assertThat(ack.sets())
        .extracting(SetResult::routineSetId)
        .containsExactly(ids.get(1), ids.get(2), ids.get(0));
    var updated =
        new SyncRequest(routine, snapshot, SessionStatus.PAUSED, 1L, start, null, 40, sets, 20);
    assertThat(service.sync(user, session, updated, "test-token"))
        .isEqualTo(service.get(user, session));
  }

  @Test
  void nanosecondSetTimestampsKeepDatabaseReadBackSemantics() {
    UUID user = UUID.randomUUID(),
        routine = UUID.randomUUID(),
        session = UUID.randomUUID(),
        id = UUID.randomUUID();
    Instant start = Instant.parse("2026-12-10T01:00:00Z");
    var snapshot =
        json.readTree(
            json.writeValueAsString(
                Map.of(
                    "id",
                    routine.toString(),
                    "type",
                    "USER",
                    "exercises",
                    List.of(Map.of("sets", List.of(Map.of("id", id.toString())))))));
    when(routines.fetch(eq(routine), eq("USER"), eq("test-token"))).thenReturn(snapshot);
    Instant precise = Instant.parse("2026-12-10T01:00:01.123456789Z");
    var set = new SetResult(id, 1, null, List.of(), Map.of(), null, null, null, null, precise);
    var request =
        new SyncRequest(routine, snapshot, SessionStatus.ACTIVE, 0L, start, null, 1, List.of(set));
    var ack = service.sync(user, session, request, "test-token");
    assertThat(ack).isEqualTo(service.get(user, session));
    assertThat(ack.sets().getFirst().completedAt()).isNotEqualTo(precise);
    assertThat(ack.sets().getFirst().completedAt().getNano() % 1000).isZero();
  }
}
