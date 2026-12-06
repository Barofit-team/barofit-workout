package com.barofit.workout;

import static com.barofit.workout.WeeklyEngagementPolicy.*;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

@Service
public class EngagementReminderService {
  private final JdbcTemplate db;
  private final WeeklyEngagementService engagement;
  private final EngagementPushClient push;
  private final RestClient routine;
  private final String internalToken;
  private final org.springframework.transaction.support.TransactionTemplate deliveryTransaction;

  public EngagementReminderService(
      JdbcTemplate db,
      WeeklyEngagementService engagement,
      EngagementPushClient push,
      org.springframework.transaction.PlatformTransactionManager transactionManager,
      @Value("${barofit.routine.base-url:http://localhost:3005}") String base,
      @Value("${barofit.engagement.internal-token:}") String token) {
    this.db = db;
    this.engagement = engagement;
    this.push = push;
    this.internalToken = token;
    deliveryTransaction =
        new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    deliveryTransaction.setPropagationBehavior(
        org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    var f =
        new JdkClientHttpRequestFactory(
            java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
    f.setReadTimeout(Duration.ofSeconds(3));
    routine = RestClient.builder().baseUrl(base).requestFactory(f).build();
  }

  @Transactional
  public void tick(UUID user) {
    engagement.lock(user);
    engagement.reconcile(user);
    var now = engagement.now(user).atZone(SEOUL);
    var date = now.toLocalDate();
    var account = db.queryForMap("SELECT * FROM workout.engagement_account WHERE user_id=?", user);
    var seen = (Timestamp) account.get("last_seen_at");
    boolean visited = seen != null && seen.toInstant().atZone(SEOUL).toLocalDate().equals(date);
    if (visited) return;
    var state = engagement.state(user);
    var week = state.weeks().getFirst();
    if (weekendOffer(date, now.getHour(), week.weeklyGoal(), week.actualDays(), false)) {
      boolean sunday = date.getDayOfWeek() == DayOfWeek.SUNDAY;
      notify(
          user,
          date,
          sunday ? "SUNDAY_DOUBLE" : "SATURDAY_WARNING",
          sunday ? "오늘 운동하면 주간 목표 두 번 인정!" : "이번 주 목표까지 2일 남았어요",
          sunday ? "오늘 루틴을 완료하면 주간 달성에 보너스 1회를 더해 드려요." : "주 3회 목표까지 2회 남았어요. 오늘 가볍게 시작해 보세요.",
          false);
    }
    if (now.getHour() < 20 || internalToken.isBlank() || week.completedDates().contains(date))
      return;
    JsonNode plan;
    try {
      plan =
          routine
              .get()
              .uri("/internal/engagement-plans/" + user + "/" + date)
              .header("X-Internal-Token", internalToken)
              .retrieve()
              .body(JsonNode.class);
    } catch (Exception unavailable) {
      return;
    }
    if (plan == null || !plan.path("routineId").isTextual()) return;
    if (now.getHour() < 22)
      notify(
          user,
          date,
          "PLAN_20",
          "오늘은 운동 계획이 있는 날이에요",
          plan.path("routineName").asText() + " 루틴을 시작해 볼까요?",
          false);
    else if (plan.path("canPostpone").asBoolean())
      notify(
          user,
          date,
          "PLAN_22",
          "짧게 운동하거나 내일로 미뤄 볼까요?",
          "짧은 루틴을 선택하거나 이번 주 안에서 일정을 미룰 수 있어요.",
          true);
  }

  private void notify(
      UUID user, LocalDate date, String kind, String title, String body, boolean postpone) {
    var devices =
        db.query(
            "SELECT token FROM workout.push_device WHERE user_id=? AND enabled=true ORDER BY updated_at DESC LIMIT 1",
            (r, n) -> r.getString(1),
            user);
    if (devices.isEmpty()) return;
    UUID id = UUID.randomUUID();
    // Persist the claim BEFORE network I/O, independently of settlement rollback or process
    // failure.
    // UNKNOWN is never retried: the provider may have delivered despite a lost acknowledgement.
    Integer claimed =
        deliveryTransaction.execute(status ->
            db.update(
                "INSERT INTO workout.engagement_notification(id,user_id,notification_date,kind,status) VALUES (?,?,?,?,'UNKNOWN') ON CONFLICT DO NOTHING",
                id,
                user,
                date,
                kind));
    if (claimed == null || claimed == 0) return;
    var sentAt = engagement.now(user);
    var result = push.send(devices.getFirst(), title, body, user, id, postpone);
    deliveryTransaction.executeWithoutResult(status -> {
      db.update(
          "UPDATE workout.engagement_notification SET status=?,sent_at=? WHERE id=?",
          result.accepted() ? "SENT" : "UNKNOWN",
          result.accepted() ? Timestamp.from(sentAt) : null,
          id);
      if (result.invalidDevice())
        db.update("UPDATE workout.push_device SET enabled=false WHERE token=?", devices.getFirst());
    });
  }
}
