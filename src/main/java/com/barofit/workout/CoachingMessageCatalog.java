package com.barofit.workout;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** 판정 코드는 유지하고 사용자에게 읽어 줄 문장만 온보딩 스타일에 맞게 선택한다. */
public final class CoachingMessageCatalog {
  private static final int MAX_SET_ERROR_CODES = 5;
  private static final int MAX_ERROR_COUNT = 1000;

  private record FeedbackSpec(
      String finding, String friendly, String calm, String sparta, String analytical) {
    String text(CoachingStyle style) {
      return switch (style) {
        case FRIENDLY -> friendly;
        case CALM -> calm;
        case SPARTA -> sparta;
        case ANALYTICAL -> analytical;
      };
    }
  }

  private static final Map<String, FeedbackSpec> SPECS = buildSpecs();

  private CoachingMessageCatalog() {}

  /** 분석기별 별칭 코드를 표준 코드로 정규화한다. */
  public static String normalizeCode(String code) {
    if (code == null || code.isBlank()) return "";
    String trimmed = code.trim();
    if ("HIP_HIGH".equals(trimmed)) return "HIP_RAISE";
    return trimmed;
  }

  /** LLM에는 기기 자유 텍스트 대신 서버에서 정의한 판정 의미만 전달한다. */
  public static String finding(String code) {
    FeedbackSpec spec = SPECS.get(normalizeCode(code));
    return spec == null ? null : spec.finding();
  }

  /** AUTH_OK로 클라이언트에 전달할 오류 코드별 기본 교정 문구 맵(GOOD_FORM 제외). */
  public static Map<String, String> feedbackMessages(CoachingStyle style) {
    CoachingStyle resolved = style == null ? CoachingStyle.CALM : style;
    Map<String, String> messages = new LinkedHashMap<>();
    for (Map.Entry<String, FeedbackSpec> entry : SPECS.entrySet()) {
      if ("GOOD_FORM".equals(entry.getKey())) continue;
      messages.put(entry.getKey(), entry.getValue().text(resolved));
    }
    String hipRaise = messages.get("HIP_RAISE");
    if (hipRaise != null) messages.put("HIP_HIGH", hipRaise);
    return Map.copyOf(messages);
  }

  /** 메시지에서 검증된 대표 판정 코드를 고른다(feedbackCode 우선, 없으면 errorCounts 최빈 코드). */
  public static String primaryFeedbackCode(JsonNode message) {
    String direct = normalizeCode(message.path("feedbackCode").asText(""));
    if (SPECS.containsKey(direct)) return direct;
    Map<String, Integer> counts = validatedErrorCounts(message);
    return counts.isEmpty() ? null : counts.keySet().iterator().next();
  }

  /** errorCounts에서 서버가 지원하는 오류 코드만 추려 빈도 내림차순(상위 5개)으로 반환한다. */
  public static Map<String, Integer> validatedErrorCounts(JsonNode message) {
    JsonNode raw = message.path("errorCounts");
    if (!raw.isObject()) return Map.of();
    Map<String, Integer> merged = new LinkedHashMap<>();
    raw.forEachEntry((key, value) -> {
      String normalized = normalizeCode(key);
      if ("GOOD_FORM".equals(normalized) || !SPECS.containsKey(normalized)) return;
      if (!value.isInt()) return;
      int count = value.asInt();
      if (count <= 0 || count > MAX_ERROR_COUNT) return;
      merged.merge(normalized, count, (a, b) -> Math.min(MAX_ERROR_COUNT, a + b));
    });
    if (merged.isEmpty()) return Map.of();
    Map<String, Integer> sorted = new LinkedHashMap<>();
    merged.entrySet().stream()
        .sorted(
            Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                .reversed()
                .thenComparing(Map.Entry::getKey))
        .limit(MAX_SET_ERROR_CODES)
        .forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
    return sorted;
  }

