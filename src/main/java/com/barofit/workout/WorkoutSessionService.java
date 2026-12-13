package com.barofit.workout;

import com.barofit.common.error.BusinessException;
import com.barofit.workout.WorkoutDtos.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class WorkoutSessionService {
  private static final java.util.regex.Pattern FEEDBACK_CODE =
      java.util.regex.Pattern.compile("[A-Z_]{1,50}");

  private record PreparedSync(String snapshot, String hash) {}

  @org.springframework.beans.factory.annotation.Autowired
  private WeeklyEngagementService engagement;

  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final RoutineSnapshotClient routines;
  private final org.springframework.transaction.support.TransactionTemplate transactions;

  public WorkoutSessionService(
      JdbcTemplate jdbc,
      ObjectMapper json,
      RoutineSnapshotClient routines,
      org.springframework.transaction.PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.json = json;
    this.routines = routines;
    this.transactions =
        new org.springframework.transaction.support.TransactionTemplate(transactionManager);
  }

  public SessionResponse sync(
      UUID userId, UUID sessionId, SyncRequest request, String accessToken) {
    validate(request);
    // JSON encoding and hashing do not need a JDBC connection.
    PreparedSync prepared =
        new PreparedSync(stringify(request.routineSnapshot()), sha256(stringify(request)));
    // Preserve a caller-owned transaction; HTTP controllers use the short transaction path below.
    if (org.springframework.transaction.support.TransactionSynchronizationManager
        .isActualTransactionActive())
      return syncInTransaction(userId, sessionId, request, accessToken, null, prepared);
    boolean existing =
        Boolean.TRUE.equals(
            jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM workout.workout_session WHERE id=?)",
                Boolean.class,
                sessionId));
    // The remote lookup can take seconds. Do not occupy the small JDBC pool while waiting for it.
    JsonNode verifiedSource =
        existing
            ? null
            : routines.fetch(
                request.routineId(), request.routineSnapshot().path("type").asText(), accessToken);
    return transactions.execute(status ->
        syncInTransaction(userId, sessionId, request, accessToken, verifiedSource, prepared));
  }

  private SessionResponse syncInTransaction(
      UUID userId,
      UUID sessionId,
      SyncRequest request,
      String accessToken,
      JsonNode verifiedSource,
      PreparedSync prepared) {
    // Serialize all sessions of one user, including concurrent requests on different nodes.
    jdbc.queryForObject(
        "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class, userId.toString());
    String snapshot = prepared.snapshot();
    String hash = prepared.hash();
    List<Stored> rows =
        jdbc.query(
            """
            SELECT user_id,routine_id,routine_snapshot,revision,payload_hash,status,started_at
            FROM workout.workout_session WHERE id=? FOR UPDATE
            """,
            (rs, n) ->
                new Stored(
                    (UUID) rs.getObject("user_id"),
                    (UUID) rs.getObject("routine_id"),
                    parse(rs.getString("routine_snapshot")),
                    rs.getLong("revision"),
                    rs.getString("payload_hash"),
                    SessionStatus.valueOf(rs.getString("status")),
                    rs.getTimestamp("started_at").toInstant()),
            sessionId);
    int inserted = 0;
    if (rows.isEmpty()) {
      inserted =
          jdbc.update(
              """
              INSERT INTO workout.workout_session(id,user_id,routine_id,routine_snapshot,status,revision,payload_hash,
                  started_at,ended_at,active_duration_seconds,rest_duration_seconds)
              VALUES (?,?,?,?::jsonb,?,?,?,?,?,?,?) ON CONFLICT (id) DO NOTHING
              """,
              sessionId,
              userId,
              request.routineId(),
              snapshot,
              request.status().name(),
              request.revision(),
              hash,
              timestamp(request.startedAt()),
              timestamp(request.endedAt()),
              request.activeDurationSeconds(),
              request.restDurationSeconds());

      // Re-read persisted values for timestamp precision and concurrent UUID collisions.
      rows =
          jdbc.query(
              "SELECT user_id,routine_id,routine_snapshot,revision,payload_hash,status,started_at FROM workout.workout_session WHERE id=? FOR UPDATE",
              (rs, n) ->
                  new Stored(
                      (UUID) rs.getObject("user_id"),
                      (UUID) rs.getObject("routine_id"),
                      parse(rs.getString("routine_snapshot")),
                      rs.getLong("revision"),
                      rs.getString("payload_hash"),
                      SessionStatus.valueOf(rs.getString("status")),
                      rs.getTimestamp("started_at").toInstant()),
              sessionId);
    }
    Stored stored = rows.getFirst();
    if (!stored.userId().equals(userId)) throw notFound();
    if (!stored.routineId().equals(request.routineId())
        || !stored.startedAt().equals(request.startedAt()))
      throw conflict("세션의 원본 루틴과 시작 시각은 변경할 수 없습니다.");
    if (!stored.snapshot().equals(request.routineSnapshot()))
      throw conflict("시작 시점의 루틴 스냅샷은 변경할 수 없습니다.");
    if (inserted == 1) {
      enforceDailyPolicy(userId, sessionId, request);
      JsonNode source =
          verifiedSource != null
              ? verifiedSource
              : routines.fetch(
                  request.routineId(),
                  request.routineSnapshot().path("type").asText(),
                  accessToken);
      if (!sameJsonValue(source, request.routineSnapshot(), true))
        throw conflict("루틴 원본이 변경되었습니다. 최신 루틴을 다시 조회해 주세요.");
      replaceSets(sessionId, request.sets());
      enqueueCompletionIfQualified(sessionId, request);
      recordEngagement(userId, request);
      return savedResponse(userId, sessionId, request);
    }
    if (stored.revision() == request.revision()) {
      if (!stored.hash().equals(hash)) throw conflict("동일 revision에 다른 내용이 전송되었습니다.");
      return get(userId, sessionId);
    }
    if (stored.revision() > request.revision()) throw conflict("오래된 세션 상태입니다.");
    if (stored.status() == SessionStatus.COMPLETED || stored.status() == SessionStatus.ABANDONED)
      throw conflict("종료된 세션은 수정할 수 없습니다.");

    enforceDailyPolicy(userId, sessionId, request);
    jdbc.update(
        """
        UPDATE workout.workout_session SET status=?,revision=?,payload_hash=?,
            ended_at=?,active_duration_seconds=?,rest_duration_seconds=?,updated_at=now() WHERE id=?
        """,
        request.status().name(),
        request.revision(),
        hash,
        timestamp(request.endedAt()),
        request.activeDurationSeconds(),
        request.restDurationSeconds(),
        sessionId);
    replaceSets(sessionId, request.sets());
    enqueueCompletionIfQualified(sessionId, request);
    recordEngagement(userId, request);
    return savedResponse(userId, sessionId, request);
  }

  private SessionResponse savedResponse(UUID userId, UUID sessionId, SyncRequest request) {
    // JDBC writes already validated and persisted every response field. Avoid two read-back
    // queries inside the write transaction for normal millisecond/microsecond HTTP payloads.
    // PostgreSQL rounds finer timestamps, so retain DB read-back for that precision case.
    if (request.startedAt().getNano() % 1000 != 0
        || (request.endedAt() != null && request.endedAt().getNano() % 1000 != 0)
        || request.sets().stream().anyMatch(set -> set.completedAt().getNano() % 1000 != 0))
      return get(userId, sessionId);
    List<SetResult> ordered =
        request.sets().stream()
            .sorted(
                java.util.Comparator.comparing(SetResult::completedAt)
                    .thenComparing(set -> set.routineSetId().toString()))
            .toList();
    return new SessionResponse(
        sessionId,
        request.routineId(),
        request.routineSnapshot(),
        request.status(),
        request.revision(),
        request.startedAt(),
        request.endedAt(),
        request.activeDurationSeconds(),
        ordered,
        request.restDurationSeconds());
  }

  private void recordEngagement(UUID userId, SyncRequest request) {
    if (engagement != null
        && request.status() == SessionStatus.COMPLETED
        && WorkoutCompletionPolicy.qualifies(request.routineSnapshot(), request.sets())) {
      engagement.completed(userId, request.endedAt().atZone(ZoneId.of("Asia/Seoul")).toLocalDate());
    }
  }

  public record DailyState(LocalDate date, boolean completed, UUID activeSessionId) {}

  @Transactional(readOnly = true)
  public DailyState dailyState(UUID userId) {
    LocalDate date = LocalDate.now(ZoneId.of("Asia/Seoul"));
    Instant start = date.atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant();
    Instant end = date.plusDays(1).atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant();
    return jdbc.queryForObject(
        """
        SELECT EXISTS (
          SELECT 1 FROM workout.workout_session
          WHERE user_id=? AND status='COMPLETED' AND ended_at>=? AND ended_at<?
        ) AS completed, (
          SELECT id FROM workout.workout_session
          WHERE user_id=? AND status IN ('ACTIVE','PAUSED')
          ORDER BY started_at DESC LIMIT 1
        ) AS active_session_id
        """,
        (rs, row) ->
            new DailyState(
                date, rs.getBoolean("completed"), (UUID) rs.getObject("active_session_id")),
        userId,
        timestamp(start),
        timestamp(end),
        userId);
  }

  private void enforceDailyPolicy(UUID userId, UUID sessionId, SyncRequest request) {
    // Abandoning an old session must always remain possible to unblock switching.
    if (request.status() == SessionStatus.ABANDONED) return;
    LocalDate date =
        (request.status() == SessionStatus.COMPLETED ? request.endedAt() : request.startedAt())
            .atZone(ZoneId.of("Asia/Seoul"))
            .toLocalDate();
    Instant start = date.atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant();
    Instant end = date.plusDays(1).atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant();
    boolean[] conflicts =
        jdbc.queryForObject(
            """
            SELECT EXISTS (
              SELECT 1 FROM workout.workout_session
              WHERE user_id=? AND id<>? AND status='COMPLETED' AND ended_at>=? AND ended_at<?
            ) AS completed, EXISTS (
              SELECT 1 FROM workout.workout_session
              WHERE user_id=? AND id<>? AND status IN ('ACTIVE','PAUSED')
            ) AS active
            """,
            (rs, row) -> new boolean[] {rs.getBoolean("completed"), rs.getBoolean("active")},
            userId,
            sessionId,
            timestamp(start),
            timestamp(end),
            userId,
            sessionId);
    if (conflicts[0])
      throw new BusinessException(
          WorkoutErrorCode.DAILY_WORKOUT_COMPLETED, "오늘의 루틴을 이미 완료했어요. 다음 운동은 내일 시작할 수 있어요.");
    if (conflicts[1])
      throw new BusinessException(
          WorkoutErrorCode.WORKOUT_ALREADY_IN_PROGRESS, "진행 중인 운동을 먼저 종료한 뒤 다른 루틴을 시작해 주세요.");
  }

  private void enqueueCompletionIfQualified(UUID sessionId, SyncRequest request) {
    if (request.status() == SessionStatus.COMPLETED
        && WorkoutCompletionPolicy.qualifies(request.routineSnapshot(), request.sets())) {
      jdbc.update(
          """
          INSERT INTO workout.analytics_completion_outbox(session_id)
          VALUES (?) ON CONFLICT (session_id) DO NOTHING
          """,
          sessionId);
    }
  }

  private void replaceSets(UUID sessionId, List<SetResult> sets) {
    if (sets.isEmpty()) {
      jdbc.update("DELETE FROM workout.workout_set_result WHERE session_id=?", sessionId);
      return;
    }
    // Preserve snapshot-replacement semantics without rewriting every already-synced result.
    var retained = new java.util.ArrayList<Object>();
    retained.add(sessionId);
    sets.forEach(set -> retained.add(set.routineSetId()));
    jdbc.update(
        "DELETE FROM workout.workout_set_result WHERE session_id=? AND routine_set_id NOT IN ("
            + String.join(",", java.util.Collections.nCopies(sets.size(), "?"))
            + ")",
        retained.toArray());
    List<Object[]> rows =
        sets.stream()
            .map(set ->
                new Object[] {
                  sessionId,
                  set.routineSetId(),
                  set.actualReps(),
                  set.actualDurationSeconds(),
                  stringify(set.feedbackCodes()),
                  stringify(set.errorCounts()),
                  set.feedbackText(),
                  set.modelVersion(),
                  set.referenceModelId(),
                  set.trackingAvailablePct(),
                  timestamp(set.completedAt())
                })
            .toList();
    // One SQL statement for the bounded snapshot instead of one Execute per row.
    // Values remain bound parameters; at most 100 sets / 1100 parameters are accepted.
    String values =
        String.join(
            ",",
            java.util.Collections.nCopies(rows.size(), "(?,?,?,?,?::jsonb,?::jsonb,?,?,?,?,?)"));
    Object[] parameters = rows.stream().flatMap(java.util.Arrays::stream).toArray();
    jdbc.update(
        """
        INSERT INTO workout.workout_set_result AS stored(session_id,routine_set_id,actual_reps,actual_duration_seconds,
            feedback_codes,error_counts,feedback_text,model_version,reference_model_id,tracking_available_pct,completed_at)
        VALUES
        """
            + values
            + """
            ON CONFLICT (session_id,routine_set_id) DO UPDATE SET
              actual_reps=EXCLUDED.actual_reps,actual_duration_seconds=EXCLUDED.actual_duration_seconds,
              feedback_codes=EXCLUDED.feedback_codes,error_counts=EXCLUDED.error_counts,
              feedback_text=EXCLUDED.feedback_text,model_version=EXCLUDED.model_version,
              reference_model_id=EXCLUDED.reference_model_id,tracking_available_pct=EXCLUDED.tracking_available_pct,
              completed_at=EXCLUDED.completed_at
            WHERE (stored.actual_reps,stored.actual_duration_seconds,stored.feedback_codes,stored.error_counts,
              stored.feedback_text,stored.model_version,stored.reference_model_id,stored.tracking_available_pct,stored.completed_at)
              IS DISTINCT FROM (EXCLUDED.actual_reps,EXCLUDED.actual_duration_seconds,EXCLUDED.feedback_codes,
              EXCLUDED.error_counts,EXCLUDED.feedback_text,EXCLUDED.model_version,EXCLUDED.reference_model_id,
              EXCLUDED.tracking_available_pct,EXCLUDED.completed_at)
            """,
        parameters);
  }

  public PlanContext planContext(UUID userId, UUID sessionId) {
    // One atomic owner-filtered lookup. No multi-statement transaction or mutable set results.
    List<String> snapshots =
        jdbc.query(
            "SELECT routine_snapshot FROM workout.workout_session WHERE id=? AND user_id=?",
            (rs, row) -> rs.getString(1),
            sessionId,
            userId);
    if (snapshots.isEmpty()) throw notFound();
    // Parse only after JdbcTemplate has released its connection.
    return new PlanContext(sessionId, parse(snapshots.getFirst()));
  }

  @Transactional(readOnly = true)
  public SessionResponse get(UUID userId, UUID sessionId) {
    List<SessionResponse> sessions =
        jdbc.query(
            """
            SELECT id,routine_id,routine_snapshot,status,revision,started_at,ended_at,active_duration_seconds,rest_duration_seconds
            FROM workout.workout_session WHERE id=? AND user_id=?
            """,
            (rs, n) ->
                new SessionResponse(
                    (UUID) rs.getObject("id"),
                    (UUID) rs.getObject("routine_id"),
                    parse(rs.getString("routine_snapshot")),
                    SessionStatus.valueOf(rs.getString("status")),
                    rs.getLong("revision"),
                    rs.getTimestamp("started_at").toInstant(),
                    instant(rs, "ended_at"),
                    rs.getInt("active_duration_seconds"),
                    List.of(),
                    (Integer) rs.getObject("rest_duration_seconds")),
            sessionId,
            userId);
    if (sessions.isEmpty()) throw notFound();
    SessionResponse s = sessions.getFirst();
    List<SetResult> sets =
        jdbc.query(
            """
            SELECT routine_set_id,actual_reps,actual_duration_seconds,feedback_codes,error_counts,feedback_text,
                model_version,reference_model_id,tracking_available_pct,completed_at
            FROM workout.workout_set_result WHERE session_id=? ORDER BY completed_at,routine_set_id
            """,
            (rs, n) ->
                new SetResult(
                    (UUID) rs.getObject("routine_set_id"),
                    (Integer) rs.getObject("actual_reps"),
                    (Integer) rs.getObject("actual_duration_seconds"),
                    json.convertValue(
                        parse(rs.getString("feedback_codes")),
                        json.getTypeFactory().constructCollectionType(List.class, String.class)),
                    json.convertValue(
                        parse(rs.getString("error_counts")),
                        json.getTypeFactory()
                            .constructMapType(java.util.Map.class, String.class, Integer.class)),
                    rs.getString("feedback_text"),
                    rs.getString("model_version"),
                    rs.getString("reference_model_id"),
                    (Double) rs.getObject("tracking_available_pct"),
                    rs.getTimestamp("completed_at").toInstant()),
            sessionId);
    return new SessionResponse(
        s.id(),
        s.routineId(),
        s.routineSnapshot(),
        s.status(),
        s.revision(),
        s.startedAt(),
        s.endedAt(),
        s.activeDurationSeconds(),
        sets,
        s.restDurationSeconds());
  }

  @Transactional(readOnly = true)
  public List<SessionSummary> list(UUID userId) {
    return jdbc.query(
        """
        SELECT id,routine_id,status,revision,started_at,ended_at,active_duration_seconds
        FROM workout.workout_session WHERE user_id=? ORDER BY started_at DESC LIMIT 100
        """,
        (rs, n) ->
            new SessionSummary(
                (UUID) rs.getObject("id"),
                (UUID) rs.getObject("routine_id"),
                SessionStatus.valueOf(rs.getString("status")),
                rs.getLong("revision"),
                rs.getTimestamp("started_at").toInstant(),
                instant(rs, "ended_at"),
                rs.getInt("active_duration_seconds")),
        userId);
  }

  public record HistoryItem(SessionResponse session, boolean completed) {}

  @Transactional(readOnly = true)
  public List<HistoryItem> history(UUID userId, LocalDate startDate, LocalDate endDate) {
    if (startDate == null
        || endDate == null
        || endDate.isBefore(startDate)
        || ChronoUnit.DAYS.between(startDate, endDate) > 30) throw bad("운동 기록 조회 기간은 최대 31일입니다.");
    ZoneId zone = ZoneId.of("Asia/Seoul");
    var ids =
        jdbc.query(
            """
            SELECT id FROM workout.workout_session
            WHERE user_id=? AND status IN ('COMPLETED','ABANDONED') AND ended_at>=? AND ended_at<?
            ORDER BY ended_at DESC,id DESC
            """,
            (rs, row) -> (UUID) rs.getObject("id"),
            userId,
            Timestamp.from(startDate.atStartOfDay(zone).toInstant()),
            Timestamp.from(endDate.plusDays(1).atStartOfDay(zone).toInstant()));
    return ids.stream()
        .map(id -> {
          SessionResponse session = get(userId, id);
          return new HistoryItem(
              session,
              session.status() == SessionStatus.COMPLETED
                  && WorkoutCompletionPolicy.qualifies(session.routineSnapshot(), session.sets()));
        })
        .toList();
  }

  private void validate(SyncRequest r) {
    if (r == null
        || r.routineId() == null
        || r.status() == null
        || r.revision() == null
        || r.revision() < 0
        || r.startedAt() == null
        || r.activeDurationSeconds() == null
        || r.activeDurationSeconds() < 0
        || (r.restDurationSeconds() != null && r.restDurationSeconds() < 0)
        || r.sets() == null
        || r.sets().size() > 100) throw bad("필수 세션 값 또는 세트 목록이 올바르지 않습니다.");
    boolean terminal =
        r.status() == SessionStatus.COMPLETED || r.status() == SessionStatus.ABANDONED;
    if (terminal != (r.endedAt() != null)
        || (r.endedAt() != null && r.endedAt().isBefore(r.startedAt())))
      throw bad("종료 상태와 종료 시각이 맞지 않습니다.");
    if (r.endedAt() != null
        && r.restDurationSeconds() != null
        && r.restDurationSeconds()
            > java.time.Duration.between(r.startedAt(), r.endedAt()).getSeconds())
      throw bad("휴식 시간은 전체 경과 시간을 초과할 수 없습니다.");
    JsonNode snapshot = r.routineSnapshot();
    if (snapshot == null
        || !snapshot.isObject()
        || !r.routineId().toString().equals(snapshot.path("id").asText())
        || !("USER".equals(snapshot.path("type").asText())
            || "TEMPLATE".equals(snapshot.path("type").asText()))
        || !snapshot.path("exercises").isArray()
        || snapshot.path("exercises").isEmpty()
        || stringify(snapshot).length() > 65536) throw bad("시작 시점의 루틴 상세 스냅샷이 필요합니다.");
    Set<UUID> allowed = new HashSet<>();
    for (JsonNode exercise : snapshot.path("exercises")) {
      if (!exercise.path("sets").isArray()) throw bad("루틴 세트 정보가 없습니다.");
      for (JsonNode set : exercise.path("sets")) {
        try {
          allowed.add(UUID.fromString(set.path("id").asText()));
        } catch (IllegalArgumentException ex) {
          throw bad("루틴 세트 ID가 올바르지 않습니다.");
        }
      }
    }
    Set<UUID> seen = new HashSet<>();
    for (SetResult set : r.sets()) {
      if (set == null
          || set.routineSetId() == null
          || !allowed.contains(set.routineSetId())
          || !seen.add(set.routineSetId())
          || set.completedAt() == null
          || (set.actualReps() == null && set.actualDurationSeconds() == null)
          || (set.actualReps() != null && (set.actualReps() < 0 || set.actualReps() > 10000))
          || (set.actualDurationSeconds() != null && set.actualDurationSeconds() < 0)
          || set.feedbackCodes() == null
          || set.feedbackCodes().size() > 20
          || set.feedbackCodes().stream()
              .anyMatch(code -> code == null || !FEEDBACK_CODE.matcher(code).matches())
          || set.errorCounts() == null
          || set.errorCounts().size() > 20
          || set.errorCounts().entrySet().stream()
              .anyMatch(entry ->
                  entry.getKey() == null
                      || !FEEDBACK_CODE.matcher(entry.getKey()).matches()
                      || entry.getValue() == null
                      || entry.getValue() < 0)
          || (set.feedbackText() != null && set.feedbackText().length() > 1000)
          || (set.modelVersion() != null && set.modelVersion().length() > 100)
          || (set.referenceModelId() != null && set.referenceModelId().length() > 128)
          || (set.trackingAvailablePct() != null
              && (!Double.isFinite(set.trackingAvailablePct())
                  || set.trackingAvailablePct() < 0
                  || set.trackingAvailablePct() > 100))) throw bad("세트 결과가 올바르지 않습니다.");
    }
  }

  private String stringify(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (JacksonException ex) {
      throw bad("JSON을 처리할 수 없습니다.");
    }
  }

  private static boolean sameJsonValue(JsonNode left, JsonNode right, boolean root) {
    if (left.isNumber() && right.isNumber())
      return left.decimalValue().compareTo(right.decimalValue()) == 0;
    if (left.isObject() && right.isObject()) {
      for (var entry : left.properties()) {
        String name = entry.getKey();
        if (root && (name.equals("createdAt") || name.equals("updatedAt"))) continue;
        if (!right.has(name)) {
          // left는 서버 원본이다. 구버전 오프라인 스냅샷에 없는 새 필드는 기본값만 허용한다.
          if (root
              && name.equals("interExerciseRestSeconds")
              && entry.getValue().isInt()
              && entry.getValue().intValue() == 60) continue;
          if (name.equals("timeLimitSeconds") && entry.getValue().isNull()) continue;
          return false;
        }
        if (!sameJsonValue(entry.getValue(), right.get(name), false)) return false;
      }
      for (var entry : right.properties()) {
        String name = entry.getKey();
        if (root && (name.equals("createdAt") || name.equals("updatedAt"))) continue;
        if (!left.has(name)) return false;
      }
      return true;
    }
    if (left.isArray() && right.isArray()) {
      if (left.size() != right.size()) return false;
      for (int i = 0; i < left.size(); i++)
        if (!sameJsonValue(left.get(i), right.get(i), false)) return false;
      return true;
    }
    return left.equals(right);
  }

  private JsonNode parse(String value) {
    try {
      return json.readTree(value);
    } catch (JacksonException ex) {
      throw new IllegalStateException("저장된 JSON이 손상되었습니다.", ex);
    }
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    var value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }

  private static Timestamp timestamp(Instant value) {
    return value == null ? null : Timestamp.from(value);
  }

  private static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException(ex);
    }
  }

  private static BusinessException bad(String detail) {
    return new BusinessException(WorkoutErrorCode.INVALID_WORKOUT, detail);
  }

  private static BusinessException conflict(String detail) {
    return new BusinessException(WorkoutErrorCode.WORKOUT_CONFLICT, detail);
  }

  private static BusinessException notFound() {
    return new BusinessException(WorkoutErrorCode.WORKOUT_NOT_FOUND);
  }

  private record Stored(
      UUID userId,
      UUID routineId,
      JsonNode snapshot,
      long revision,
      String hash,
      SessionStatus status,
      Instant startedAt) {}
}
