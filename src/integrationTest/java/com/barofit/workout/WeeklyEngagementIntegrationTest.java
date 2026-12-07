package com.barofit.workout;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.barofit.WorkoutApplication;
import com.barofit.testsupport.BarofitJwtKeyTestSupport;
import com.barofit.testsupport.BarofitPostgresTestSupport;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(
    classes = WorkoutApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({BarofitPostgresTestSupport.class, BarofitJwtKeyTestSupport.class})
class WeeklyEngagementIntegrationTest {
  @Autowired WeeklyEngagementService service;
  @Autowired EngagementReminderService reminders;
  @Autowired JdbcTemplate db;
  @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
  @MockitoBean EngagementPushClient push;
  UUID user;
  LocalDate monday = LocalDate.of(2026, 12, 7);

  @BeforeEach
  void setup() {
    user = UUID.randomUUID();
    when(push.send(anyString(), anyString(), anyString(), any(), any(), anyBoolean()))
        .thenReturn(new EngagementPushClient.Result(true, false));
  }

  void account(LocalDate joined, LocalDate today) {
    db.update(
        "INSERT INTO workout.engagement_account(user_id,joined_on,weekly_goal,demo,demo_now) VALUES (?,?,3,true,?)",
        user,
        joined,
        Timestamp.from(today.atTime(22, 0).atZone(WeeklyEngagementPolicy.SEOUL).toInstant()));
  }

  void time(LocalDate d) {
    db.update(
        "UPDATE workout.engagement_account SET demo_now=? WHERE user_id=?",
        Timestamp.from(d.atTime(22, 0).atZone(WeeklyEngagementPolicy.SEOUL).toInstant()),
        user);
  }

  WeeklyEngagementService.State state() {
    return service.read(user, "test-token");
  }

  void initialShields() {
    db.update(
        "INSERT INTO workout.shield_ledger(id,user_id,event_key,delta) VALUES (?,?,'INITIAL',1)",
        UUID.randomUUID(),
        user);
  }

  @Test
  void acceptedPushIsNotResentWhenOuterSettlementTransactionRollsBack() {
    account(monday.minusWeeks(1), monday.plusDays(5));
    service.completed(user, monday);
    service.device(user, "ExponentPushToken[abcdefghijklmnop]");
    var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    assertThatThrownBy(() ->
            tx.executeWithoutResult(status -> {
              reminders.tick(user);
              throw new IllegalStateException("simulated crash after provider accepted");
            }))
        .isInstanceOf(IllegalStateException.class);
    reminders.tick(user);
    verify(push, times(1)).send(anyString(), anyString(), anyString(), eq(user), any(), eq(false));
  }

  @Test
  void planRemindersUseLatestPlanAndStopProposingWhenNoRoom() throws Exception {
    account(monday.minusWeeks(1), monday.plusDays(1));
    service.device(user, "ExponentPushToken[abcdefghijklmnop]");
    var response =
        new java.util.concurrent.atomic.AtomicReference<>(
            "{\"routineId\":\"routine-a\",\"routineName\":\"짧은 루틴\",\"canPostpone\":true}");
    var server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/internal/engagement-plans/",
        e -> {
          assertThat(e.getRequestHeaders().getFirst("X-Internal-Token")).isEqualTo("test-internal");
          byte[] bytes = response.get().getBytes(java.nio.charset.StandardCharsets.UTF_8);
          e.getResponseHeaders().add("Content-Type", "application/json");
          e.sendResponseHeaders(200, bytes.length);
          try (var out = e.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    Object previous =
        org.springframework.test.util.ReflectionTestUtils.getField(reminders, "routine");
    Object token =
        org.springframework.test.util.ReflectionTestUtils.getField(reminders, "internalToken");
    try {
      org.springframework.test.util.ReflectionTestUtils.setField(
          reminders,
          "routine",
          org.springframework.web.client.RestClient.builder()
              .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
              .build());
      org.springframework.test.util.ReflectionTestUtils.setField(
          reminders, "internalToken", "test-internal");
      db.update(
          "UPDATE workout.engagement_account SET demo_now=? WHERE user_id=?",
          Timestamp.from(
              monday.plusDays(1).atTime(20, 0).atZone(WeeklyEngagementPolicy.SEOUL).toInstant()),
          user);
      reminders.tick(user);
      reminders.tick(user);
      verify(push, times(1))
          .send(anyString(), anyString(), anyString(), eq(user), any(), eq(false));
      time(monday.plusDays(1));
      response.set("{\"routineId\":null}");
      reminders.tick(user);
      verify(push, times(1))
          .send(anyString(), anyString(), anyString(), eq(user), any(), anyBoolean());
      response.set("{\"routineId\":\"routine-b\",\"routineName\":\"변경 루틴\",\"canPostpone\":false}");
      reminders.tick(user);
      verify(push, times(1))
          .send(anyString(), anyString(), anyString(), eq(user), any(), anyBoolean());
      response.set("{\"routineId\":\"routine-b\",\"routineName\":\"변경 루틴\",\"canPostpone\":true}");
      reminders.tick(user);
      reminders.tick(user);
      verify(push, times(1)).send(anyString(), anyString(), anyString(), eq(user), any(), eq(true));
    } finally {
      server.stop(0);
      org.springframework.test.util.ReflectionTestUtils.setField(reminders, "routine", previous);
      org.springframework.test.util.ReflectionTestUtils.setField(reminders, "internalToken", token);
    }
  }

  @Test
  void firstWeekDailyAndWeeklyRewardsAreSeparateAndIdempotent() {
    account(monday, monday.plusDays(2));
    for (int i = 0; i < 3; i++) {
      service.completed(user, monday.plusDays(i));
      service.completed(user, monday.plusDays(i));
    }
    var s = state();
    assertThat(s.weeks().getFirst().actualDays()).isEqualTo(3);
    assertThat(s.shields()).isEqualTo(4);
    assertThat(s.streakWeeks()).isEqualTo(1);
    assertThat(s.celebrations()).hasSize(1);
    var notice = s.celebrations().getFirst();
    assertThat(service.claim(user, notice.id())).isTrue();
    assertThat(service.claim(user, notice.id())).isFalse();
    assertThat(service.claim(UUID.randomUUID(), notice.id())).isFalse();
    assertThat(state().celebrations()).isEmpty();
  }

  @Test
  void concurrentCompletionsCountOneDayAndGrantOnce() throws Exception {
    account(monday, monday);
    try (var executor = Executors.newFixedThreadPool(4)) {
      var tasks = new ArrayList<Callable<Void>>();
      for (int i = 0; i < 4; i++)
        tasks.add(() -> {
          service.completed(user, monday);
          return null;
        });
      for (var result : executor.invokeAll(tasks)) result.get();
    }
    assertThat(state().shields()).isEqualTo(1);
    assertThat(state().weeks().getFirst().actualDays()).isEqualTo(1);
  }

  @Test
  void oneMissingDayConsumesOneShieldAndNeverInventsAWorkout() {
    account(monday.minusWeeks(1), monday.plusDays(2));
    initialShields();
    service.completed(user, monday);
    service.completed(user, monday.plusDays(1));
    time(monday.plusWeeks(1));
    var result = state();
    var previous = result.weeks().get(1);
    assertThat(previous.protectedByShield()).isTrue();
    assertThat(previous.actualDays()).isEqualTo(2);
    assertThat(previous.bonusDays()).isZero();
    assertThat(result.shields()).isZero();
    assertThat(result.streakWeeks()).isEqualTo(1);
    assertThat(state().shields()).isZero();
  }

  @Test
  void twoMissingDaysBreakStreakWithoutUsingShield() {
    account(monday.minusWeeks(1), monday);
    initialShields();
    service.completed(user, monday);
    time(monday.plusWeeks(1));
    var s = state();
    assertThat(s.streakWeeks()).isZero();
    assertThat(s.shields()).isEqualTo(1);
    assertThat(s.weeks().get(1).protectedByShield()).isFalse();
  }

  @Test
  void noShieldMeansRecordEndsAndPastGoalDoesNotChange() {
    account(monday.minusWeeks(1), monday.plusDays(2));
    service.completed(user, monday);
    service.completed(user, monday.plusDays(1));
    db.update("UPDATE workout.engagement_account SET weekly_goal=6 WHERE user_id=?", user);
    time(monday.plusWeeks(1));
    var s = state();
    assertThat(s.weeks().get(1).weeklyGoal()).isEqualTo(3);
    assertThat(s.weeks().getFirst().weeklyGoal()).isEqualTo(6);
    assertThat(s.streakWeeks()).isZero();
  }

  @Test
  void weekendPushIsOncePerDateAndSundayBonusOnlyChangesAchievement() {
    account(monday.minusWeeks(1), monday.plusDays(5));
    service.completed(user, monday);
    service.device(user, "ExponentPushToken[abcdefghijklmnop]");
    reminders.tick(user);
    reminders.tick(user);
    verify(push, times(1)).send(anyString(), anyString(), anyString(), eq(user), any(), eq(false));
    time(monday.plusDays(6));
    reminders.tick(user);
    reminders.tick(user);
    verify(push, times(2)).send(anyString(), anyString(), anyString(), eq(user), any(), eq(false));
    service.completed(user, monday.plusDays(6));
    service.completed(user, monday.plusDays(6));
    var s = state();
    var w = s.weeks().getFirst();
    assertThat(w.actualDays()).isEqualTo(2);
    assertThat(w.bonusDays()).isEqualTo(1);
    assertThat(w.achieved()).isTrue();
    assertThat(s.shields()).isEqualTo(1);
    assertThat(
            db.queryForObject(
                "SELECT count(*) FROM workout.workout_session WHERE user_id=?",
                Integer.class,
                user))
        .isZero();
  }

  @Test
  void visitTodaySuppressesWeekendPushAndFailedPushDoesNotGrantBonus() {
    account(monday.minusWeeks(1), monday.plusDays(6));
    service.completed(user, monday);
    service.device(user, "ExpoPushToken[abcdefghijklmnop]");
    db.update("UPDATE workout.engagement_account SET last_seen_at=demo_now WHERE user_id=?", user);
    reminders.tick(user);
    verifyNoInteractions(push);
    db.update("UPDATE workout.engagement_account SET last_seen_at=NULL WHERE user_id=?", user);
    when(push.send(anyString(), anyString(), anyString(), any(), any(), anyBoolean()))
        .thenReturn(new EngagementPushClient.Result(false, false));
    reminders.tick(user);
    reminders.tick(user);
    service.completed(user, monday.plusDays(6));
    assertThat(state().weeks().getFirst().bonusDays()).isZero();
    verify(push, times(1)).send(anyString(), anyString(), anyString(), eq(user), any(), eq(false));
  }

  @Test
  void fourthWeekCreatesPersistedCelebrationOnce() {
    account(monday.minusWeeks(3), monday.plusDays(2));
    for (int i = 3; i >= 1; i--)
      db.update(
          "INSERT INTO workout.engagement_week(user_id,week_start,goal,achieved,settled,streak) VALUES (?,?,3,true,true,?)",
          user,
          monday.minusWeeks(i),
          4 - i);
    for (int i = 0; i < 3; i++) service.completed(user, monday.plusDays(i));
    var s = state();
    assertThat(s.streakWeeks()).isEqualTo(4);
    assertThat(s.celebrations())
        .extracting(WeeklyEngagementService.Notice::kind)
        .containsExactly("STREAK_4");
  }

  @Test
  void tokenOwnershipIsTransferredAndOldAccountCannotRemoveNewOwnersDevice() {
    account(monday, monday);
    String token = "ExpoPushToken[abcdefghijklmnop]";
    service.device(user, token);
    UUID second = UUID.randomUUID();
    db.update(
        "INSERT INTO workout.engagement_account(user_id,joined_on,weekly_goal) VALUES (?,?,3)",
        second,
        monday);
    service.device(second, token);
    service.unregister(user, token);
    assertThat(
            db.queryForObject(
                "SELECT user_id FROM workout.push_device WHERE token=?", UUID.class, token))
        .isEqualTo(second);
  }
}
