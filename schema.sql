-- =====================================================================
-- Complete MySQL setup for the Student Management API.
-- Replaces the legacy block (school_class, course, student, score,
-- weights, teacher, assignment) in your original file.
--
-- Safe to run more than once — on a fresh database it creates every
-- table; on an existing database it adds any missing columns without
-- touching your data.
--
-- Requires MySQL 8.0+ (uses information_schema + PREPARE, no MariaDB-only
-- "ADD COLUMN IF NOT EXISTS").
-- =====================================================================

-- ---------------------------------------------------------------------
-- 1. CREATE TABLE IF NOT EXISTS — full schema for fresh installs
-- ---------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS users (
  id               VARCHAR(50)  PRIMARY KEY,
  name             VARCHAR(255) NOT NULL,
  role             ENUM('ADMIN','TEACHER','STUDENT') NOT NULL,
  subject          VARCHAR(255),
  password         VARCHAR(255),
  date_of_birth    VARCHAR(20),
  email            VARCHAR(255),
  phone            VARCHAR(50),
  address          TEXT,
  guardian_name    VARCHAR(255),
  guardian_phone   VARCHAR(50),
  failed_attempts  INT          NOT NULL DEFAULT 0,
  locked_until     BIGINT       NOT NULL DEFAULT 0,
  created_at       TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX idx_users_role (role)
);

CREATE TABLE IF NOT EXISTS subjects (
  name         VARCHAR(255) PRIMARY KEY,
  credits      DECIMAL(4,2) NOT NULL DEFAULT 1.0,
  description  TEXT
);

