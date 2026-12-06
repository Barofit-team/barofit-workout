package com.barofit.workout;

import java.time.*;
import java.time.temporal.TemporalAdjusters;

/** Calendar and reward rules have no dependency on device time, session count or XP. */
public final class WeeklyEngagementPolicy {
  public static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

  private WeeklyEngagementPolicy() {}

  public static LocalDate monday(LocalDate date) {
    return date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
  }

  public static boolean protect(int goal, int actualDays, int bonus, int shields) {
    return goal - actualDays - bonus == 1 && shields > 0;
  }

  public static boolean weekendOffer(
      LocalDate date, int hour, int goal, int actualDays, boolean visited) {
    return hour >= 22
        && goal == 3
        && actualDays == 1
        && !visited
        && (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY);
  }
}
