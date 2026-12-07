package com.barofit.workout;

import static com.barofit.workout.WeeklyEngagementPolicy.*;

import com.barofit.common.error.BusinessException;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WeeklyEngagementService {
  private final JdbcTemplate db;
  private final Clock clock;
  private final EngagementIdentityClient identity;
  private final WeeklyWorkoutProgressService progress;

  public WeeklyEngagementService(
      JdbcTemplate db,
      Clock clock,
      EngagementIdentityClient identity,
      WeeklyWorkoutProgressService progress) {
    this.db = db;
    this.clock = clock;
    this.identity = identity;
    this.progress = progress;
  }

  public record Week(
      LocalDate weekStart,
      int weeklyGoal,
      int actualDays,
      int bonusDays,
      boolean achieved,
      boolean protectedByShield,
      boolean settled,
      int streakWeeks,
      List<LocalDate> completedDates) {}

  public record Ledger(String eventKey, int delta, Instant createdAt) {}

  public record Notice(UUID id, String kind, LocalDate weekStart) {}

  public record State(
      LocalDate asOf,
      int streakWeeks,
      int shields,
      List<Week> weeks,
      List<Ledger> ledger,
      List<Notice> celebrations) {}

  void lock(UUID user) {
    db.queryForObject(
        "SELECT pg_advisory_xact_lock(hashtextextended(?,0))", Object.class, user.toString());
  }

  public Instant now(UUID user) {
    var overrides =
        db.query(
            "SELECT demo_now FROM workout.engagement_account WHERE user_id=? AND demo=true",
            (r, n) -> r.getTimestamp(1),
            user);
    return overrides.isEmpty() || overrides.getFirst() == null
        ? clock.instant()
        : overrides.getFirst().toInstant();
  }

  public LocalDate today(UUID user) {
    return now(user).atZone(SEOUL).toLocalDate();
  }

  @Transactional
  public State visit(UUID user, String token) {
    // Lock first: a goal fetched before waiting could overwrite a newer one.
    lock(user);
    var profile = identity.fetch(user, token);
    db.update(
        "INSERT INTO workout.engagement_account(user_id,joined_on,weekly_goal) VALUES (?,?,?) ON CONFLICT DO NOTHING",
        user,
        profile.joinedOn(),
        profile.goal());
    // Pin weeks up to the current one to the old goal before a changed goal is stored.
    reconcile(user);
    db.update(
        "UPDATE workout.engagement_account SET weekly_goal=?,last_seen_at=? WHERE user_id=?",
        profile.goal(),
        Timestamp.from(now(user)),
        user);
    return state(user);
  }

  @Transactional
  public State read(UUID user, String token) {
    if (db.queryForObject(
            "SELECT count(*) FROM workout.engagement_account WHERE user_id=?", Integer.class, user)
        == 0) return visit(user, token);
    lock(user);
    reconcile(user);
    return state(user);
  }

  /**
   * Called in the session transaction. Absence of enrollment is recovered on next authenticated
   * visit.
   */
  @Transactional
  public void completed(UUID user, LocalDate date) {
    lock(user);
    if (db.queryForObject(
            "SELECT count(*) FROM workout.engagement_account WHERE user_id=?", Integer.class, user)
        == 0) return;
    LocalDate joined =
        db.queryForObject(
                "SELECT joined_on FROM workout.engagement_account WHERE user_id=?",
                java.sql.Date.class,
                user)
            .toLocalDate();
    if (date.isAfter(today(user)) || date.isBefore(joined)) return;
    addDay(user, date);
    reconcile(user);
    var rows =
        db.query(
            "SELECT streak FROM workout.engagement_week WHERE user_id=? AND week_start=? AND achieved=true",
            (r, n) -> r.getInt(1),
            user,
            monday(date));
    if (!rows.isEmpty()
        && monday(date).equals(monday(today(user)))
        && (rows.getFirst() == 1 || rows.getFirst() == 4))
      db.update(
          "INSERT INTO workout.achievement_notice(id,user_id,week_start,kind) VALUES (?,?,?,?) ON CONFLICT DO NOTHING",
          UUID.randomUUID(),
          user,
          monday(date),
          "STREAK_" + rows.getFirst());
  }

  private void addDay(UUID user, LocalDate date) {
    db.update(
        "INSERT INTO workout.engagement_day(user_id,workout_date) VALUES (?,?) ON CONFLICT DO NOTHING",
        user,
        date);
  }

  private int balance(UUID user) {
    return db.queryForObject(
        "SELECT coalesce(sum(delta),0) FROM workout.shield_ledger WHERE user_id=?",
        Integer.class,
        user);
  }

  private void grant(UUID user, String key, int delta) {
    db.update(
        "INSERT INTO workout.shield_ledger(id,user_id,event_key,delta) VALUES (?,?,?,?) ON CONFLICT DO NOTHING",
        UUID.randomUUID(),
        user,
        key,
        delta);
  }

  void reconcile(UUID user) {
    var a = db.queryForMap("SELECT * FROM workout.engagement_account WHERE user_id=?", user);
    LocalDate start = ((java.sql.Date) a.get("joined_on")).toLocalDate();
    LocalDate current = today(user);
    int goal = (Integer) a.get("weekly_goal");
    // Historic dates are imported, but stored weekly goals and settled outcomes never rewritten.
    if (!Boolean.TRUE.equals(a.get("demo")) && !Boolean.TRUE.equals(a.get("history_imported"))) {
      for (LocalDate d : progress.completedDates(user))
        if (!d.isAfter(current) && !d.isBefore(start)) addDay(user, d);
      db.update(
          "UPDATE workout.engagement_account SET history_imported=true WHERE user_id=?", user);
    }
    int streak = 0;
    for (LocalDate week = monday(start); !week.isAfter(monday(current)); week = week.plusWeeks(1)) {
      db.update(
          "INSERT INTO workout.engagement_week(user_id,week_start,goal) VALUES (?,?,?) ON CONFLICT DO NOTHING",
          user,
          week,
          goal);
      var row =
          db.queryForMap(
              "SELECT * FROM workout.engagement_week WHERE user_id=? AND week_start=?", user, week);
      if ((Boolean) row.get("settled")) {
        streak = (Integer) row.get("streak");
        continue;
      }
      List<LocalDate> days = dates(user, week);
      int target = (Integer) row.get("goal");
      int bonus = (Integer) row.get("bonus");
      if (week.equals(monday(start)))
        for (LocalDate d : days) grant(user, "FIRST_WEEK_DAY:" + d, 1);
      // Offer must have actually been accepted by the push provider before the Sunday completion.
      LocalDate sunday = week.plusDays(6);
      Integer offered =
          db.queryForObject(
              "SELECT count(*) FROM workout.engagement_notification WHERE user_id=? AND notification_date=? AND kind='SUNDAY_DOUBLE' AND status='SENT'",
              Integer.class,
              user,
              sunday);
      if (bonus == 0 && offered > 0 && days.contains(sunday)) {
        Integer after =
            db.queryForObject(
                "SELECT count(*) FROM workout.workout_session s WHERE s.user_id=? AND s.status='COMPLETED' AND (s.ended_at AT TIME ZONE 'Asia/Seoul')::date=? AND s.ended_at >= (SELECT sent_at FROM workout.engagement_notification WHERE user_id=? AND notification_date=? AND kind='SUNDAY_DOUBLE')",
                Integer.class,
                user,
                sunday,
                user,
                sunday);
        if (after > 0 || Boolean.TRUE.equals(a.get("demo"))) bonus = 1;
      }
      boolean achieved = days.size() + bonus >= target;
      if (achieved) grant(user, "WEEK_GOAL:" + week, 1);
      boolean ended = week.isBefore(monday(current));
      boolean shield = ended && !achieved && protect(target, days.size(), bonus, balance(user));
      if (shield) grant(user, "WEEK_PROTECTION:" + week, -1);
      if (achieved || shield) streak++;
      else if (ended) streak = 0;
      db.update(
          "UPDATE workout.engagement_week SET bonus=?,achieved=?,protected=?,settled=?,streak=? WHERE user_id=? AND week_start=?",
          bonus,
          achieved,
          shield,
          ended,
          streak,
          user,
          week);
    }
  }

  private List<LocalDate> dates(UUID user, LocalDate week) {
    return db.query(
        "SELECT workout_date FROM workout.engagement_day WHERE user_id=? AND workout_date BETWEEN ? AND ? ORDER BY workout_date",
        (r, n) -> r.getDate(1).toLocalDate(),
        user,
        week,
        week.plusDays(6));
  }

  State state(UUID user) {
    List<Week> weeks =
        db.query(
            "SELECT * FROM workout.engagement_week WHERE user_id=? ORDER BY week_start DESC",
            (r, n) ->
                new Week(
                    r.getDate("week_start").toLocalDate(),
                    r.getInt("goal"),
                    dates(user, r.getDate("week_start").toLocalDate()).size(),
                    r.getInt("bonus"),
                    r.getBoolean("achieved"),
                    r.getBoolean("protected"),
                    r.getBoolean("settled"),
                    r.getInt("streak"),
                    dates(user, r.getDate("week_start").toLocalDate())),
            user);
    List<Ledger> ledger =
        db.query(
            "SELECT * FROM workout.shield_ledger WHERE user_id=? ORDER BY created_at DESC,id",
            (r, n) ->
                new Ledger(
                    r.getString("event_key"),
                    r.getInt("delta"),
                    r.getTimestamp("created_at").toInstant()),
            user);
    List<Notice> notices =
        db.query(
            "SELECT * FROM workout.achievement_notice WHERE user_id=? AND displayed_at IS NULL ORDER BY week_start,id",
            (r, n) ->
                new Notice(
                    (UUID) r.getObject("id"),
                    r.getString("kind"),
                    r.getDate("week_start").toLocalDate()),
            user);
    return new State(
        today(user),
        weeks.isEmpty() ? 0 : weeks.getFirst().streakWeeks(),
        balance(user),
        weeks,
        ledger,
        notices);
  }

  @Transactional
  public boolean claim(UUID user, UUID notice) {
    return db.update(
            "UPDATE workout.achievement_notice SET displayed_at=? WHERE id=? AND user_id=? AND displayed_at IS NULL",
            Timestamp.from(clock.instant()),
            notice,
            user)
        == 1;
  }

  @Transactional
  public void device(UUID user, String token) {
    if (token == null
        || !token.matches("(?:ExponentPushToken|ExpoPushToken)\\[[A-Za-z0-9_-]{10,200}\\]"))
      throw new BusinessException(WorkoutErrorCode.INVALID_WORKOUT, "푸시 토큰이 올바르지 않습니다.");
    db.update(
        "INSERT INTO workout.push_device(token,user_id) VALUES (?,?) ON CONFLICT(token) DO UPDATE SET user_id=excluded.user_id,enabled=true,updated_at=now()",
        token,
        user);
  }

  @Transactional
  public void unregister(UUID user, String token) {
    db.update("DELETE FROM workout.push_device WHERE user_id=? AND token=?", user, token);
  }
}