  /** 신뢰할 수 있는 루틴 스냅샷에서 종목명을 조회한다. */
  public static String exerciseName(String exerciseId, JsonNode snapshot) {
    if (exerciseId == null || exerciseId.isBlank() || snapshot == null) return null;
    String normalized = "pushup".equals(exerciseId) ? "push-up" : exerciseId;
    for (JsonNode exercise : snapshot.path("exercises")) {
      String id = exercise.path("exerciseId").asText("");
      if (!normalized.equals(id) && !exerciseId.equals(id)) continue;
      String name = exercise.path("name").asText("").trim();
      if (!name.isBlank()) return name;
    }
    return null;
  }

  public static String text(
      CoachingStyle style, String event, JsonNode message, JsonNode snapshot) {
    return switch (event) {
      case "WORKOUT_START" ->
          switch (style) {
            case FRIENDLY -> "좋아요! 오늘 운동을 함께 시작해 볼까요? 준비 자세를 확인해 주세요.";
            case CALM -> "운동을 시작합니다. 준비 자세를 확인해 주세요.";
            case SPARTA -> "운동 시작! 준비 자세를 잡고 집중하세요.";
            case ANALYTICAL -> "운동을 시작합니다. 첫 동작의 자세와 목표를 확인하세요.";
          };
      case "EXERCISE_START" -> exerciseIntro(style, message.path("exerciseId").asText(), snapshot);
      case "REP_FEEDBACK" -> feedback(style, message.path("feedbackCode").asText());
      case "SET_FEEDBACK" -> setFeedback(style, primaryFeedbackCode(message));
      case "WORKOUT_FINISH" ->
          switch (style) {
            case FRIENDLY -> "오늘 운동 끝! 정말 수고했어요.";
            case CALM -> "오늘 운동을 마쳤습니다. 수고하셨습니다.";
            case SPARTA -> "오늘 운동 완료! 끝까지 해냈습니다.";
            case ANALYTICAL -> "오늘 운동을 마쳤습니다. 수행 기록을 확인해 보세요.";
          };
      default -> null;
    };
  }

  private static String exerciseIntro(CoachingStyle style, String exerciseId, JsonNode snapshot) {
    if (exerciseId.equals("pushup")) exerciseId = "push-up";
    for (JsonNode exercise : snapshot.path("exercises")) {
      if (!exerciseId.equals(exercise.path("exerciseId").asText())) continue;
      String intro = exercise.path("introTtsText").asText("");
      if (intro.isBlank()) return null;
      String prefix =
          switch (style) {
            case FRIENDLY -> "좋아요, 지금 운동을 시작할게요. ";
            case CALM -> "지금 운동을 시작합니다. ";
            case SPARTA -> "운동 시작! 자세를 잡으세요. ";
            case ANALYTICAL -> "운동을 시작합니다. 수행 자세를 확인하세요. ";
          };
      String text = prefix + intro;
      return text.substring(0, Math.min(text.length(), 300));
    }
    return null;
  }

  private static String setFeedback(CoachingStyle style, String code) {
    String completion =
        switch (style) {
          case FRIENDLY -> "좋아요! 한 세트 끝냈어요. ";
          case CALM -> "한 세트를 마쳤습니다. ";
          case SPARTA -> "한 세트 완료! ";
          case ANALYTICAL -> "한 세트를 완료했습니다. ";
        };
    String normalized = normalizeCode(code);
    String correction = feedback(style, normalized);
    if (correction == null || "GOOD_FORM".equals(normalized)) return completion.trim();
    return completion + correction;
  }

  private static String feedback(CoachingStyle style, String code) {
    FeedbackSpec spec = SPECS.get(normalizeCode(code));
    return spec == null ? null : spec.text(style);
  }

  private static void put(
      Map<String, FeedbackSpec> map,
      String code,
      String finding,
      String friendly,
      String calm,
      String sparta,
      String analytical) {
    map.put(code, new FeedbackSpec(finding, friendly, calm, sparta, analytical));
  }

  /** 코칭 스타일 폐기 이후 추가된 코드는 전역 기본 스타일(CALM) 단일 문구로 관리한다. */
  private static void put(
      Map<String, FeedbackSpec> map, String code, String finding, String defaultText) {
    map.put(code, new FeedbackSpec(finding, defaultText, defaultText, defaultText, defaultText));
  }

