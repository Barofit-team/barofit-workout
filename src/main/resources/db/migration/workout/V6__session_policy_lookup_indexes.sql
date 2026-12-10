-- Exclude historical abandoned sessions from the hot daily-policy lookups.
CREATE INDEX ix_workout_session_active_user_started
    ON workout.workout_session (user_id, started_at DESC)
    WHERE status IN ('ACTIVE', 'PAUSED');
CREATE INDEX ix_workout_session_completed_user_ended
    ON workout.workout_session (user_id, ended_at)
    WHERE status = 'COMPLETED';
