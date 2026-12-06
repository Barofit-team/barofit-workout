CREATE TABLE workout.engagement_account (
 user_id uuid PRIMARY KEY, joined_on date NOT NULL, weekly_goal int NOT NULL CHECK (weekly_goal BETWEEN 3 AND 6),
 history_imported boolean NOT NULL DEFAULT false, last_seen_at timestamptz, demo_now timestamptz, demo boolean NOT NULL DEFAULT false
);
CREATE TABLE workout.engagement_week (
 user_id uuid NOT NULL REFERENCES workout.engagement_account(user_id) ON DELETE CASCADE,
 week_start date NOT NULL, goal int NOT NULL CHECK (goal BETWEEN 3 AND 6), bonus int NOT NULL DEFAULT 0 CHECK (bonus BETWEEN 0 AND 1),
 achieved boolean NOT NULL DEFAULT false, protected boolean NOT NULL DEFAULT false, settled boolean NOT NULL DEFAULT false,
 streak int NOT NULL DEFAULT 0, PRIMARY KEY(user_id,week_start)
);
CREATE TABLE workout.engagement_day (
 user_id uuid NOT NULL REFERENCES workout.engagement_account(user_id) ON DELETE CASCADE,
 workout_date date NOT NULL, PRIMARY KEY(user_id,workout_date)
);
CREATE TABLE workout.shield_ledger (
 id uuid PRIMARY KEY, user_id uuid NOT NULL REFERENCES workout.engagement_account(user_id) ON DELETE CASCADE,
 event_key varchar(100) NOT NULL, delta int NOT NULL CHECK (delta IN (-1,1)), created_at timestamptz NOT NULL DEFAULT now(),
 UNIQUE(user_id,event_key)
);
CREATE TABLE workout.achievement_notice (
 id uuid PRIMARY KEY, user_id uuid NOT NULL REFERENCES workout.engagement_account(user_id) ON DELETE CASCADE,
 week_start date NOT NULL, kind varchar(30) NOT NULL, displayed_at timestamptz,
 UNIQUE(user_id,week_start,kind)
);
CREATE TABLE workout.engagement_notification (
 id uuid PRIMARY KEY, user_id uuid NOT NULL REFERENCES workout.engagement_account(user_id) ON DELETE CASCADE,
 notification_date date NOT NULL, kind varchar(30) NOT NULL, status varchar(20) NOT NULL DEFAULT 'PENDING',
 created_at timestamptz NOT NULL DEFAULT now(), sent_at timestamptz,
 UNIQUE(user_id,notification_date,kind)
);
CREATE TABLE workout.push_device (
 token varchar(256) PRIMARY KEY, user_id uuid NOT NULL REFERENCES workout.engagement_account(user_id) ON DELETE CASCADE,
 enabled boolean NOT NULL DEFAULT true, updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_push_device_user ON workout.push_device(user_id);
