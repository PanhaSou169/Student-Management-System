-- =====================================================================
-- Student Management System - complete MySQL setup
-- Safe to run more than once.
--   * CREATE TABLE IF NOT EXISTS  -> fresh installs
--   * ALTER TABLE migrations      -> existing installs (patches old tables)
-- Usage: mysql -u root -p student_db < setup_all.sql
-- =====================================================================

-- ---------------------------------------------------------------------
-- 1. Fresh installs: create tables if they do not exist
-- ---------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS users (
  id              VARCHAR(10) PRIMARY KEY,
  name            VARCHAR(100) NOT NULL,
  role            ENUM('ADMIN','TEACHER','STUDENT') NOT NULL,
  subject         VARCHAR(60) NULL,
  password_hash   VARCHAR(255) NOT NULL,
  failed_attempts INT NOT NULL DEFAULT 0,
  locked_until    BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS subjects (
  name        VARCHAR(60) PRIMARY KEY,
  credits     DOUBLE NOT NULL DEFAULT 1.0,
  description VARCHAR(200) NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS grade_components (
  id             BIGINT AUTO_INCREMENT PRIMARY KEY,
  student_id     VARCHAR(10) NOT NULL,
  subject        VARCHAR(60) NOT NULL,
  component_name VARCHAR(40) NOT NULL,
  score          DOUBLE NOT NULL,
  weight         DOUBLE NOT NULL DEFAULT 1.0,
  graded_by      VARCHAR(10) NULL,
  updated_at     BIGINT NOT NULL,
  comment        VARCHAR(300) NULL,
  UNIQUE KEY uq_component (student_id, subject, component_name),
  CONSTRAINT fk_gc_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE,
  CONSTRAINT chk_gc_score CHECK (score >= 0 AND score <= 100),
  CONSTRAINT chk_gc_weight CHECK (weight > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS audit_log (
  id      BIGINT AUTO_INCREMENT PRIMARY KEY,
  ts      BIGINT NOT NULL,
  actor   VARCHAR(10) NULL,
  action  VARCHAR(30) NOT NULL,
  details VARCHAR(500) NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS sessions (
  token_hash CHAR(64) PRIMARY KEY,
  user_id    VARCHAR(10) NOT NULL,
  created_at BIGINT NOT NULL,
  expires_at BIGINT NOT NULL,
  CONSTRAINT fk_sess_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS attendance (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  student_id VARCHAR(10) NOT NULL,
  subject    VARCHAR(60) NOT NULL,
  att_date   DATE NOT NULL,
  status     ENUM('PRESENT','ABSENT','LATE','EXCUSED') NOT NULL,
  note       VARCHAR(200) NULL,
  marked_by  VARCHAR(10) NULL,
  UNIQUE KEY uq_att (student_id, subject, att_date),
  CONSTRAINT fk_att_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS assignments (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  subject     VARCHAR(60) NOT NULL,
  title       VARCHAR(120) NOT NULL,
  description TEXT NULL,
  due_date    DATE NULL,
  max_score   DOUBLE NOT NULL DEFAULT 100,
  created_by  VARCHAR(10) NULL,
  created_at  BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS submissions (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  assignment_id BIGINT NOT NULL,
  student_id    VARCHAR(10) NOT NULL,
  content       TEXT NULL,
  submitted_at  BIGINT NOT NULL,
  score         DOUBLE NULL,
  feedback      VARCHAR(500) NULL,
  graded_by     VARCHAR(10) NULL,
  graded_at     BIGINT NULL,
  UNIQUE KEY uq_sub (assignment_id, student_id),
  CONSTRAINT fk_sub_asg FOREIGN KEY (assignment_id) REFERENCES assignments(id) ON DELETE CASCADE,
  CONSTRAINT fk_sub_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS announcements (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  title       VARCHAR(120) NOT NULL,
  body        TEXT NOT NULL,
  audience    ENUM('ALL','TEACHER','STUDENT') NOT NULL DEFAULT 'ALL',
  author_id   VARCHAR(10) NULL,
  author_name VARCHAR(100) NULL,
  created_at  BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- ---------------------------------------------------------------------
-- 2. Existing installs: patch old tables that are missing newer columns
--    (CREATE TABLE IF NOT EXISTS does NOT alter an existing table)
-- ---------------------------------------------------------------------

DROP PROCEDURE IF EXISTS sms_migrate_columns;
DELIMITER //
CREATE PROCEDURE sms_migrate_columns()
BEGIN

  -- ---- submissions: grading columns added after the first release ----
  IF EXISTS (
      SELECT 1 FROM information_schema.tables
      WHERE table_schema = DATABASE() AND table_name = 'submissions')
  THEN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'submissions' AND column_name = 'graded_at')
    THEN
      ALTER TABLE submissions ADD COLUMN graded_at BIGINT NULL;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'submissions' AND column_name = 'graded_by')
    THEN
      ALTER TABLE submissions ADD COLUMN graded_by VARCHAR(10) NULL;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'submissions' AND column_name = 'score')
    THEN
      ALTER TABLE submissions ADD COLUMN score DOUBLE NULL;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'submissions' AND column_name = 'feedback')
    THEN
      ALTER TABLE submissions ADD COLUMN feedback VARCHAR(500) NULL;
    END IF;
  END IF;

  -- ---- assignments: optional newer columns ----
  IF EXISTS (
      SELECT 1 FROM information_schema.tables
      WHERE table_schema = DATABASE() AND table_name = 'assignments')
  THEN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'assignments' AND column_name = 'max_score')
    THEN
      ALTER TABLE assignments ADD COLUMN max_score DOUBLE NOT NULL DEFAULT 100;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'assignments' AND column_name = 'created_by')
    THEN
      ALTER TABLE assignments ADD COLUMN created_by VARCHAR(10) NULL;
    END IF;
  END IF;

  -- ---- users: subject column ----
  IF EXISTS (
      SELECT 1 FROM information_schema.tables
      WHERE table_schema = DATABASE() AND table_name = 'users')
  THEN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'users' AND column_name = 'subject')
    THEN
      ALTER TABLE users ADD COLUMN subject VARCHAR(60) NULL;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'users' AND column_name = 'failed_attempts')
    THEN
      ALTER TABLE users ADD COLUMN failed_attempts INT NOT NULL DEFAULT 0;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'users' AND column_name = 'locked_until')
    THEN
      ALTER TABLE users ADD COLUMN locked_until BIGINT NOT NULL DEFAULT 0;
    END IF;
  END IF;

END //
DELIMITER ;
CALL sms_migrate_columns();
DROP PROCEDURE sms_migrate_columns;

-- ---------------------------------------------------------------------
-- 3. Optional one-time migration from the old grades table.
--    The application will remove the old table after copying it.
-- ---------------------------------------------------------------------

DROP PROCEDURE IF EXISTS sms_migrate_old_grades;
DELIMITER //
CREATE PROCEDURE sms_migrate_old_grades()
BEGIN
  IF EXISTS (
    SELECT 1 FROM information_schema.tables
    WHERE table_schema = DATABASE() AND table_name = 'grades'
  ) THEN
    INSERT IGNORE INTO grade_components
      (student_id, subject, component_name, score, weight, graded_by, updated_at)
    SELECT student_id, subject, 'Final', score, 1.0, updated_by, updated_at
    FROM grades;
  END IF;
END //
DELIMITER ;
CALL sms_migrate_old_grades();
DROP PROCEDURE sms_migrate_old_grades;