  private static Map<String, FeedbackSpec> buildSpecs() {
    Map<String, FeedbackSpec> m = new LinkedHashMap<>();

    // Legacy / Core catalog codes (기존 4스타일 계약 호환 유지)
    put(
        m,
        "HIP_DROP",
        "골반이 아래로 처짐. 몸통 정렬 유지 안내",
        "골반이 조금 내려갔어요. 몸통을 곧게 유지해 볼까요?",
        "골반이 아래로 처졌어요. 몸통을 곧게 유지해 주세요.",
        "골반을 올리세요. 몸통을 곧게 유지하세요!",
        "골반 처짐이 감지됐습니다. 어깨부터 발목까지 정렬을 유지하세요.");
    put(
        m,
        "ELBOW_FLARE",
        "팔꿈치가 바깥으로 벌어짐. 몸통 가까이 유지 안내",
        "팔꿈치를 몸통 가까이 두면 더 좋아요.",
        "팔꿈치를 몸통 가까이 유지해 주세요.",
        "팔꿈치를 벌리지 마세요. 몸통 가까이!",
        "팔꿈치 벌어짐이 감지됐습니다. 팔꿈치를 몸통 가까이 유지하세요.");
    put(
        m,
        "SHALLOW_RANGE",
        "동작 범위가 얕음. 가능한 범위에서 조금 더 깊게 움직이도록 안내",
        "좋아요. 동작 범위를 조금만 더 넓혀 볼까요?",
        "조금 더 깊게 움직여 주세요.",
        "동작이 얕습니다. 조금 더 깊게!",
        "동작 범위가 짧게 감지됐습니다. 가능한 범위에서 조금 더 깊게 움직이세요.");
    put(
        m,
        "KNEE_IN",
        "무릎이 안쪽으로 모임. 무릎을 발끝 방향에 맞추도록 안내",
        "무릎이 안쪽으로 모이고 있어요. 발끝 방향에 맞춰 볼까요?",
        "무릎이 안쪽으로 모이고 있어요. 발끝과 같은 방향으로 맞춰 주세요.",
        "무릎 방향을 바로잡으세요. 발끝과 같은 방향으로!",
        "무릎 안쪽 이동이 감지됐습니다. 무릎과 발끝 방향을 맞추세요.");
    put(
        m,
        "GOOD_FORM",
        "자세가 안정적임. 현재 자세 유지 격려",
        "좋아요! 지금 자세를 유지해요.",
        "좋습니다. 지금 자세를 유지해 주세요.",
        "좋습니다! 이 자세를 유지하세요.",
        "현재 자세가 안정적입니다. 같은 정렬을 유지하세요.");

    // Pushup / Plank / Side Plank
    put(m, "HIP_RAISE", "골반이 위로 너무 들림. 몸을 일직선으로 유지 안내", "골반이 너무 올라가지 않게 몸을 일직선으로 맞춰 주세요.");
    put(m, "ELBOW_SHALLOW", "팔꿈치 굽힘 깊이가 얕음. 가능한 범위에서 더 깊게 내려가도록 안내", "가능한 범위에서 팔꿈치를 조금 더 굽혀 주세요.");
    put(m, "CHEST_RANGE_LOW", "상체 가동 범위가 얕음. 가슴을 바닥 가까이 더 내리도록 안내", "가능한 범위에서 상체를 조금 더 움직여 주세요.");
    put(m, "HAND_TOWARD_HEAD", "손 위치가 머리 쪽으로 치우침. 어깨 아래로 위치 조정 안내", "손 위치를 어깨 아래로 맞춰 주세요.");
    put(m, "HAND_TOWARD_HIP", "손 위치가 골반 쪽으로 내려감. 어깨 라인에 맞추도록 안내", "손 위치를 어깨 라인에 맞춰 주세요.");
    put(m, "RETURN_INCOMPLETE", "시작 자세까지 복귀가 덜 됨. 끝까지 밀어 올려 복귀 안내", "시작 자세까지 끝까지 복귀해 주세요.");
    put(m, "SHOULDER_ELBOW_OFFSET", "어깨와 팔꿈치 정렬이 어긋남. 어깨 아래 팔꿈치 배치 안내", "어깨 바로 아래에 팔꿈치를 정렬해 주세요.");
    put(m, "KNEE_BENT", "무릎이 구부러짐. 다리를 곧게 펴도록 안내", "무릎이 구부러지지 않도록 다리를 곧게 펴 주세요.");

    // Squat / Cycles lower body
    put(m, "SQUAT_SHALLOW", "스쿼트 깊이가 얕음. 의자에 앉듯 조금 더 깊게 앉도록 안내", "가능한 범위에서 조금 더 깊게 움직여 주세요.");
    put(m, "TRUNK_LEAN", "상체가 앞으로 쏠림. 가슴을 펴고 상체 균형 유지 안내", "상체가 앞으로 쏠렸어요. 가슴을 펴고 균형을 잡아 주세요.");
    put(m, "LUNGE_RANGE", "런지 깊이가 얕음. 무릎을 조금 더 굽혀 내려가도록 안내", "무릎을 조금 더 굽혀 깊게 내려가 주세요.");
    put(m, "LUNGE_TRUNK", "런지 중 상체가 앞으로 쏠림. 허리를 세우고 중심 유지 안내", "허리를 세우고 상체 중심을 유지해 주세요.");
    put(
        m,
        "SPLIT_SQUAT_RANGE",
        "스플릿 스쿼트 깊이가 얕음. 조금 더 깊게 내려가도록 안내",
        "내려가는 깊이가 얕아요. 조금 더 깊게 내려가 주세요.");
    put(
        m,
        "SPLIT_SQUAT_TRUNK",
        "스플릿 스쿼트 중 상체가 앞으로 기울어짐. 몸통을 곧게 세우도록 안내",
        "상체가 기울지 않도록 몸통을 곧게 세워 주세요.");
    put(
        m,
        "BULGARIAN_SPLIT_SQUAT_RANGE",
        "불가리안 스플릿 스쿼트 깊이가 얕음. 조금 더 깊게 내려가도록 안내",
        "내려가는 깊이가 얕아요. 조금 더 깊게 내려가 주세요.");
    put(
        m,
        "BULGARIAN_SPLIT_SQUAT_TRUNK",
        "불가리안 스플릿 스쿼트 중 상체가 앞으로 쏠림. 허리를 펴도록 안내",
        "허리를 곧게 펴고 상체 균형을 유지해 주세요.");
    put(
        m,
        "STANDING_CALF_RAISE_RANGE",
        "카프 레이즈 높이가 낮음. 발뒤꿈치를 조금 더 높이 들도록 안내",
        "발뒤꿈치를 조금 더 높이 들어 올려 주세요.");
    put(
        m,
        "STANDING_CALF_RAISE_KNEE_EXTENSION",
        "카프 레이즈 중 무릎이 굽혀짐. 무릎을 곧게 편 상태 유지 안내",
        "무릎을 곧게 편 상태에서 들어 올려 주세요.");
    put(
        m,
        "SIDE_LYING_LEG_RAISE_RANGE",
        "사이드 레그레이즈 높이가 낮음. 다리를 조금 더 높이 들도록 안내",
        "다리를 조금 더 높이 들어 올려 주세요.");
    put(
        m,
        "SIDE_LYING_LEG_RAISE_KNEE_EXTENSION",
        "사이드 레그레이즈 중 무릎이 굽혀짐. 다리를 길게 뻗도록 안내",
        "무릎이 구부러지지 않게 다리를 길게 뻗어 주세요.");

    // Incline Pushup / Dead Bug
    put(
        m,
        "INCLINE_PUSHUP_RANGE",
        "인클라인 푸시업 깊이가 얕음. 팔꿈치를 더 굽혀 상체를 내리도록 안내",
        "팔꿈치를 더 굽혀 상체를 충분히 내려 주세요.");
    put(
        m,
        "INCLINE_PUSHUP_BODY_LINE",
        "인클라인 푸시업 중 몸통 정렬이 무너짐. 일직선 유지 안내",
        "머리부터 발끝까지 몸통을 일직선으로 유지해 주세요.");
    put(
        m,
        "DEAD_BUG_RANGE",
        "데드버그 다리 뻗기 범위가 얕음. 다리를 조금 더 넓게 뻗도록 안내",
        "다리를 조금 더 넓게 뻗어 가동 범위를 확보해 주세요.");
    put(
        m,
        "DEAD_BUG_OPPOSITE_ARM",
        "데드버그 반대쪽 팔 뻗기가 부족함. 팔도 함께 끝까지 뻗도록 안내",
        "반대쪽 팔도 함께 끝까지 뻗어 균형을 맞춰 주세요.");

    // Jumping Jack
    put(m, "ARMS_LOW", "팔을 충분히 높이 올리지 못함. 머리 위까지 더 높이 벌려 올리도록 안내", "팔을 머리 위까지 더 높이 벌려 올려 주세요.");
    put(m, "LEGS_NARROW", "다리 벌림 폭이 좁음. 어깨너비보다 조금 더 넓게 벌리도록 안내", "다리를 어깨너비보다 조금 더 넓게 벌려 주세요.");
    put(m, "ARMS_LEGS_ASYNC", "팔과 다리의 박자가 맞지 않음. 동시에 움직이도록 안내", "팔과 다리의 움직임 박자를 함께 맞춰 주세요.");
    put(m, "TORSO_LEAN", "점프 중 상체가 흔들림. 몸통을 곧게 세우도록 안내", "점프할 때 상체가 흔들리지 않도록 몸통을 세워 주세요.");

    // Glute Bridge
    put(m, "HIP_LIFT_LOW", "골반 들어 올림 높이가 낮음. 골반을 조금 더 높이 들도록 안내", "골반을 조금 더 높이 들어 엉덩이에 힘을 주세요.");
    put(
        m,
        "FOOT_POSITION_OFFSET",
        "발 위치가 기준에서 벗어남. 엉덩이 가까이 편안한 너비로 조정 안내",
        "발 위치를 엉덩이 가까이 편안한 너비로 맞춰 주세요.");
    put(m, "LOWERING_FAST", "내려오는 속도가 너무 빠름. 천천히 버티며 내려오도록 안내", "내려올 때 천천히 버티며 속도를 조절해 주세요.");

    // Superman
    put(m, "ELBOW_BENT", "팔꿈치가 구부러짐. 팔을 길게 뻗도록 안내", "팔꿈치가 구부러지지 않도록 팔을 길게 뻗어 주세요.");
    put(m, "MOVEMENT_FAST", "동작 속도가 너무 빠름. 반동 없이 천천히 들어 올리고 버티도록 안내", "반동 없이 천천히 들어 올리고 버텨 주세요.");

    // Pike Pushup
    put(
        m,
        "PIKE_HIPS_LOW",
        "파이크 자세에서 엉덩이가 낮음. 엉덩이를 더 높이 들어 ㅅ자 유지 안내",
        "엉덩이를 더 높이 들어 몸을 ㅅ자 형태로 유지해 주세요.");
    put(
        m,
        "HEAD_PATH_BACK",
        "머리가 손 사이가 아닌 뒤쪽으로 내려감. 손 앞쪽 대각선 경로 안내",
        "머리가 손 앞쪽 대각선 방향으로 내려가도록 맞춰 주세요.");
    put(m, "PRESS_OUT", "팔을 끝까지 밀어 올리지 못함. 시작 자세까지 끝까지 밀어 올리도록 안내", "팔을 끝까지 밀어 올려 시작 자세로 돌아와 주세요.");

    // Mountain Climber
    put(m, "HIPS_HIGH", "엉덩이가 너무 높이 들림. 플랭크 높이를 유지하도록 안내", "엉덩이가 너무 들리지 않도록 플랭크 높이를 유지해 주세요.");

    // Bird Dog (16 codes)
    put(m, "LEFT_LEG_HIGH", "왼쪽 다리가 너무 높이 올라감. 골반 높이에 맞춰 뻗도록 안내", "왼쪽 다리가 너무 높아요. 골반 높이에 맞춰 주세요.");
    put(
        m,
        "RIGHT_LEG_HIGH",
        "오른쪽 다리가 너무 높이 올라감. 골반 높이에 맞춰 뻗도록 안내",
        "오른쪽 다리가 너무 높아요. 골반 높이에 맞춰 주세요.");
    put(m, "LEFT_KNEE_BENT", "왼쪽 다리를 뻗을 때 무릎이 굽혀짐. 왼쪽 무릎을 곧게 펴도록 안내", "왼쪽 다리를 뻗을 때 무릎을 곧게 펴 주세요.");
    put(
        m,
        "RIGHT_KNEE_BENT",
        "오른쪽 다리를 뻗을 때 무릎이 굽혀짐. 오른쪽 무릎을 곧게 펴도록 안내",
        "오른쪽 다리를 뻗을 때 무릎을 곧게 펴 주세요.");
    put(m, "LEFT_ARM_HIGH", "왼쪽 팔이 너무 높이 올라감. 어깨 높이에 맞추도록 안내", "왼쪽 팔이 너무 높아요. 어깨 높이에 맞춰 주세요.");
    put(m, "RIGHT_ARM_HIGH", "오른쪽 팔이 너무 높이 올라감. 어깨 높이에 맞추도록 안내", "오른쪽 팔이 너무 높아요. 어깨 높이에 맞춰 주세요.");
    put(m, "LEFT_ARM_LOW", "왼쪽 팔 높이가 낮음. 어깨 높이까지 조금 더 올리도록 안내", "왼쪽 팔을 어깨 높이까지 조금 더 들어 올려 주세요.");
    put(m, "RIGHT_ARM_LOW", "오른쪽 팔 높이가 낮음. 어깨 높이까지 조금 더 올리도록 안내", "오른쪽 팔을 어깨 높이까지 조금 더 들어 올려 주세요.");
    put(m, "LEFT_ELBOW_BENT", "왼쪽 팔꿈치가 굽혀짐. 왼쪽 팔을 곧게 뻗도록 안내", "왼쪽 팔꿈치를 곧게 펴서 앞으로 뻗어 주세요.");
    put(m, "RIGHT_ELBOW_BENT", "오른쪽 팔꿈치가 굽혀짐. 오른쪽 팔을 곧게 뻗도록 안내", "오른쪽 팔꿈치를 곧게 펴서 앞으로 뻗어 주세요.");
    put(
        m,
        "LEFT_HAND_ALIGNMENT",
        "지지하는 왼손 위치가 어깨 아래에서 벗어남. 어깨 아래 배치 안내",
        "바닥을 짚은 왼손이 어깨 아래에 오도록 맞춰 주세요.");
    put(
        m,
        "RIGHT_HAND_ALIGNMENT",
        "지지하는 오른손 위치가 어깨 아래에서 벗어남. 어깨 아래 배치 안내",
        "바닥을 짚은 오른손이 어깨 아래에 오도록 맞춰 주세요.");
    put(
        m,
        "LEFT_SUPPORT_KNEE_ALIGNMENT",
        "지지하는 왼쪽 무릎 위치가 골반 아래에서 벗어남. 골반 아래 정렬 안내",
        "지지하는 왼쪽 무릎이 골반 아래에 오도록 정렬해 주세요.");
    put(
        m,
        "RIGHT_SUPPORT_KNEE_ALIGNMENT",
        "지지하는 오른쪽 무릎 위치가 골반 아래에서 벗어남. 골반 아래 정렬 안내",
        "지지하는 오른쪽 무릎이 골반 아래에 오도록 정렬해 주세요.");
    put(
        m,
        "SAME_SIDE_PAIR",
        "같은 쪽 팔과 다리를 함께 뻗음. 반대쪽 팔과 다리를 교차로 뻗도록 안내",
        "같은 쪽이 아닌 반대쪽 팔과 다리를 함께 뻗어 주세요.");
    put(
        m,
        "BODY_MOVEMENT",
        "동작 중 몸통이 흔들림. 코어에 힘을 유지해 흔들림 최소화 안내",
        "동작 중 몸통이 흔들리지 않도록 코어에 힘을 유지해 주세요.");

    return Map.copyOf(m);
  }
}
