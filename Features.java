import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/*
 * =====================================================================
 *  Everything the web version needs on top of the console logic:
 *    SessionStore      - login tokens (stored hashed in MySQL)
 *    FeatureService    - attendance, assignments + submissions, announcements, dashboard
 *
 *  To add a NEW feature later:
 *    1. add a table in Database.createTables()  (Core.java)
 *    2. add methods here
 *    3. add routes in Api.java  (search for "ROUTES")
 *    4. add a page in frontend/features.js
 * =====================================================================
 */

final class NotFoundException extends RuntimeException {
    NotFoundException(String message) { super(message); }
}

// =====================================================================
//  Login sessions
// =====================================================================
final class SessionStore {
    private static final long TTL_MS = 12L * 60 * 60 * 1000;   // 12 hours
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Database db;
    private final Clock clock;

    SessionStore(Database db, Clock clock) { this.db = db; this.clock = clock; }

    String create(String userId) {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        long now = clock.millis();
        try {
            try (PreparedStatement ps = db.conn.prepareStatement("DELETE FROM sessions WHERE expires_at < ?")) {
                ps.setLong(1, now);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = db.conn.prepareStatement(
                    "INSERT INTO sessions(token_hash, user_id, created_at, expires_at) VALUES (?,?,?,?)")) {
                ps.setString(1, sha256(token));
                ps.setString(2, userId);
                ps.setLong(3, now);
                ps.setLong(4, now + TTL_MS);
                ps.executeUpdate();
            }
        } catch (SQLException e) { throw Database.wrap(e); }
        return token;
    }

    Optional<User> find(String token) {
        if (token == null || token.isBlank()) return Optional.empty();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT u.id, u.name, u.role, u.subject FROM sessions s JOIN users u ON u.id = s.user_id "
                        + "WHERE s.token_hash = ? AND s.expires_at > ?")) {
            ps.setString(1, sha256(token));
            ps.setLong(2, clock.millis());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(Database.mapUser(rs)) : Optional.empty();
            }
        } catch (SQLException e) { throw Database.wrap(e); }
    }

    void delete(String token) {
        if (token == null) return;
        try (PreparedStatement ps = db.conn.prepareStatement("DELETE FROM sessions WHERE token_hash = ?")) {
            ps.setString(1, sha256(token));
            ps.executeUpdate();
        } catch (SQLException e) { throw Database.wrap(e); }
    }

    private static String sha256(String s) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}

// =====================================================================
//  Attendance, assignments, announcements, dashboard
// =====================================================================
final class FeatureService {
    static final List<String> STATUSES = List.of("PRESENT", "ABSENT", "LATE", "EXCUSED");

    private final Database db;
    private final Clock clock;
    private final AuditLog audit;
    private final SchoolService school;
    private final ZoneId zone;

    FeatureService(Database db, Clock clock, AuditLog audit, SchoolService school, ZoneId zone) {
        this.db = db; this.clock = clock; this.audit = audit; this.school = school; this.zone = zone;
    }

    // ----- helpers -----

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static void requireGrader(User actor, String subject) {
        if (subject == null || subject.isBlank()) throw new IllegalArgumentException("Subject cannot be empty.");
        if (!SchoolService.canGrade(actor, subject)) {
            throw new SecurityException(actor.is("TEACHER")
                    ? "You can only manage your own subject (" + actor.subject() + ")."
                    : "You are not allowed to do this.");
        }
    }

    private static LocalDate parseDate(String s) {
        if (s == null || s.isBlank()) throw new IllegalArgumentException("Date is required (YYYY-MM-DD).");
        try { return LocalDate.parse(s.trim()); }
        catch (DateTimeParseException e) { throw new IllegalArgumentException("Date must look like 2026-11-12."); }
    }