CREATE TABLE IF NOT EXISTS enrollments (
  student_id  VARCHAR(50)  NOT NULL,
  subject     VARCHAR(255) NOT NULL,
  PRIMARY KEY (student_id, subject),
  CONSTRAINT fk_enr_student FOREIGN KEY (student_id)
    REFERENCES users(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS grade_components (
  id              BIGINT       AUTO_INCREMENT PRIMARY KEY,
  student_id      VARCHAR(50)  NOT NULL,
  subject         VARCHAR(255) NOT NULL,
  component_name  VARCHAR(255) NOT NULL,
  score           DECIMAL(5,2) NOT NULL,
  weight          DECIMAL(5,2) NOT NULL DEFAULT 1.0,
  graded_by       VARCHAR(50),
  updated_at      BIGINT       NOT NULL DEFAULT (UNIX_TIMESTAMP() * 1000),
  comment         TEXT,
  UNIQUE KEY uq_gc (student_id, subject, component_name),
  CONSTRAINT fk_gc_student FOREIGN KEY (student_id)
    REFERENCES users(id) ON DELETE CASCADE,
  INDEX idx_gc_student (student_id),
  INDEX idx_gc_subject (subject)
);

CREATE TABLE IF NOT EXISTS attendance (
  id          BIGINT       AUTO_INCREMENT PRIMARY KEY,
  student_id  VARCHAR(50)  NOT NULL,
  subject     VARCHAR(255) NOT NULL,
  date        DATE         NOT NULL,
  status      ENUM('PRESENT','LATE','ABSENT','EXCUSED') NOT NULL,
  marked_by   VARCHAR(50),
  note        TEXT,
  UNIQUE KEY uq_att (student_id, subject, date),
  CONSTRAINT fk_att_student FOREIGN KEY (student_id)
    REFERENCES users(id) ON DELETE CASCADE,
  INDEX idx_att_subject (subject, date)
);

CREATE TABLE IF NOT EXISTS announcements (
  id           BIGINT       AUTO_INCREMENT PRIMARY KEY,
  title        VARCHAR(255) NOT NULL,
  body         TEXT         NOT NULL,
  audience     ENUM('ALL','STUDENT','TEACHER') NOT NULL DEFAULT 'ALL',
  subject      VARCHAR(255),
  author_id    VARCHAR(50),
  author_name  VARCHAR(255),
  author_role  VARCHAR(20),
  important    BOOLEAN      NOT NULL DEFAULT FALSE,
  created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX idx_ann_created (created_at)
);

CREATE TABLE IF NOT EXISTS assignments (
  id           BIGINT       AUTO_INCREMENT PRIMARY KEY,
  subject      VARCHAR(255) NOT NULL,
  title        VARCHAR(255) NOT NULL,
  description  TEXT,
  due_date     DATE         NOT NULL,
  max_score    DECIMAL(6,2) NOT NULL DEFAULT 100,
  created_by   VARCHAR(50),
  created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX idx_asg_subject (subject)
);

CREATE TABLE IF NOT EXISTS submissions (
  id             BIGINT       AUTO_INCREMENT PRIMARY KEY,
  assignment_id  BIGINT       NOT NULL,
  student_id     VARCHAR(50)  NOT NULL,
  content        TEXT         NOT NULL,
  submitted_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  score          DECIMAL(6,2),
  feedback       TEXT,
  graded_by      VARCHAR(50),
  graded_at      BIGINT NULL,
  late           BOOLEAN      NOT NULL DEFAULT FALSE,
  UNIQUE KEY uq_sub (assignment_id, student_id),
  CONSTRAINT fk_sub_assignment FOREIGN KEY (assignment_id)
    REFERENCES assignments(id) ON DELETE CASCADE,
  CONSTRAINT fk_sub_student FOREIGN KEY (student_id)
    REFERENCES users(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS audit_log (
  id          BIGINT      AUTO_INCREMENT PRIMARY KEY,
  actor       VARCHAR(50),
  action      VARCHAR(50),
  details     TEXT,
  created_at  TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS profile_reports (
  id              BIGINT      AUTO_INCREMENT PRIMARY KEY,
  student_id      VARCHAR(50) NOT NULL,
  field           VARCHAR(50) NOT NULL,
  current_value   TEXT,
  proposed_value  TEXT,
  message         TEXT,
  status          ENUM('PENDING','RESOLVED','REJECTED') NOT NULL DEFAULT 'PENDING',
  admin_note      TEXT,
  resolved_by     VARCHAR(50),
  created_at      TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
  resolved_at     TIMESTAMP   NULL,
  CONSTRAINT fk_rep_student FOREIGN KEY (student_id)
    REFERENCES users(id) ON DELETE CASCADE,
  INDEX idx_rep_status (status)
);

-- ---------------------------------------------------------------------
-- 2. UPGRADE — add missing columns to existing tables.
--
--    CREATE TABLE IF NOT EXISTS skips an existing table, so if you
--    already have e.g. an attendance table from an older version,
--    the `note` column won't have been added.  This block fixes that.
--    Uses a stored procedure so it's idempotent (no error if the
--    column already exists).
-- ---------------------------------------------------------------------

DELIMITER $$

DROP PROCEDURE IF EXISTS ensure_column $$
CREATE PROCEDURE ensure_column(IN tbl VARCHAR(64), IN col VARCHAR(64), IN ddl TEXT)
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME   = tbl
      AND COLUMN_NAME  = col
  ) THEN
    SET @sql = CONCAT('ALTER TABLE `', tbl, '` ADD COLUMN ', ddl);
    PREPARE stmt FROM @sql;
    EXECUTE stmt;
    DEALLOCATE PREPARE stmt;
  END IF;
END $$

DELIMITER ;

-- The column the API currently reads/writes that your existing DB
-- might be missing:
CALL ensure_column('attendance',    'note',           'note TEXT');
CALL ensure_column('announcements', 'important',      'important BOOLEAN NOT NULL DEFAULT FALSE');
CALL ensure_column('announcements', 'author_role',    'author_role VARCHAR(20)');
CALL ensure_column('submissions',   'late',           'late BOOLEAN NOT NULL DEFAULT FALSE');

-- Profile fields used by /api/me/profile, /api/records, "My Profile":
CALL ensure_column('users', 'date_of_birth',  'date_of_birth VARCHAR(20)');
CALL ensure_column('users', 'email',          'email VARCHAR(255)');
CALL ensure_column('users', 'phone',          'phone VARCHAR(50)');
CALL ensure_column('users', 'address',        'address TEXT');
CALL ensure_column('users', 'guardian_name',  'guardian_name VARCHAR(255)');
CALL ensure_column('users', 'guardian_phone', 'guardian_phone VARCHAR(50)');

-- AuthService lockout fields:
CALL ensure_column('users', 'failed_attempts', 'failed_attempts INT NOT NULL DEFAULT 0');
CALL ensure_column('users', 'locked_until',    'locked_until BIGINT NOT NULL DEFAULT 0');

DROP PROCEDURE IF EXISTS ensure_column;

-- ---------------------------------------------------------------------
-- 3. Seed default admin (no-op if an admin already exists)
-- ---------------------------------------------------------------------

INSERT INTO users (id, name, role, password)
SELECT 'A001', 'Administrator', 'ADMIN', 'admin123'
WHERE NOT EXISTS (SELECT 1 FROM users WHERE role = 'ADMIN');