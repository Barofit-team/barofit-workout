package com.barofit.workout;

import static com.barofit.workout.WeeklyEngagementPolicy.*;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * Disabled by default. Only explicitly allowlisted test subjects can alter their own engagement
 * data.
 */
@RestController
@RequestMapping("/api/v1/workout-sessions/engagement/demo")
@ConditionalOnProperty(name = "barofit.engagement.demo-enabled", havingValue = "true")
public class EngagementDemoController {
  private final JdbcTemplate db;
  private final WeeklyEngagementService engagement;
  private final EngagementReminderService reminders;
  private final Set<String> allowed;

  public EngagementDemoController(
      JdbcTemplate db,
      WeeklyEngagementService engagement,
      EngagementReminderService reminders,
      @Value("${barofit.engagement.demo-users:}") String users) {
    this.db = db;
    this.engagement = engagement;
    this.reminders = reminders;
    allowed = new HashSet<>(Arrays.asList(users.split(",")));
  }

  private UUID user(Jwt jwt) {
    if (jwt == null || !allowed.contains(jwt.getSubject()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    return UUID.fromString(jwt.getSubject());
  }

  public record Setup(boolean firstWorkout, boolean shields) {}

  @PostMapping("/reset")
  @Transactional
  public WeeklyEngagementService.State reset(
      @AuthenticationPrincipal Jwt jwt, @RequestBody Setup input) {
    UUID user = user(jwt);
    engagement.lock(user);
    var tokens =
        db.query(
            "SELECT token FROM workout.push_device WHERE user_id=?",
            (r, n) -> r.getString(1),
            user);
    db.update("DELETE FROM workout.engagement_account WHERE user_id=?", user);
    LocalDate monday = LocalDate.of(2026, 12, 7);
    LocalDate joined = input.firstWorkout() ? monday : monday.minusWeeks(3);
    db.update(
        "INSERT INTO workout.engagement_account(user_id,joined_on,weekly_goal,demo,demo_now) VALUES (?,?,3,true,?)",
        user,
        joined,
        Timestamp.from(monday.plusDays(5).atTime(21, 59).atZone(SEOUL).toInstant()));
    for (String token : tokens)
      db.update("INSERT INTO workout.push_device(token,user_id) VALUES (?,?)", token, user);
    if (!input.firstWorkout()) {
      for (int i = 3; i >= 1; i--) {
        var week = monday.minusWeeks(i);
        db.update(
            "INSERT INTO workout.engagement_week(user_id,week_start,goal,achieved,settled,streak) VALUES (?,?,3,true,true,?)",
            user,
            week,
            4 - i);
        for (int d = 0; d < 3; d++)
          db.update(
              "INSERT INTO workout.engagement_day(user_id,workout_date) VALUES (?,?)",
              user,
              week.plusDays(d));
      }
      db.update(
          "INSERT INTO workout.engagement_day(user_id,workout_date) VALUES (?,?)", user, monday);
    }
    if (input.shields())
      db.update(
          "INSERT INTO workout.shield_ledger(id,user_id,event_key,delta) VALUES (?,?,'DEMO_INITIAL',1)",
          UUID.randomUUID(),
          user);
    engagement.reconcile(user);
    return engagement.state(user);
  }

  public record Advance(Instant now, Boolean absent) {}

  @PostMapping("/time")
  @Transactional
  public WeeklyEngagementService.State time(
      @AuthenticationPrincipal Jwt jwt, @RequestBody Advance input) {
    UUID user = user(jwt);
    engagement.lock(user);
    if (input.now() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    var old = engagement.now(user);
    if (input.now().isBefore(old) || input.now().isAfter(old.plus(Duration.ofDays(35))))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    if (db.update(
            "UPDATE workout.engagement_account SET demo_now=? WHERE user_id=? AND demo=true",
            Timestamp.from(input.now()),
            user)
        != 1) throw new ResponseStatusException(HttpStatus.CONFLICT);
    if (Boolean.TRUE.equals(input.absent()))
      db.update(
          "UPDATE workout.engagement_account SET last_seen_at=NULL WHERE user_id=? AND demo=true",
          user);
    reminders.tick(user);
    return engagement.state(user);
  }

  @PostMapping("/complete")
  @Transactional
  public WeeklyEngagementService.State complete(@AuthenticationPrincipal Jwt jwt) {
    UUID user = user(jwt);
    engagement.lock(user);
    if (db.queryForObject(
            "SELECT count(*) FROM workout.engagement_account WHERE user_id=? AND demo=true",
            Integer.class,
            user)
        != 1) throw new ResponseStatusException(HttpStatus.CONFLICT);
    engagement.completed(user, engagement.today(user));
    return engagement.state(user);
  }
}
