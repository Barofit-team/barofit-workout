package com.barofit.workout;

import static org.assertj.core.api.Assertions.*;

import java.time.*;
import org.junit.jupiter.api.Test;

class WeeklyEngagementPolicyTest {
  @Test
  void koreaWeekBoundaryAndLeapDay() {
    assertThat(WeeklyEngagementPolicy.monday(LocalDate.of(2028, 2, 29)))
        .isEqualTo(LocalDate.of(2028, 2, 28));
    assertThat(WeeklyEngagementPolicy.monday(LocalDate.of(2026, 12, 13)))
        .isEqualTo(LocalDate.of(2026, 12, 7));
  }

  @Test
  void protectionRequiresExactlyOneMissingAndBalance() {
    assertThat(WeeklyEngagementPolicy.protect(3, 2, 0, 1)).isTrue();
    assertThat(WeeklyEngagementPolicy.protect(3, 1, 1, 1)).isTrue();
    assertThat(WeeklyEngagementPolicy.protect(3, 1, 0, 1)).isFalse();
    assertThat(WeeklyEngagementPolicy.protect(3, 2, 0, 0)).isFalse();
    assertThat(WeeklyEngagementPolicy.protect(3, 3, 0, 1)).isFalse();
  }

  @Test
  void weekendOfferRequiresGoalThreeOneActualDayAndNoVisit() {
    LocalDate sat = LocalDate.of(2026, 12, 12);
    assertThat(WeeklyEngagementPolicy.weekendOffer(sat, 22, 3, 1, false)).isTrue();
    assertThat(WeeklyEngagementPolicy.weekendOffer(sat, 21, 3, 1, false)).isFalse();
    assertThat(WeeklyEngagementPolicy.weekendOffer(sat, 22, 4, 1, false)).isFalse();
    assertThat(WeeklyEngagementPolicy.weekendOffer(sat, 22, 3, 2, false)).isFalse();
    assertThat(WeeklyEngagementPolicy.weekendOffer(sat, 22, 3, 1, true)).isFalse();
    assertThat(WeeklyEngagementPolicy.weekendOffer(sat.minusDays(1), 22, 3, 1, false)).isFalse();
  }
}
