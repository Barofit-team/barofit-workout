package com.barofit.workout;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class CoachingMessageCatalogTest {
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void assessmentCodeProducesSingleCalmText() {
    var event = json.readTree("{\"feedbackCode\":\"KNEE_IN\"}");
    var snapshot = json.readTree("{}");
    assertThat(CoachingMessageCatalog.text("REP_FEEDBACK", event, snapshot)).contains("무릎", "발끝");
    assertThat(CoachingMessageCatalog.text("SET_FEEDBACK", event, snapshot))
        .startsWith("한 세트를 마쳤습니다.");
    assertThat(
            CoachingMessageCatalog.text(
                "REP_FEEDBACK", json.readTree("{\"feedbackCode\":\"UNKNOWN\"}"), snapshot))
        .isNull();
    assertThat(CoachingMessageCatalog.text("WORKOUT_START", event, snapshot)).isNull();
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
      assertThat(CoachingMessageCatalog.text("REP_FEEDBACK", event, snapshot))
          .as("REP_FEEDBACK text for %s", code)
          .isNotBlank();
    }
    var map = CoachingMessageCatalog.feedbackMessages();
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
  void introUsesTrustedSnapshotAndInsertsDirectionAfterOpening() {
    var snapshot =
        json.readTree(
            """
            {"exercises":[
              {"exerciseId":"push-up","name":"푸시업","introTtsText":"손을 어깨 너비로 짚으세요."},
              {"exerciseId":"squat","name":"스쿼트","introTtsText":"스쿼트를 시작할게요. 발을 어깨너비로 벌려 주세요."},
              {"exerciseId":"jumping-jack","name":"점핑잭","introTtsText":"점핑잭 운동을 시작할게요. 양팔을 벌리며 점프하세요."}
            ]}
            """);
    assertThat(
            CoachingMessageCatalog.text(
                "EXERCISE_START",
                json.readTree("{\"exerciseId\":\"push-up\",\"bodyView\":\"side\"}"),
                snapshot))
        .isEqualTo("푸시업을 시작할게요. 측면을 바라봐 주세요. 손을 어깨 너비로 짚으세요.");
    assertThat(
            CoachingMessageCatalog.text(
                "EXERCISE_START",
                json.readTree("{\"exerciseId\":\"squat\",\"bodyView\":\"side\"}"),
                snapshot))
        .isEqualTo("스쿼트를 시작할게요. 측면을 바라봐 주세요. 발을 어깨너비로 벌려 주세요.");
    assertThat(
            CoachingMessageCatalog.text(
                "EXERCISE_START",
                json.readTree("{\"exerciseId\":\"jumping-jack\",\"bodyView\":\"front\"}"),
                snapshot))
        .isEqualTo("점핑잭 운동을 시작할게요. 정면을 바라봐 주세요. 양팔을 벌리며 점프하세요.");
    assertThat(
            CoachingMessageCatalog.text(
                "EXERCISE_START", json.readTree("{\"exerciseId\":\"squat\"}"), snapshot))
        .isEqualTo("스쿼트를 시작할게요. 발을 어깨너비로 벌려 주세요.");
    assertThat(CoachingMessageCatalog.exerciseName("pushup", snapshot)).isEqualTo("푸시업");
    assertThat(
            CoachingMessageCatalog.text(
                "EXERCISE_START", json.readTree("{\"exerciseId\":\"unknown\"}"), snapshot))
        .isNull();
  }
}
