import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/*
 * =====================================================================
 * Classroom features on MySQL: attendance, announcements, assignments,
 * submissions — with the method surface the current Api.java expects.
 *
 * Tables are created automatically on startup; missing columns are added
 * to existing tables (in particular attendance.note, which the new
 * attendance UI sends).
 *
 * NOTE: this file replaces the older ClassroomService of the same name.
 * If your copy of Api.java still refers to `FeatureService`, do a
 * find-replace:  FeatureService -> ClassroomService   (2 places).
 * =====================================================================
 */
final class ClassroomService {
    static final Set<String> STATUSES = Set.of("PRESENT", "LATE", "ABSENT", "EXCUSED");
    private static final String TAIL = " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci";

    private final Database db;
    private final Clock clock;
    private final AuditLog audit;
    private final SchoolService school;

    ClassroomService(Database db, Clock clock, AuditLog audit, SchoolService school) throws SQLException {
        this.db = db;
        this.clock = clock;
        this.audit = audit;
        this.school = school;
        ensureSchema();
    }

    // -----------------------------------------------------------------
    //  Schema bootstrap (+ safe column adds for existing databases)
    // -----------------------------------------------------------------
    private void ensureSchema() throws SQLException {
        try (Statement st = db.conn.createStatement()) {
            // attendance — includes `note`
            st.execute("CREATE TABLE IF NOT EXISTS attendance ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                    + "student_id VARCHAR(10) NOT NULL, "
                    + "subject VARCHAR(60) NOT NULL, "
                    + "att_date DATE NOT NULL, "
                    + "status ENUM('PRESENT','LATE','ABSENT','EXCUSED') NOT NULL, "
                    + "marked_by VARCHAR(10) NULL, "
                    + "note TEXT NULL, "
                    + "UNIQUE KEY uq_att (student_id, subject, att_date), "
                    + "CONSTRAINT fk_att_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE"
                    + ")" + TAIL);
            addColumnIfMissing(st, "attendance", "note", "TEXT NULL");

            // announcements — includes important + author_role
            st.execute("CREATE TABLE IF NOT EXISTS announcements ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                    + "title VARCHAR(120) NOT NULL, "
                    + "body TEXT NOT NULL, "
                    + "audience ENUM('ALL','STUDENT','TEACHER') NOT NULL DEFAULT 'ALL', "
                    + "subject VARCHAR(60) NULL, "
                    + "author_id VARCHAR(10) NULL, "
                    + "author_name VARCHAR(100) NULL, "
                    + "author_role VARCHAR(20) NULL, "
                    + "important BOOLEAN NOT NULL DEFAULT FALSE, "
                    + "created_at BIGINT NOT NULL"
                    + ")" + TAIL);
            addColumnIfMissing(st, "announcements", "author_role", "VARCHAR(20) NULL");
            addColumnIfMissing(st, "announcements", "important", "BOOLEAN NOT NULL DEFAULT FALSE");

            // assignments
            st.execute("CREATE TABLE IF NOT EXISTS assignments ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                    + "subject VARCHAR(60) NOT NULL, "
                    + "title VARCHAR(120) NOT NULL, "
                    + "description TEXT NULL, "
                    + "due_date DATE NOT NULL, "
                    + "max_score DOUBLE NOT NULL DEFAULT 100, "
                    + "created_by VARCHAR(10) NULL, "
                    + "created_at BIGINT NOT NULL, "
                    + "CONSTRAINT chk_asg_max CHECK (max_score > 0)"
                    + ")" + TAIL);

            // submissions
            st.execute("CREATE TABLE IF NOT EXISTS submissions ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                    + "assignment_id BIGINT NOT NULL, "
                    + "student_id VARCHAR(10) NOT NULL, "
                    + "content TEXT NOT NULL, "
                    + "submitted_at BIGINT NOT NULL, "
                    + "score DOUBLE NULL, "
                    + "feedback VARCHAR(500) NULL, "
                    + "graded_by VARCHAR(10) NULL, "
                    + "UNIQUE KEY uq_sub (assignment_id, student_id), "
                    + "CONSTRAINT fk_sub_asg FOREIGN KEY (assignment_id) REFERENCES assignments(id) ON DELETE CASCADE, "
                    + "CONSTRAINT fk_sub_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE"
                    + ")" + TAIL);
        }
    }

