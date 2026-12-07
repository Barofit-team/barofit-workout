package com.barofit.workout;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class CoachingMessageCatalogTest {
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void sameAssessmentCodeProducesDifferentStyleText() {
    var event = json.readTree("{\"feedbackCode\":\"KNEE_IN\"}");
    var snapshot = json.readTree("{}");
    String friendly =
        CoachingMessageCatalog.text(CoachingStyle.FRIENDLY, "REP_FEEDBACK", event, snapshot);
    String calm = CoachingMessageCatalog.text(CoachingStyle.CALM, "REP_FEEDBACK", event, snapshot);
    String sparta =
        CoachingMessageCatalog.text(CoachingStyle.SPARTA, "REP_FEEDBACK", event, snapshot);
    String analytical =
        CoachingMessageCatalog.text(CoachingStyle.ANALYTICAL, "REP_FEEDBACK", event, snapshot);
    assertThat(friendly).contains("무릎", "발끝");
    assertThat(calm).contains("무릎", "발끝");
    assertThat(sparta).contains("무릎", "발끝");
    assertThat(analytical).contains("무릎", "발끝");
    assertThat(new java.util.HashSet<>(List.of(friendly, calm, sparta, analytical))).hasSize(4);
    assertThat(CoachingMessageCatalog.text(CoachingStyle.CALM, "SET_FEEDBACK", event, snapshot))
        .startsWith("한 세트를 마쳤습니다.");
    assertThat(
            CoachingMessageCatalog.text(
                CoachingStyle.CALM,
                "REP_FEEDBACK",
                json.readTree("{\"feedbackCode\":\"UNKNOWN\"}"),
                snapshot))
        .isNull();
  }

  @Test
  void allPoseAnalyzerCodesHaveFindingAndStyleTexts() {
    List<String> poseCodes =
        List.of(
            "HIP_DROP",
            "HIP_RAISE",
            "HIP_HIGH",
            "ELBOW_SHALLOW",
            "CHEST_RANGE_LOW",
            "HAND_TOWARD_HEAD",
            "HAND_TOWARD_HIP",
            "RETURN_INCOMPLETE",
            "SHOULDER_ELBOW_OFFSET",
            "KNEE_BENT",
            "SQUAT_SHALLOW",
            "TRUNK_LEAN",
            "LUNGE_RANGE",
            "LUNGE_TRUNK",
            "SPLIT_SQUAT_RANGE",
            "SPLIT_SQUAT_TRUNK",
            "BULGARIAN_SPLIT_SQUAT_RANGE",
            "BULGARIAN_SPLIT_SQUAT_TRUNK",
            "STANDING_CALF_RAISE_RANGE",
            "STANDING_CALF_RAISE_KNEE_EXTENSION",
            "SIDE_LYING_LEG_RAISE_RANGE",
            "SIDE_LYING_LEG_RAISE_KNEE_EXTENSION",
            "INCLINE_PUSHUP_RANGE",
            "INCLINE_PUSHUP_BODY_LINE",
            "DEAD_BUG_RANGE",
            "DEAD_BUG_OPPOSITE_ARM",
            "ARMS_LOW",
            "LEGS_NARROW",
            "ARMS_LEGS_ASYNC",
            "TORSO_LEAN",
            "HIP_LIFT_LOW",
            "FOOT_POSITION_OFFSET",
            "LOWERING_FAST",
            "ELBOW_BENT",
            "MOVEMENT_FAST",
            "PIKE_HIPS_LOW",
            "HEAD_PATH_BACK",
            "PRESS_OUT",
            "HIPS_HIGH",
            "LEFT_LEG_HIGH",
            "RIGHT_LEG_HIGH",
            "LEFT_KNEE_BENT",
            "RIGHT_KNEE_BENT",
            "LEFT_ARM_HIGH",
            "RIGHT_ARM_HIGH",
            "LEFT_ARM_LOW",
            "RIGHT_ARM_LOW",
            "LEFT_ELBOW_BENT",
            "RIGHT_ELBOW_BENT",
            "LEFT_HAND_ALIGNMENT",
            "RIGHT_HAND_ALIGNMENT",
            "LEFT_SUPPORT_KNEE_ALIGNMENT",
            "RIGHT_SUPPORT_KNEE_ALIGNMENT",
            "SAME_SIDE_PAIR",
            "BODY_MOVEMENT",
            "ELBOW_FLARE",
            "SHALLOW_RANGE",
            "KNEE_IN",
            "GOOD_FORM");
    var snapshot = json.readTree("{}");
    for (String code : poseCodes) {
      assertThat(CoachingMessageCatalog.finding(code)).as("finding for %s", code).isNotBlank();
      var event = json.readTree("{\"feedbackCode\":\"" + code + "\"}");
      for (CoachingStyle style : CoachingStyle.values()) {
        assertThat(CoachingMessageCatalog.text(style, "REP_FEEDBACK", event, snapshot))
            .as("REP_FEEDBACK text for %s / %s", code, style)
            .isNotBlank();
      }
    }
    var map = CoachingMessageCatalog.feedbackMessages(CoachingStyle.CALM);
    assertThat(map)
        .containsKeys(
            "HIP_DROP", "HIP_RAISE", "HIP_HIGH", "SQUAT_SHALLOW", "TRUNK_LEAN", "LEFT_LEG_HIGH");
    assertThat(map).doesNotContainKey("GOOD_FORM");
  }

  @Test
  void validatedErrorCountsFiltersNormalizesAndSortsByFrequency() {
    var message =
        json.readTree(
            """
            {
              "errorCounts": {
                "TRUNK_LEAN": 2,
                "HIP_HIGH": 4,
                "HIP_RAISE": 1,
                "UNKNOWN_CODE": 9,
                "GOOD_FORM": 10,
                "SQUAT_SHALLOW": 5,
                "KNEE_BENT": 0
              }
            }
            """);
    var counts = CoachingMessageCatalog.validatedErrorCounts(message);
    assertThat(counts)
        .containsExactly(
            java.util.Map.entry("HIP_RAISE", 5),
            java.util.Map.entry("SQUAT_SHALLOW", 5),
            java.util.Map.entry("TRUNK_LEAN", 2));
    assertThat(CoachingMessageCatalog.primaryFeedbackCode(message)).isEqualTo("HIP_RAISE");
  }

  @Test
  void introUsesTrustedSnapshotAndAddsStyle() {
    var snapshot =
        json.readTree(
            """
            {"exercises":[{"exerciseId":"push-up","name":"푸시업","introTtsText":"손을 어깨 너비로 짚으세요."}]}
            """);
    var event = json.readTree("{\"exerciseId\":\"push-up\"}");
    assertThat(
            CoachingMessageCatalog.text(CoachingStyle.FRIENDLY, "EXERCISE_START", event, snapshot))
        .contains("지금 운동을 시작할게요", "손을 어깨 너비로 짚으세요");
    assertThat(CoachingMessageCatalog.text(CoachingStyle.SPARTA, "EXERCISE_START", event, snapshot))
        .contains("자세를 잡으세요", "손을 어깨 너비로 짚으세요");
    assertThat(CoachingMessageCatalog.exerciseName("pushup", snapshot)).isEqualTo("푸시업");
    assertThat(
            CoachingMessageCatalog.text(
                CoachingStyle.CALM,
                "EXERCISE_START",
                json.readTree("{\"exerciseId\":\"unknown\"}"),
                snapshot))
        .isNull();
  }
}