    private long count(String sql, String... params) {
        try (PreparedStatement ps = db.conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setString(i + 1, params[i]);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : 0; }
        } catch (SQLException e) { throw Database.wrap(e); }
    }

    private boolean isLate(String dueDate, long submittedAt) {
        if (dueDate == null || dueDate.isBlank()) return false;
        LocalDate day = LocalDate.ofInstant(Instant.ofEpochMilli(submittedAt), zone);
        return day.isAfter(LocalDate.parse(dueDate));
    }

    // =================================================================
    //  Attendance
    // =================================================================

    /** All students for one subject + date, with the status already saved (or null). */
    List<Map<String, Object>> roster(User actor, String subject, String date) {
        requireGrader(actor, subject);
        LocalDate d = parseDate(date);
        Map<String, String[]> saved = new java.util.HashMap<>();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT student_id, status, note FROM attendance WHERE subject = ? AND att_date = ?")) {
            ps.setString(1, subject.trim());
            ps.setString(2, d.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) saved.put(rs.getString(1).toUpperCase(), new String[] {rs.getString(2), rs.getString(3)});
            }
        } catch (SQLException e) { throw Database.wrap(e); }

        List<Map<String, Object>> out = new ArrayList<>();
        for (User s : school.students()) {
            String[] row = saved.get(s.id().toUpperCase());
            out.add(map("studentId", s.id(), "name", s.name(),
                    "status", row == null ? null : row[0], "note", row == null ? null : row[1]));
        }
        return out;
    }

    /** Save (or clear, when status is blank) attendance for many students at once. */
    int saveAttendance(User actor, String subject, String date, List<?> records) {
        requireGrader(actor, subject);
        LocalDate d = parseDate(date);
        if (records == null || records.isEmpty()) throw new IllegalArgumentException("No attendance records sent.");
        Map<String, String> studentIds = new java.util.HashMap<>();
        for (User s : school.students()) studentIds.put(s.id().toUpperCase(), s.id());

        int saved = 0;
        try {
            db.conn.setAutoCommit(false);
            try (PreparedStatement up = db.conn.prepareStatement(
                         "INSERT INTO attendance(student_id, subject, att_date, status, note, marked_by) VALUES (?,?,?,?,?,?) "
                                 + "ON DUPLICATE KEY UPDATE status = VALUES(status), note = VALUES(note), marked_by = VALUES(marked_by)");
                 PreparedStatement del = db.conn.prepareStatement(
                         "DELETE FROM attendance WHERE student_id = ? AND subject = ? AND att_date = ?")) {
                for (Object o : records) {
                     if (!(o instanceof Map<?, ?> r))
                         throw new IllegalArgumentException("Each attendance record must be an object.");
                    Object sidObj = r.get("studentId");
                     String requestedId = sidObj == null ? "" : String.valueOf(sidObj).trim();
                     String sid = studentIds.get(requestedId.toUpperCase());
                     if (sid == null) throw new IllegalArgumentException("Student not found: " + requestedId);
                    Object stObj = r.get("status");
                    String status = stObj == null ? "" : String.valueOf(stObj).trim().toUpperCase();
                    if (status.isEmpty()) {
                        del.setString(1, sid); del.setString(2, subject.trim()); del.setString(3, d.toString());
                        del.executeUpdate();
                        continue;
                    }
                    if (!STATUSES.contains(status)) throw new IllegalArgumentException("Bad status: " + status);
                    Object noteObj = r.get("note");
                    String note = noteObj == null ? "" : String.valueOf(noteObj).trim();
                    if (note.length() > 200) note = note.substring(0, 200);
                    up.setString(1, sid);
                    up.setString(2, subject.trim());
                    up.setString(3, d.toString());
                    up.setString(4, status);
                    up.setString(5, note.isEmpty() ? null : note);
                    up.setString(6, actor.id());
                    up.executeUpdate();
                    saved++;
                }
            }
            db.conn.commit();
        } catch (SQLException e) {
            try { db.conn.rollback(); } catch (SQLException ignored) {}
            throw Database.wrap(e);
        } catch (RuntimeException e) {
            try { db.conn.rollback(); } catch (SQLException ignored) {}
            throw e;
        } finally {
            try { db.conn.setAutoCommit(true); } catch (SQLException ignored) {}
        }
        audit.log(actor.id(), "ATTENDANCE", subject.trim() + " " + d + " (" + saved + " students)");
        return saved;
    }

    /** One student's attendance history + per-subject summary. Rate = (present+late) / (total - excused). */
    Map<String, Object> studentAttendance(User viewer, String studentId) {
        if (viewer.is("STUDENT") && !viewer.id().equalsIgnoreCase(studentId))
            throw new SecurityException("Students can only see their own attendance.");
        User student = school.find(studentId).orElseThrow(() -> new IllegalArgumentException("Student not found."));
        if (!student.is("STUDENT")) throw new IllegalArgumentException("Student not found.");
        boolean teacher = viewer.is("TEACHER");

        List<Map<String, Object>> records = new ArrayList<>();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT subject, att_date, status, note FROM attendance WHERE student_id = ? "
                        + (teacher ? "AND subject = ? " : "") + "ORDER BY att_date DESC, subject LIMIT 200")) {
            ps.setString(1, student.id());
            if (teacher) ps.setString(2, viewer.subject() == null ? "" : viewer.subject());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next())
                    records.add(map("subject", rs.getString(1), "date", rs.getString(2),
                            "status", rs.getString(3), "note", rs.getString(4)));
            }
        } catch (SQLException e) { throw Database.wrap(e); }

        Map<String, int[]> counts = new java.util.TreeMap<>();   // [present, late, absent, excused]
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT subject, status, COUNT(*) FROM attendance WHERE student_id = ? "
                        + (teacher ? "AND subject = ? " : "") + "GROUP BY subject, status")) {
            ps.setString(1, student.id());
            if (teacher) ps.setString(2, viewer.subject() == null ? "" : viewer.subject());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int[] c = counts.computeIfAbsent(rs.getString(1), k -> new int[4]);
                    int slot = switch (rs.getString(2)) { case "PRESENT" -> 0; case "LATE" -> 1; case "ABSENT" -> 2; default -> 3; };
                    c[slot] = rs.getInt(3);
                }
            }
        } catch (SQLException e) { throw Database.wrap(e); }

        List<Map<String, Object>> summary = new ArrayList<>();
        int allAttended = 0, allDenominator = 0;
        for (Map.Entry<String, int[]> e : counts.entrySet()) {
            int[] c = e.getValue();
            int total = c[0] + c[1] + c[2] + c[3];
            int denominator = total - c[3];
            int attended = c[0] + c[1];
            allAttended += attended; allDenominator += denominator;
            summary.add(map("subject", e.getKey(), "present", c[0], "late", c[1], "absent", c[2], "excused", c[3],
                    "total", total, "rate", denominator == 0 ? null : 100.0 * attended / denominator));
        }
        return map("studentId", student.id(), "name", student.name(), "records", records, "summary", summary,
                "overallRate", allDenominator == 0 ? null : 100.0 * allAttended / allDenominator);
    }

    // =================================================================
    //  Assignments + submissions
    // =================================================================

    private Map<String, Object> loadAssignment(long id) {
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT id, subject, title, description, due_date, max_score, created_by, created_at "
                        + "FROM assignments WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new NotFoundException("Assignment not found.");
                return map("id", rs.getLong("id"), "subject", rs.getString("subject"), "title", rs.getString("title"),
                        "description", rs.getString("description"), "dueDate", rs.getString("due_date"),
                        "maxScore", rs.getDouble("max_score"), "createdBy", rs.getString("created_by"),
                        "createdAt", rs.getLong("created_at"));
            }
        } catch (SQLException e) { throw Database.wrap(e); }
    }

    List<Map<String, Object>> assignments(User viewer, String subject) {
        StringBuilder sql = new StringBuilder(
                "SELECT a.id, a.subject, a.title, a.description, a.due_date, a.max_score, a.created_by, a.created_at, "
                        + "(SELECT COUNT(*) FROM submissions x WHERE x.assignment_id = a.id) AS sub_count, "
                        + "(SELECT COUNT(*) FROM submissions x WHERE x.assignment_id = a.id AND x.score IS NULL) AS ungraded, "
                        + "s.content AS my_content, s.submitted_at AS my_submitted, s.score AS my_score, s.feedback AS my_feedback "
                        + "FROM assignments a LEFT JOIN submissions s ON s.assignment_id = a.id AND s.student_id = ? WHERE 1=1");
        List<String> params = new ArrayList<>();
        params.add(viewer.id());
        if (viewer.is("TEACHER")) { sql.append(" AND a.subject = ?"); params.add(viewer.subject() == null ? "" : viewer.subject()); }
        if (subject != null && !subject.isBlank()) { sql.append(" AND a.subject = ?"); params.add(subject.trim()); }
        sql.append(" ORDER BY a.created_at DESC, a.id DESC");

        String today = LocalDate.now(clock.withZone(zone)).toString();
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) ps.setString(i + 1, params.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String due = rs.getString("due_date");
                    Map<String, Object> m = map("id", rs.getLong("id"), "subject", rs.getString("subject"),
                            "title", rs.getString("title"), "description", rs.getString("description"),
                            "dueDate", due, "maxScore", rs.getDouble("max_score"),
                            "createdBy", rs.getString("created_by"), "createdAt", rs.getLong("created_at"),
                            "submissionCount", rs.getLong("sub_count"), "ungradedCount", rs.getLong("ungraded"));
                    if (viewer.is("STUDENT")) {
                        long submittedAt = rs.getLong("my_submitted");
                        boolean has = !rs.wasNull();
                        if (has) {
                            double sc = rs.getDouble("my_score");
                            boolean graded = !rs.wasNull();
                            m.put("mySubmission", map("content", rs.getString("my_content"), "submittedAt", submittedAt,
                                    "late", isLate(due, submittedAt), "score", graded ? sc : null,
                                    "feedback", rs.getString("my_feedback")));
                        } else {
                            m.put("mySubmission", null);
                        }
                        m.put("overdue", !has && due != null && due.compareTo(today) < 0);
                    }
                    out.add(m);
                }
            }
        } catch (SQLException e) { throw Database.wrap(e); }
        return out;
    }

    long createAssignment(User actor, String subject, String title, String description, String dueDate, double maxScore) {
        requireGrader(actor, subject);
        validateAssignment(title, description, maxScore);
        String due = dueDate == null || dueDate.isBlank() ? null : parseDate(dueDate).toString();
        school.ensureSubject(subject);
        try (PreparedStatement ps = db.conn.prepareStatement(
                "INSERT INTO assignments(subject, title, description, due_date, max_score, created_by, created_at) "
                        + "VALUES (?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, subject.trim());
            ps.setString(2, title.trim());
            ps.setString(3, description == null || description.isBlank() ? null : description.trim());
            ps.setString(4, due);
            ps.setDouble(5, maxScore);
            ps.setString(6, actor.id());
            ps.setLong(7, clock.millis());
            ps.executeUpdate();
            long id;
            try (ResultSet keys = ps.getGeneratedKeys()) { keys.next(); id = keys.getLong(1); }
            audit.log(actor.id(), "ADD_ASSIGNMENT", subject.trim() + " #" + id + " " + title.trim());
            return id;
        } catch (SQLException e) { throw Database.wrap(e); }
    }

    void updateAssignment(User actor, long id, String title, String description, String dueDate, double maxScore) {
        Map<String, Object> a = loadAssignment(id);
        requireGrader(actor, (String) a.get("subject"));
        validateAssignment(title, description, maxScore);
        String due = dueDate == null || dueDate.isBlank() ? null : parseDate(dueDate).toString();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "UPDATE assignments SET title = ?, description = ?, due_date = ?, max_score = ? WHERE id = ?")) {
            ps.setString(1, title.trim());
            ps.setString(2, description == null || description.isBlank() ? null : description.trim());
            ps.setString(3, due);
            ps.setDouble(4, maxScore);
            ps.setLong(5, id);
            ps.executeUpdate();
        } catch (SQLException e) { throw Database.wrap(e); }
        audit.log(actor.id(), "UPDATE_ASSIGNMENT", "#" + id);
    }

    void deleteAssignment(User actor, long id) {
        Map<String, Object> a = loadAssignment(id);
        requireGrader(actor, (String) a.get("subject"));
        try (PreparedStatement ps = db.conn.prepareStatement("DELETE FROM assignments WHERE id = ?")) {
            ps.setLong(1, id);
            ps.executeUpdate();
        } catch (SQLException e) { throw Database.wrap(e); }
        audit.log(actor.id(), "DELETE_ASSIGNMENT", "#" + id + " " + a.get("title"));
    }

    private static void validateAssignment(String title, String description, double maxScore) {
        if (title == null || title.isBlank()) throw new IllegalArgumentException("Title cannot be empty.");
        if (title.trim().length() > 120) throw new IllegalArgumentException("Title is too long (max 120).");
        if (description != null && description.length() > 5000)
            throw new IllegalArgumentException("Description is too long (max 5000).");
        if (Double.isNaN(maxScore) || maxScore <= 0 || maxScore > 1000)
            throw new IllegalArgumentException("Max score must be between 0 and 1000.");
    }

    /** Student hands in work. Can be re-submitted until the teacher has graded it. */
    Map<String, Object> submit(User student, long assignmentId, String content) {
        if (!student.is("STUDENT")) throw new SecurityException("Only students can submit work.");
        Map<String, Object> a = loadAssignment(assignmentId);
        if (content == null || content.isBlank()) throw new IllegalArgumentException("Write your answer first.");
        if (content.length() > 10_000) throw new IllegalArgumentException("Answer is too long (max 10000 characters).");
        try {
            try (PreparedStatement ps = db.conn.prepareStatement(
                    "SELECT score FROM submissions WHERE assignment_id = ? AND student_id = ?")) {
                ps.setLong(1, assignmentId);
                ps.setString(2, student.id());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        rs.getDouble(1);
                        if (!rs.wasNull()) throw new IllegalArgumentException("This work is already graded and cannot be changed.");
                    }
                }
            }
            long now = clock.millis();
            try (PreparedStatement ps = db.conn.prepareStatement(
                    "INSERT INTO submissions(assignment_id, student_id, content, submitted_at) VALUES (?,?,?,?) "
                            + "ON DUPLICATE KEY UPDATE content = VALUES(content), submitted_at = VALUES(submitted_at)")) {
                ps.setLong(1, assignmentId);
                ps.setString(2, student.id());
                ps.setString(3, content.trim());
                ps.setLong(4, now);
                ps.executeUpdate();
            }
            boolean late = isLate((String) a.get("dueDate"), now);
            audit.log(student.id(), "SUBMIT_WORK", "#" + assignmentId + (late ? " (late)" : ""));
            return map("late", late, "submittedAt", now);
        } catch (SQLException e) { throw Database.wrap(e); }
    }

    Map<String, Object> submissions(User actor, long assignmentId) {
        Map<String, Object> a = loadAssignment(assignmentId);
        requireGrader(actor, (String) a.get("subject"));
        String due = (String) a.get("dueDate");
        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT u.id, u.name, s.content, s.submitted_at, s.score, s.feedback FROM users u "
                        + "LEFT JOIN submissions s ON s.student_id = u.id AND s.assignment_id = ? "
                        + "WHERE u.role = 'STUDENT' ORDER BY u.id")) {
            ps.setLong(1, assignmentId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long at = rs.getLong("submitted_at");
                    boolean submitted = !rs.wasNull();
                    double sc = rs.getDouble("score");
                    boolean graded = !rs.wasNull();
                    rows.add(map("studentId", rs.getString("id"), "name", rs.getString("name"),
                            "submitted", submitted, "content", rs.getString("content"),
                            "submittedAt", submitted ? at : null, "late", submitted && isLate(due, at),
                            "score", graded ? sc : null, "feedback", rs.getString("feedback")));
                }
            }
        } catch (SQLException e) { throw Database.wrap(e); }
        return map("assignment", a, "submissions", rows);
    }

    void gradeSubmission(User actor, long assignmentId, String studentId, double score, String feedback) {
        Map<String, Object> a = loadAssignment(assignmentId);
        requireGrader(actor, (String) a.get("subject"));
        double max = (Double) a.get("maxScore");
        if (Double.isNaN(score) || score < 0 || score > max)
            throw new IllegalArgumentException("Score must be between 0 and " + max + ".");
        if (feedback != null && feedback.length() > 500) throw new IllegalArgumentException("Feedback is too long (max 500).");
        User s = school.find(studentId).orElseThrow(() -> new IllegalArgumentException("Student not found."));
        try (PreparedStatement ps = db.conn.prepareStatement(
                "UPDATE submissions SET score = ?, feedback = ?, graded_by = ?, graded_at = ? "
                        + "WHERE assignment_id = ? AND student_id = ?")) {
            ps.setDouble(1, score);
            ps.setString(2, feedback == null || feedback.isBlank() ? null : feedback.trim());
            ps.setString(3, actor.id());
            ps.setLong(4, clock.millis());
            ps.setLong(5, assignmentId);
            ps.setString(6, s.id());
            if (ps.executeUpdate() == 0) throw new IllegalArgumentException("This student has not submitted yet.");
        } catch (SQLException e) { throw Database.wrap(e); }
        audit.log(actor.id(), "GRADE_SUBMISSION", "#" + assignmentId + " " + s.id() + " = " + score);
    }

    // =================================================================
    //  Announcements
    // =================================================================

    List<Map<String, Object>> announcements(User viewer, int limit) {
        String where = viewer.is("ADMIN") ? "" : viewer.is("TEACHER")
                ? "WHERE audience IN ('ALL','TEACHER') OR author_id = ? "
                : "WHERE audience IN ('ALL','STUDENT') ";
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "SELECT id, title, body, audience, author_id, author_name, created_at FROM announcements "
                        + where + "ORDER BY created_at DESC, id DESC LIMIT ?")) {
            int i = 1;
            if (viewer.is("TEACHER")) ps.setString(i++, viewer.id());
            ps.setInt(i, Math.max(1, Math.min(limit, 200)));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next())
                    out.add(map("id", rs.getLong("id"), "title", rs.getString("title"), "body", rs.getString("body"),
                            "audience", rs.getString("audience"), "authorId", rs.getString("author_id"),
                            "authorName", rs.getString("author_name"), "createdAt", rs.getLong("created_at")));
            }
        } catch (SQLException e) { throw Database.wrap(e); }
        return out;
    }

    long postAnnouncement(User actor, String title, String body, String audience) {
        if (actor.is("STUDENT")) throw new SecurityException("Students cannot post announcements.");
        String aud = audience == null || audience.isBlank() ? "ALL" : audience.trim().toUpperCase();
        if (!aud.equals("ALL") && !aud.equals("TEACHER") && !aud.equals("STUDENT"))
            throw new IllegalArgumentException("Audience must be ALL, TEACHER or STUDENT.");
        if (actor.is("TEACHER") && !aud.equals("STUDENT"))
            throw new SecurityException("Teachers can post announcements to students only.");
        if (title == null || title.isBlank()) throw new IllegalArgumentException("Title cannot be empty.");
        if (title.trim().length() > 120) throw new IllegalArgumentException("Title is too long (max 120).");
        if (body == null || body.isBlank()) throw new IllegalArgumentException("Message cannot be empty.");
        if (body.length() > 5000) throw new IllegalArgumentException("Message is too long (max 5000).");
        try (PreparedStatement ps = db.conn.prepareStatement(
                "INSERT INTO announcements(title, body, audience, author_id, author_name, created_at) VALUES (?,?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, title.trim());
            ps.setString(2, body.trim());
            ps.setString(3, aud);
            ps.setString(4, actor.id());
            ps.setString(5, actor.name());
            ps.setLong(6, clock.millis());
            ps.executeUpdate();
            long id;
            try (ResultSet keys = ps.getGeneratedKeys()) { keys.next(); id = keys.getLong(1); }
            audit.log(actor.id(), "POST_ANNOUNCEMENT", "#" + id + " " + title.trim());
            return id;
        } catch (SQLException e) { throw Database.wrap(e); }
    }

    void deleteAnnouncement(User actor, long id) {
        String author;
        try (PreparedStatement ps = db.conn.prepareStatement("SELECT author_id FROM announcements WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new NotFoundException("Announcement not found.");
                author = rs.getString(1);
            }
        } catch (SQLException e) { throw Database.wrap(e); }
        if (!actor.is("ADMIN") && !actor.id().equals(author))
            throw new SecurityException("You can only delete your own announcements.");
        try (PreparedStatement ps = db.conn.prepareStatement("DELETE FROM announcements WHERE id = ?")) {
            ps.setLong(1, id);
            ps.executeUpdate();
        } catch (SQLException e) { throw Database.wrap(e); }
        audit.log(actor.id(), "DELETE_ANNOUNCEMENT", "#" + id);
    }

    // =================================================================
    //  Dashboard (numbers differ by role)
    // =================================================================

    Map<String, Object> dashboard(User viewer) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (viewer.is("ADMIN")) {
            d.put("admins", count("SELECT COUNT(*) FROM users WHERE role = 'ADMIN'"));
            d.put("teachers", count("SELECT COUNT(*) FROM users WHERE role = 'TEACHER'"));
            d.put("students", count("SELECT COUNT(*) FROM users WHERE role = 'STUDENT'"));
            d.put("subjects", count("SELECT COUNT(*) FROM subjects"));
            d.put("gradeEntries", count("SELECT COUNT(*) FROM grade_components"));
            d.put("assignments", count("SELECT COUNT(*) FROM assignments"));
            d.put("ungradedSubmissions", count("SELECT COUNT(*) FROM submissions WHERE score IS NULL"));
            d.put("top", school.topN(viewer, 3));
            d.put("stats", school.classStats(viewer));
        } else if (viewer.is("TEACHER")) {
            String subj = viewer.subject() == null ? "" : viewer.subject();
            d.put("subject", viewer.subject());
            d.put("students", count("SELECT COUNT(*) FROM users WHERE role = 'STUDENT'"));
            d.put("gradeEntries", count("SELECT COUNT(*) FROM grade_components WHERE subject = ?", subj));
            d.put("assignments", count("SELECT COUNT(*) FROM assignments WHERE subject = ?", subj));
            d.put("ungradedSubmissions", count("SELECT COUNT(*) FROM submissions s JOIN assignments a ON a.id = s.assignment_id "
                    + "WHERE a.subject = ? AND s.score IS NULL", subj));
            d.put("top", school.topN(viewer, 3));
            d.put("stats", school.classStats(viewer));
        } else {
            List<SubjectGrade> grades = school.getAllSubjectGrades(viewer, viewer.id());
            double avg = grades.stream().mapToDouble(SubjectGrade::score).average().orElse(Double.NaN);
            d.put("subjects", grades.size());
            d.put("average", Double.isNaN(avg) ? null : avg);
            d.put("gpa", grades.isEmpty() ? null : school.gpaOf(grades));
            d.put("rank", school.rankOf(viewer, viewer.id()).orElse(null));
            d.put("attendanceRate", studentAttendance(viewer, viewer.id()).get("overallRate"));
            d.put("pendingAssignments", count("SELECT COUNT(*) FROM assignments a WHERE NOT EXISTS "
                    + "(SELECT 1 FROM submissions s WHERE s.assignment_id = a.id AND s.student_id = ?)", viewer.id()));
        }
        return d;
    }
}