    private void addColumnIfMissing(Statement st, String table, String column, String ddl) {
        try {
            boolean exists = false;
            try (ResultSet rs = db.conn.getMetaData().getColumns(null, null, table, column)) {
                exists = rs.next();
            }
            if (!exists) st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + ddl);
        } catch (SQLException ignore) { /* race: column just created */ }
    }

    // -----------------------------------------------------------------
    //  Small helpers
    // -----------------------------------------------------------------
    private static LocalDate parseDate(String s) {
        if (s == null || s.isBlank()) throw new IllegalArgumentException("Date is required (yyyy-MM-dd).");
        try { return LocalDate.parse(s.trim()); }
        catch (Exception e) { throw new IllegalArgumentException("Bad date: " + s); }
    }

    private void rollback() {
        try { db.conn.rollback(); } catch (SQLException ignored) {}
    }

    private static void requireStaff(User actor, String subject) {
        if (subject == null || subject.isBlank()) throw new IllegalArgumentException("Subject cannot be empty.");
        if (actor.is("STUDENT") || !SchoolService.canGrade(actor, subject))
            throw new SecurityException("You can only manage your own subject"
                    + (actor.subject() != null ? " (" + actor.subject() + ")." : "."));
    }

    private static String trim(double v) {
        return v == Math.floor(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    private long dueEndMillis(LocalDate due) {
        return due.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    // =================================================================
    //  Dashboard
    // =================================================================
    Object dashboard(User actor) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (actor.is("STUDENT")) {
            int subjects = 0, pending = 0;
            try (PreparedStatement ps = db.conn.prepareStatement(
                    "SELECT COUNT(DISTINCT subject) FROM grade_components WHERE student_id = ?")) {
                ps.setString(1, actor.id());
                try (ResultSet rs = ps.executeQuery()) { if (rs.next()) subjects = rs.getInt(1); }
            } catch (SQLException e) { throw Database.wrap(e); }
            try (PreparedStatement ps = db.conn.prepareStatement(
                    "SELECT COUNT(*) FROM assignments a WHERE NOT EXISTS "
                            + "(SELECT 1 FROM submissions s WHERE s.assignment_id = a.id AND s.student_id = ?)")) {
                ps.setString(1, actor.id());
                try (ResultSet rs = ps.executeQuery()) { if (rs.next()) pending = rs.getInt(1); }
            } catch (SQLException e) { throw Database.wrap(e); }
            out.put("subjects", subjects);
            out.put("pendingAssignments", pending);
        } else if (actor.is("TEACHER")) {
            int pendingGrading = 0;
            if (actor.subject() != null && !actor.subject().isBlank()) {
                try (PreparedStatement ps = db.conn.prepareStatement(
                        "SELECT COUNT(*) FROM submissions s JOIN assignments a ON a.id = s.assignment_id "
                                + "WHERE LOWER(a.subject) = LOWER(?) AND s.score IS NULL")) {
                    ps.setString(1, actor.subject().trim());
                    try (ResultSet rs = ps.executeQuery()) { if (rs.next()) pendingGrading = rs.getInt(1); }
                } catch (SQLException e) { throw Database.wrap(e); }
            }
            out.put("subject", actor.subject());
            out.put("pendingGrading", pendingGrading);
            out.put("students", school.students().size());
        } else {
            out.put("users", school.allUsers().size());
            out.put("students", school.students().size());
            out.put("subjects", school.subjects().size());
        }
        return out;
    }

    // =================================================================
    //  Attendance
    // =================================================================

    /** Staff: all students in the school with their saved status/note for (subject, date). */
    Object roster(User actor, String subject, String date) {
        if (actor.is("STUDENT")) throw new SecurityException("Students do not access the roster.");
        requireStaff(actor, subject);
        LocalDate d = parseDate(date);

        Map<String, Map<String, Object>> saved = new LinkedHashMap<>();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT student_id, status, note FROM attendance WHERE subject = ? AND att_date = ?")) {
            ps.setString(1, subject.trim());
            ps.setDate(2, Date.valueOf(d));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("status", rs.getString("status"));
                    String note = rs.getString("note");
                    m.put("note", note == null ? "" : note);
                    saved.put(rs.getString("student_id"), m);
                }
            }
        } catch (SQLException e) { throw Database.wrap(e); }

        List<Map<String, Object>> out = new ArrayList<>();
        for (User s : school.students()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("studentId", s.id());
            row.put("name", s.name());
            Map<String, Object> s2 = saved.get(s.id());
            row.put("status", s2 == null ? "" : s2.get("status"));
            row.put("note", s2 == null ? "" : s2.get("note"));
            out.add(row);
        }
        return out;
    }

    /** Records include {studentId, status, note}. Malformed rows are silently dropped. */
    int saveAttendance(User actor, String subject, String date, List<Object> records) {
        requireStaff(actor, subject);
        LocalDate d = parseDate(date);
        if (d.isAfter(LocalDate.now(clock)))
            throw new IllegalArgumentException("You cannot mark attendance in the future.");
        if (records == null || records.isEmpty()) return 0;

        Set<String> valid = new HashSet<>();
        for (User s : school.students()) valid.add(s.id().toUpperCase());

        boolean prev;
        try {
            prev = db.conn.getAutoCommit();
            db.conn.setAutoCommit(false);
        } catch (SQLException e) { throw Database.wrap(e); }

        try (PreparedStatement ps = db.conn.prepareStatement(
                "INSERT INTO attendance(student_id, subject, att_date, status, marked_by, note) "
                        + "VALUES (?,?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE status = VALUES(status), marked_by = VALUES(marked_by), note = VALUES(note)")) {
            int n = 0;
            for (Object rec : records) {
                if (!(rec instanceof Map<?, ?> m)) continue;
                String sid    = m.get("studentId") == null ? "" : String.valueOf(m.get("studentId")).trim().toUpperCase();
                String status = m.get("status")    == null ? "" : String.valueOf(m.get("status")).trim().toUpperCase();
                String note   = m.get("note")      == null ? "" : String.valueOf(m.get("note"));
                if (!valid.contains(sid)) continue;
                if (!STATUSES.contains(status)) continue;
                ps.setString(1, sid);
                ps.setString(2, subject.trim());
                ps.setDate(3, Date.valueOf(d));
                ps.setString(4, status);
                ps.setString(5, actor.id());
                ps.setString(6, note.length() > 500 ? note.substring(0, 500) : note);
                ps.addBatch();
                n++;
            }
            if (n == 0) { db.conn.rollback(); return 0; }
            ps.executeBatch();
            db.conn.commit();
            audit.log(actor.id(), "MARK_ATTENDANCE", subject.trim() + " " + d + " (" + n + ")");
            return n;
        } catch (SQLException e) {
            rollback();
            throw Database.wrap(e);
        } catch (RuntimeException e) {
            rollback();
            throw e;
        } finally {
            try { db.conn.setAutoCommit(prev); } catch (SQLException ignored) {}
        }
    }

    /** Returns {summary: [...], records: [...], overallRate: ...}. */
    Object studentAttendance(User actor, String studentId) {
        if (actor.is("STUDENT") && !actor.id().equals(studentId))
            throw new SecurityException("You can only view your own attendance.");

        Map<String, int[]> bySubject = new LinkedHashMap<>();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT subject, status, COUNT(*) FROM attendance WHERE student_id = ? GROUP BY subject, status")) {
            ps.setString(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int[] c = bySubject.computeIfAbsent(rs.getString(1), k -> new int[4]);
                    switch (rs.getString(2)) {
                        case "PRESENT" -> c[0] = rs.getInt(3);
                        case "LATE"    -> c[1] = rs.getInt(3);
                        case "ABSENT"  -> c[2] = rs.getInt(3);
                        default        -> c[3] = rs.getInt(3);
                    }
                }
            }
        } catch (SQLException e) { throw Database.wrap(e); }

        List<Map<String, Object>> summary = new ArrayList<>();
        int totalPresent = 0, totalLate = 0, totalAbsent = 0;
        for (Map.Entry<String, int[]> e : bySubject.entrySet()) {
            int[] c = e.getValue();
            int total = c[0] + c[1] + c[2];
            Double rate = total > 0 ? Math.round((c[0] + c[1]) * 1000.0 / total) / 10.0 : null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("subject", e.getKey());
            m.put("present", c[0]);
            m.put("late",    c[1]);
            m.put("absent",  c[2]);
            m.put("excused", c[3]);
            m.put("rate", rate);
            summary.add(m);
            totalPresent += c[0];
            totalLate    += c[1];
            totalAbsent  += c[2];
        }

        List<Map<String, Object>> records = new ArrayList<>();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT subject, att_date, status, note FROM attendance WHERE student_id = ? "
                        + "ORDER BY att_date DESC, id DESC LIMIT 200")) {
            ps.setString(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("subject", rs.getString("subject"));
                    m.put("date",    rs.getDate("att_date").toLocalDate().toString());
                    m.put("status",  rs.getString("status"));
                    String note = rs.getString("note");
                    m.put("note", note == null ? "" : note);
                    records.add(m);
                }
            }
        } catch (SQLException e) { throw Database.wrap(e); }

        int totalAtt = totalPresent + totalLate + totalAbsent;
        Double overall = totalAtt > 0 ? Math.round((totalPresent + totalLate) * 1000.0 / totalAtt) / 10.0 : null;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", summary);
        out.put("records", records);
        out.put("overallRate", overall);
        return out;
    }

    // =================================================================
    //  Announcements
    // =================================================================
    List<Map<String, Object>> announcements(User actor, int limit) {
        if (limit <= 0) limit = 50;
        if (limit > 200) limit = 200;

        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT id, title, body, audience, subject, author_id, author_name, author_role, important, created_at "
                        + "FROM announcements "
                        + "WHERE ? = 'ADMIN' OR audience = 'ALL' OR audience = ? OR author_id = ? "
                        + "ORDER BY id DESC LIMIT ?")) {
            ps.setString(1, actor.role());
            ps.setString(2, actor.role());
            ps.setString(3, actor.id());
            ps.setInt(4, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id",         rs.getLong("id"));
                    m.put("title",      rs.getString("title"));
                    m.put("body",       rs.getString("body"));
                    m.put("audience",   rs.getString("audience"));
                    m.put("subject",    rs.getString("subject"));
                    m.put("authorId",   rs.getString("author_id"));
                    m.put("authorName", rs.getString("author_name"));
                    m.put("authorRole", rs.getString("author_role"));
                    m.put("important",  rs.getBoolean("important"));
                    m.put("createdAt",  rs.getLong("created_at"));
                    m.put("canDelete",  actor.is("ADMIN") || actor.id().equals(rs.getString("author_id")));
                    out.add(m);
                }
            }
        } catch (SQLException e) { throw Database.wrap(e); }
        return out;
    }

    long postAnnouncement(User actor, String title, String body, String audience) {
        if (actor.is("STUDENT")) throw new SecurityException("Students cannot post announcements.");
        if (title == null || title.isBlank()) throw new IllegalArgumentException("Title is required.");
        if (body == null || body.isBlank()) throw new IllegalArgumentException("Message is required.");
        if (title.trim().length() > 120) throw new IllegalArgumentException("Title is too long (max 120).");
        if (body.trim().length() > 2000) throw new IllegalArgumentException("Message is too long (max 2000).");

        String aud = actor.is("ADMIN")
                ? (audience == null ? "ALL" : audience.toUpperCase())
                : "STUDENT";
        if (!Set.of("ALL", "STUDENT", "TEACHER").contains(aud)) aud = "ALL";
        String subject = actor.is("TEACHER") ? actor.subject() : null;

        try (PreparedStatement ps = db.conn.prepareStatement(
                "INSERT INTO announcements(title, body, audience, subject, author_id, author_name, author_role, important, created_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, title.trim());
            ps.setString(2, body.trim());
            ps.setString(3, aud);
            ps.setString(4, subject);
            ps.setString(5, actor.id());
            ps.setString(6, actor.name());
            ps.setString(7, actor.role());
            ps.setBoolean(8, false);
            ps.setLong(9, clock.millis());
            ps.executeUpdate();
            long id = 0;
            try (ResultSet keys = ps.getGeneratedKeys()) { if (keys.next()) id = keys.getLong(1); }
            audit.log(actor.id(), "ADD_ANNOUNCEMENT", aud + ": " + title.trim());
            return id;
        } catch (SQLException e) { throw Database.wrap(e); }
    }

    void deleteAnnouncement(User actor, long id) {
        String author = null;
        boolean found = false;
        try (PreparedStatement ps = db.conn.prepareStatement("SELECT author_id FROM announcements WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) { found = true; author = rs.getString(1); }
            }
        } catch (SQLException e) { throw Database.wrap(e); }
        if (!found) throw new IllegalArgumentException("Announcement not found.");
        if (!actor.is("ADMIN") && !actor.id().equals(author))
            throw new SecurityException("You can only delete your own announcements.");
        try (PreparedStatement ps = db.conn.prepareStatement("DELETE FROM announcements WHERE id = ?")) {
            ps.setLong(1, id);
            ps.executeUpdate();
        } catch (SQLException e) { throw Database.wrap(e); }
        audit.log(actor.id(), "DELETE_ANNOUNCEMENT", String.valueOf(id));
    }

    // =================================================================
    //  Assignments
    // =================================================================
    private record Assignment(long id, String subject, String title, String description,
                              LocalDate due, double max) {}

    private Optional<Assignment> findAssignment(long id) {
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT id, subject, title, description, due_date, max_score FROM assignments WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                return Optional.of(new Assignment(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getDate(5).toLocalDate(), rs.getDouble(6)));
            }
        } catch (SQLException e) { throw Database.wrap(e); }
    }

    List<Map<String, Object>> assignments(User actor, String subjectFilter) {
        boolean teacher = actor.is("TEACHER");
        boolean student = actor.is("STUDENT");
        if (teacher && (actor.subject() == null || actor.subject().isBlank())) return new ArrayList<>();

        StringBuilder sql = new StringBuilder(
                "SELECT a.id, a.subject, a.title, a.description, a.due_date, a.max_score, "
                        + "(SELECT COUNT(*) FROM submissions s WHERE s.assignment_id = a.id) AS submitted, "
                        + "(SELECT COUNT(*) FROM submissions s WHERE s.assignment_id = a.id AND s.score IS NULL) AS ungraded "
                        + "FROM assignments a");

        List<String> conds = new ArrayList<>();
        List<String> params = new ArrayList<>();
        if (teacher) { conds.add("LOWER(a.subject) = LOWER(?)"); params.add(actor.subject().trim()); }
        if (subjectFilter != null && !subjectFilter.isBlank()) {
            conds.add("LOWER(a.subject) = LOWER(?)"); params.add(subjectFilter.trim());
        }
        if (!conds.isEmpty()) sql.append(" WHERE ").append(String.join(" AND ", conds));
        sql.append(" ORDER BY a.due_date ").append(student ? "ASC" : "DESC").append(", a.id DESC LIMIT 500");

        List<Map<String, Object>> out = new ArrayList<>();
        Map<Long, LocalDate> dues = new LinkedHashMap<>();
        LocalDate today = LocalDate.now(clock);

        try (PreparedStatement ps = db.conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) ps.setString(i + 1, params.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    LocalDate due = rs.getDate("due_date").toLocalDate();
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id",          rs.getLong("id"));
                    m.put("subject",     rs.getString("subject"));
                    m.put("title",       rs.getString("title"));
                    m.put("description", rs.getString("description"));
                    m.put("dueDate",     due.toString());
                    m.put("maxScore",    rs.getDouble("max_score"));
                    if (!student) {
                        m.put("submissionCount", rs.getInt("submitted"));
                        m.put("ungradedCount",   rs.getInt("ungraded"));
                    }
                    dues.put(rs.getLong("id"), due);
                    out.add(m);
                }
            }
        } catch (SQLException e) { throw Database.wrap(e); }

        if (student) {
            Map<Long, Map<String, Object>> mine = new LinkedHashMap<>();
            try (PreparedStatement ps = db.conn.prepareStatement(
                    "SELECT assignment_id, content, submitted_at, score, feedback FROM submissions WHERE student_id = ?")) {
                ps.setString(1, actor.id());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long aid = rs.getLong("assignment_id");
                        LocalDate due = dues.get(aid);
                        if (due == null) continue;
                        Map<String, Object> sm = new LinkedHashMap<>();
                        sm.put("content", rs.getString("content"));
                        long at = rs.getLong("submitted_at");
                        sm.put("submittedAt", at);
                        double score = rs.getDouble("score");
                        sm.put("score", rs.wasNull() ? null : score);
                        sm.put("feedback", rs.getString("feedback"));
                        sm.put("late", at > dueEndMillis(due));
                        mine.put(aid, sm);
                    }
                }
            } catch (SQLException e) { throw Database.wrap(e); }

            for (Map<String, Object> m : out) {
                long id = (Long) m.get("id");
                Map<String, Object> s = mine.get(id);
                m.put("mySubmission", s);
                LocalDate due = dues.get(id);
                m.put("overdue", s == null && due != null && due.isBefore(today));
            }
        }
        return out;
    }

    long createAssignment(User actor, String subject, String title, String description,
                          String dueDate, double maxScore) {
        if (subject == null || subject.isBlank()) throw new IllegalArgumentException("Subject is required.");
        if (actor.is("STUDENT") || !SchoolService.canGrade(actor, subject))
            throw new SecurityException("You can only create assignments for your own subject.");
        if (title == null || title.isBlank()) throw new IllegalArgumentException("Title is required.");
        if (title.trim().length() > 120) throw new IllegalArgumentException("Title is too long (max 120).");
        if (description != null && description.trim().length() > 2000)
            throw new IllegalArgumentException("Instructions are too long (max 2000).");
        LocalDate due = parseDate(dueDate);
        if (Double.isNaN(maxScore) || maxScore <= 0 || maxScore > 1000)
            throw new IllegalArgumentException("Max score must be between 0 and 1000.");

        school.ensureSubject(subject);
        try (PreparedStatement ps = db.conn.prepareStatement(
                "INSERT INTO assignments(subject, title, description, due_date, max_score, created_by, created_at) "
                        + "VALUES (?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, subject.trim());
            ps.setString(2, title.trim());
            ps.setString(3, description == null || description.isBlank() ? null : description.trim());
            ps.setDate(4, Date.valueOf(due));
            ps.setDouble(5, maxScore);
            ps.setString(6, actor.id());
            ps.setLong(7, clock.millis());
            ps.executeUpdate();
            long id = 0;
            try (ResultSet keys = ps.getGeneratedKeys()) { if (keys.next()) id = keys.getLong(1); }
            audit.log(actor.id(), "ADD_ASSIGNMENT", subject.trim() + ": " + title.trim());
            return id;
        } catch (SQLException e) { throw Database.wrap(e); }
    }

    void updateAssignment(User actor, long id, String title, String description,
                          String dueDate, double maxScore) {
        Assignment a = findAssignment(id).orElseThrow(() -> new IllegalArgumentException("Assignment not found."));
        if (actor.is("STUDENT") || !SchoolService.canGrade(actor, a.subject()))
            throw new SecurityException("You can only update assignments of your own subject.");
        if (title == null || title.isBlank()) throw new IllegalArgumentException("Title is required.");
        if (title.trim().length() > 120) throw new IllegalArgumentException("Title is too long (max 120).");
        if (description != null && description.trim().length() > 2000)
            throw new IllegalArgumentException("Instructions are too long (max 2000).");
        LocalDate due = parseDate(dueDate);
        if (Double.isNaN(maxScore) || maxScore <= 0 || maxScore > 1000)
            throw new IllegalArgumentException("Max score must be between 0 and 1000.");

        try (PreparedStatement ps = db.conn.prepareStatement(
                "UPDATE assignments SET title = ?, description = ?, due_date = ?, max_score = ? WHERE id = ?")) {
            ps.setString(1, title.trim());
            ps.setString(2, description == null || description.isBlank() ? null : description.trim());
            ps.setDate(3, Date.valueOf(due));
            ps.setDouble(4, maxScore);
            ps.setLong(5, id);
            ps.executeUpdate();
        } catch (SQLException e) { throw Database.wrap(e); }
        audit.log(actor.id(), "UPDATE_ASSIGNMENT", a.subject() + ": " + title.trim());
    }

    void deleteAssignment(User actor, long id) {
        Assignment a = findAssignment(id).orElseThrow(() -> new IllegalArgumentException("Assignment not found."));
        if (actor.is("STUDENT") || !SchoolService.canGrade(actor, a.subject()))
            throw new SecurityException("You can only delete assignments of your own subject.");
        try (PreparedStatement ps = db.conn.prepareStatement("DELETE FROM assignments WHERE id = ?")) {
            ps.setLong(1, id);
            ps.executeUpdate();
        } catch (SQLException e) { throw Database.wrap(e); }
        audit.log(actor.id(), "DELETE_ASSIGNMENT", a.subject() + ": " + a.title());
    }

    /** Returns {assignment: {...}, submissions: [...]}. */
    Object submissions(User actor, long assignmentId) {
        Assignment a = findAssignment(assignmentId)
                .orElseThrow(() -> new IllegalArgumentException("Assignment not found."));
        if (actor.is("STUDENT") || !SchoolService.canGrade(actor, a.subject()))
            throw new SecurityException("You can only see submissions of your own subject.");

        Map<String, Object> assignmentMap = new LinkedHashMap<>();
        assignmentMap.put("id", a.id());
        assignmentMap.put("subject", a.subject());
        assignmentMap.put("title", a.title());
        assignmentMap.put("description", a.description());
        assignmentMap.put("dueDate", a.due().toString());
        assignmentMap.put("maxScore", a.max());

        Map<String, Map<String, Object>> bySid = new LinkedHashMap<>();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT student_id, content, submitted_at, score, feedback FROM submissions WHERE assignment_id = ?")) {
            ps.setLong(1, assignmentId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String sid = rs.getString("student_id");
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("submitted", true);
                    m.put("content", rs.getString("content"));
                    long at = rs.getLong("submitted_at");
                    m.put("submittedAt", at);
                    double score = rs.getDouble("score");
                    m.put("score", rs.wasNull() ? null : score);
                    m.put("feedback", rs.getString("feedback"));
                    m.put("late", at > dueEndMillis(a.due()));
                    bySid.put(sid, m);
                }
            }
        } catch (SQLException e) { throw Database.wrap(e); }

        List<Map<String, Object>> subs = new ArrayList<>();
        for (User s : school.students()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("studentId", s.id());
            m.put("name", s.name());
            Map<String, Object> saved = bySid.get(s.id());
            if (saved == null) {
                m.put("submitted", false);
            } else {
                m.putAll(saved);
            }
            subs.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assignment", assignmentMap);
        out.put("submissions", subs);
        return out;
    }

    // =================================================================
    //  Submissions
    // =================================================================
    Object submit(User actor, long assignmentId, String content) {
        if (!actor.is("STUDENT")) throw new SecurityException("Only students can submit work.");
        Assignment a = findAssignment(assignmentId)
                .orElseThrow(() -> new IllegalArgumentException("Assignment not found."));
        if (content == null || content.isBlank()) throw new IllegalArgumentException("Write your answer first.");
        if (content.trim().length() > 10_000) throw new IllegalArgumentException("Answer is too long (max 10000).");

        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT score FROM submissions WHERE assignment_id = ? AND student_id = ?")) {
            ps.setLong(1, assignmentId);
            ps.setString(2, actor.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    rs.getDouble(1);
                    if (!rs.wasNull()) throw new IllegalArgumentException("This work is already graded. Ask your teacher.");
                }
            }
        } catch (SQLException e) { throw Database.wrap(e); }

        long now = clock.millis();
        boolean late = now > dueEndMillis(a.due());

        try (PreparedStatement ps = db.conn.prepareStatement(
                "INSERT INTO submissions(assignment_id, student_id, content, submitted_at) VALUES (?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE content = VALUES(content), submitted_at = VALUES(submitted_at)")) {
            ps.setLong(1, assignmentId);
            ps.setString(2, actor.id());
            ps.setString(3, content.trim());
            ps.setLong(4, now);
            ps.executeUpdate();
        } catch (SQLException e) { throw Database.wrap(e); }
        audit.log(actor.id(), "SUBMIT_ASSIGNMENT", a.subject() + "/" + a.title());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("late", late);
        return out;
    }

    void gradeSubmission(User actor, long assignmentId, String studentId, double score, String feedback) {
        Assignment a = findAssignment(assignmentId)
                .orElseThrow(() -> new IllegalArgumentException("Assignment not found."));
        if (actor.is("STUDENT") || !SchoolService.canGrade(actor, a.subject()))
            throw new SecurityException("You can only grade your own subject.");
        if (Double.isNaN(score) || score < 0 || score > a.max())
            throw new IllegalArgumentException("Score must be between 0 and " + trim(a.max()) + ".");
        if (feedback != null && feedback.trim().length() > 500)
            throw new IllegalArgumentException("Feedback is too long (max 500).");

        try (PreparedStatement ps = db.conn.prepareStatement(
                "UPDATE submissions SET score = ?, feedback = ?, graded_by = ? WHERE assignment_id = ? AND student_id = ?")) {
            ps.setDouble(1, score);
            ps.setString(2, feedback == null || feedback.isBlank() ? null : feedback.trim());
            ps.setString(3, actor.id());
            ps.setLong(4, assignmentId);
            ps.setString(5, studentId);
            int updated = ps.executeUpdate();
            if (updated == 0) throw new IllegalArgumentException("Student has not submitted this assignment.");
        } catch (SQLException e) { throw Database.wrap(e); }
        audit.log(actor.id(), "GRADE_SUBMISSION",
                studentId + " " + a.subject() + "/" + a.title() + " = " + score);
    }
}