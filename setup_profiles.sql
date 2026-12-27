-- =====================================================================
-- OPTIONAL: the Java server (ProfileApi.java) creates these automatically
-- the first time it is used. Run this only if you prefer to create them by hand:
--   mysql -u root -p student_db < setup_profiles.sql
-- Safe to run more than once, except the ALTERs (skip them if MySQL says
-- "Duplicate column name ...").
-- =====================================================================

CREATE TABLE IF NOT EXISTS student_profiles (
  student_id     VARCHAR(10) PRIMARY KEY,
  email          VARCHAR(100) NULL,
  phone          VARCHAR(30)  NULL,
  address        VARCHAR(200) NULL,
  date_of_birth  DATE NULL,
  guardian_name  VARCHAR(100) NULL,
  guardian_phone VARCHAR(30)  NULL,
  photo          LONGTEXT NULL,          -- base64 data URL of the student's photo
  updated_at     BIGINT NOT NULL DEFAULT 0,
  CONSTRAINT fk_prof_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS enrollments (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  student_id VARCHAR(10) NOT NULL,
  subject    VARCHAR(60) NOT NULL,
  UNIQUE KEY uq_enr (student_id, subject),
  CONSTRAINT fk_enr_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS correction_requests (
  id             BIGINT AUTO_INCREMENT PRIMARY KEY,
  student_id     VARCHAR(10) NOT NULL,
  field_name     VARCHAR(30) NOT NULL,
  current_value  VARCHAR(255) NULL,
  proposed_value VARCHAR(255) NULL,
  message        VARCHAR(500) NULL,
  status         ENUM('PENDING','RESOLVED','REJECTED') NOT NULL DEFAULT 'PENDING',
  admin_note     VARCHAR(300) NULL,
  created_at     BIGINT NOT NULL,
  resolved_by    VARCHAR(10) NULL,
  resolved_at    BIGINT NULL,
  CONSTRAINT fk_corr_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- ---------------------------------------------------------------------
-- For installs that already had student_profiles without a photo column.
-- (Skip if MySQL says "Duplicate column name 'photo'".)
-- ---------------------------------------------------------------------
ALTER TABLE student_profiles ADD COLUMN photo LONGTEXT NULL;

-- the "important notice" flag on announcements
ALTER TABLE announcements ADD COLUMN important TINYINT(1) NOT NULL DEFAULT 0;