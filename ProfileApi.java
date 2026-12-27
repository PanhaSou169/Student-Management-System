import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;

/*
 * New API routes (MySQL version):
 *
 *   Announcements with an "important notice" flag
 *     GET    /api/notices                  list (important first)
 *     POST   /api/notices                  staff post  {title, body, audience, important}
 *     DELETE /api/notices/{id}             admin or the author
 *
 *   Student self-service
 *     GET    /api/me/profile               my information
 *     PUT    /api/me/profile               update permitted details only
 *     GET    /api/me/subjects              enrolled subjects (+ teacher, credits, score)
 *     GET    /api/me/reports               my "incorrect information" reports
 *     POST   /api/me/reports               send a report
 *
 *   Classes (7A, 7B ... 12A ...)
 *     GET    /api/classes                  list, naturally sorted, with student counts
 *     POST   /api/classes                  admin: {names:"7A, 7B"} or {name, description}
 *     DELETE /api/classes/{name}           admin: students become unassigned
 *     GET    /api/classes/{name}/students  staff: members of one class
 *     PUT    /api/classes/{name}/students  admin: {students:"S001\nS002"} sets the members
 *
 *   Admin
 *     GET    /api/records                  students + subjects + reports
 *     PUT    /api/records/{id}             correct a student record
 *     PUT    /api/records/{id}/subjects    set enrolled subjects ("a\nb\nc")
 *     POST   /api/records/reports/{id}/resolve   {status, note, apply}
 *
 * HOW TO CONNECT IT (one line in ApiServer.handleApi, right after
 * "User me = authenticate(ex);"):
 *
 *     if (ProfileApi.handle(ex, method, path, q, me)) return;
 *
 * The tables are created automatically the first time one of these routes is used.
 */
final class ProfileApi {
    private ProfileApi() {}

    private static boolean ready = false;

    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final Pattern PHONE = Pattern.compile("^[0-9+()\\-\\s]{6,20}$");
    private static final Set<String> REPORT_FIELDS = Set.of("name", "id", "dateOfBirth", "email", "phone",
            "address", "guardianName", "guardianPhone", "subjects", "grades", "other");
    /** report field -> student_profiles column (fixed list, so no SQL injection) */
    private static final Map<String, String> COLUMN = Map.of(
            "email", "email", "phone", "phone", "address", "address", "dateOfBirth", "date_of_birth",
            "guardianName", "guardian_name", "guardianPhone", "guardian_phone");

    // ================================================================
    //  Router
    // ================================================================
    static boolean handle(HttpExchange ex, String method, String path, Map<String, String> q, User me)
            throws IOException {
        boolean ours = path.equals("/notices") || path.startsWith("/notices/")
                || path.startsWith("/me/") || path.equals("/records") || path.startsWith("/records/")
                || path.equals("/classes") || path.startsWith("/classes/");
        if (!ours) return false;
        try {
            ensureReady();

            // ---- notices ----
            if (path.equals("/notices") && method.equals("GET")) { listNotices(ex, me); return true; }
            if (path.equals("/notices") && method.equals("POST")) { addNotice(ex, me); return true; }
            if (path.startsWith("/notices/") && method.equals("DELETE")) {
                deleteNotice(ex, me, parseId(path.substring("/notices/".length()))); return true;
            }

            // ---- classes ----
            if (path.equals("/classes") && method.equals("GET")) { listClasses(ex); return true; }
            if (path.equals("/classes") && method.equals("POST")) { createClasses(ex, me); return true; }
            if (path.startsWith("/classes/") && path.endsWith("/students")) {
                String raw = path.substring("/classes/".length(), path.length() - "/students".length());
                if (method.equals("GET")) { classMembers(ex, me, raw); return true; }
                if (method.equals("PUT")) { setClassMembers(ex, me, raw); return true; }
            }
            if (path.startsWith("/classes/") && method.equals("DELETE")) {
                deleteClass(ex, me, path.substring("/classes/".length())); return true;
            }

            // ---- student & teacher self-service ----
            if (path.equals("/me/profile") && method.equals("GET")) {
                requireProfileOwner(me);
                Map<String, Object> p = profileOf(me.id(), me.name());
                p.put("role", me.role());
                p.put("subject", me.subject());
                if (me.is("STUDENT")) p.put("subjectCount", enrolledSubjects(me.id()).size());
                ApiServer.json(ex, 200, p); return true;
            }
            if (path.equals("/me/profile") && method.equals("PUT")) { putMyProfile(ex, me); return true; }
            if (path.equals("/me/subjects") && method.equals("GET")) {
                requireStudent(me);
                ApiServer.json(ex, 200, enrolledSubjects(me.id())); return true;
            }
            if (path.equals("/me/reports") && method.equals("GET")) {
                requireProfileOwner(me);
                ApiServer.json(ex, 200, queryReports(me.id(), 100)); return true;
            }
            if (path.equals("/me/reports") && method.equals("POST")) { addReport(ex, me); return true; }

            // ---- admin ----
            if (path.equals("/records") && method.equals("GET")) { listRecords(ex, me); return true; }
            if (path.startsWith("/records/reports/") && path.endsWith("/resolve") && method.equals("POST")) {
                String id = path.substring("/records/reports/".length(), path.length() - "/resolve".length());
                resolveReport(ex, me, parseId(id)); return true;
            }
            if (path.startsWith("/records/") && path.endsWith("/subjects") && method.equals("PUT")) {
                String id = path.substring("/records/".length(), path.length() - "/subjects".length());
                putRecordSubjects(ex, me, id); return true;
            }
            if (path.startsWith("/records/") && method.equals("PUT")) {
                putRecord(ex, me, path.substring("/records/".length())); return true;
            }
        } catch (SQLException e) {
            throw Database.wrap(e);
        }
        throw new ApiServer.ApiException(404, "Not found.");
    }

    /** called by Api.java before it reads the class tables (attendance roster) */
    static void ensureReady() throws SQLException { ensureSchema(); }

    // ================================================================
    //  Schema (created on first use, safe to repeat)
    // ================================================================
    private static synchronized void ensureSchema() throws SQLException {
        if (ready) return;
        Connection c = ApiServer.db.conn;
        String tail = ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci";
        try (Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS announcements ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + "title VARCHAR(120) NOT NULL,"
                    + "body TEXT NOT NULL,"
                    + "audience ENUM('ALL','TEACHER','STUDENT') NOT NULL DEFAULT 'ALL',"
                    + "author_id VARCHAR(10) NULL,"
                    + "author_name VARCHAR(100) NULL,"
                    + "created_at BIGINT NOT NULL,"
                    + "important TINYINT(1) NOT NULL DEFAULT 0" + tail);
            st.execute("CREATE TABLE IF NOT EXISTS classes ("
                    + "name VARCHAR(20) PRIMARY KEY,"
                    + "description VARCHAR(100) NULL,"
                    + "created_at BIGINT NOT NULL" + tail);
            st.execute("CREATE TABLE IF NOT EXISTS student_profiles ("
                    + "student_id VARCHAR(10) PRIMARY KEY,"
                    + "email VARCHAR(100) NULL,"
                    + "phone VARCHAR(30) NULL,"
                    + "address VARCHAR(200) NULL,"
                    + "date_of_birth DATE NULL,"
                    + "guardian_name VARCHAR(100) NULL,"
                    + "guardian_phone VARCHAR(30) NULL,"
                    + "updated_at BIGINT NOT NULL DEFAULT 0,"
                    + "CONSTRAINT fk_prof_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE"
                    + tail);
            st.execute("CREATE TABLE IF NOT EXISTS student_classes ("
                    + "student_id VARCHAR(10) PRIMARY KEY,"
                    + "class_name VARCHAR(20) NOT NULL,"
                    + "CONSTRAINT fk_sc_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE,"
                    + "CONSTRAINT fk_sc_class FOREIGN KEY (class_name) REFERENCES classes(name) "
                    + "ON DELETE CASCADE ON UPDATE CASCADE" + tail);
            st.execute("CREATE TABLE IF NOT EXISTS enrollments ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + "student_id VARCHAR(10) NOT NULL,"
                    + "subject VARCHAR(60) NOT NULL,"
                    + "UNIQUE KEY uq_enr (student_id, subject),"
                    + "CONSTRAINT fk_enr_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE"
                    + tail);
            st.execute("CREATE TABLE IF NOT EXISTS correction_requests ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + "student_id VARCHAR(10) NOT NULL,"
                    + "field_name VARCHAR(30) NOT NULL,"
                    + "current_value VARCHAR(255) NULL,"
                    + "proposed_value VARCHAR(255) NULL,"
                    + "message VARCHAR(500) NULL,"
                    + "status ENUM('PENDING','RESOLVED','REJECTED') NOT NULL DEFAULT 'PENDING',"
                    + "admin_note VARCHAR(300) NULL,"
                    + "created_at BIGINT NOT NULL,"
                    + "resolved_by VARCHAR(10) NULL,"
                    + "resolved_at BIGINT NULL,"
                    + "CONSTRAINT fk_corr_student FOREIGN KEY (student_id) REFERENCES users(id) ON DELETE CASCADE"
                    + tail);
        }
        // older databases: add announcements.important if it is missing
        boolean hasImportant;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'announcements' AND column_name = 'important'");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            hasImportant = rs.getInt(1) > 0;
        }
        if (!hasImportant) {
            try (Statement st = c.createStatement()) {
                st.execute("ALTER TABLE announcements ADD COLUMN important TINYINT(1) NOT NULL DEFAULT 0");
            }
        }
        ready = true;
    }

    // ================================================================
    //  Notices (announcements)
    // ================================================================
    private static void listNotices(HttpExchange ex, User me) throws SQLException, IOException {
        boolean admin = me.is("ADMIN");
        String sql = "SELECT a.id, a.title, a.body, a.audience, a.author_id, a.author_name, a.created_at, "
                + "a.important, u.role AS author_role FROM announcements a "
                + "LEFT JOIN users u ON u.id = a.author_id"
                + (admin ? "" : " WHERE a.audience = 'ALL' OR a.audience = ? OR a.author_id = ?")
                + " ORDER BY a.important DESC, a.created_at DESC LIMIT 200";
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(sql)) {
            if (!admin) { ps.setString(1, me.role()); ps.setString(2, me.id()); }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("title", rs.getString("title"));
                    m.put("body", rs.getString("body"));
                    m.put("audience", rs.getString("audience"));
                    m.put("authorId", rs.getString("author_id"));
                    m.put("authorName", rs.getString("author_name"));
                    m.put("authorRole", rs.getString("author_role"));
                    m.put("createdAt", rs.getLong("created_at"));
                    m.put("important", rs.getInt("important") == 1);
                    out.add(m);
                }
            }
        }
        ApiServer.json(ex, 200, out);
    }

    private static void addNotice(HttpExchange ex, User me) throws SQLException, IOException {
        if (me.is("STUDENT")) throw new SecurityException("Only teachers and admins can post announcements.");
        Map<String, Object> b = ApiServer.body(ex);
        String title = ApiServer.str(b, "title").trim();
        String body = ApiServer.str(b, "body").trim();
        if (title.isEmpty() || body.isEmpty()) throw new IllegalArgumentException("Title and description are required.");
        if (title.length() > 120) throw new IllegalArgumentException("Title is too long (max 120).");
        if (body.length() > 2000) throw new IllegalArgumentException("Description is too long (max 2000).");
        String audience = "STUDENT";
        if (me.is("ADMIN")) {
            audience = ApiServer.str(b, "audience").toUpperCase();
            if (!audience.equals("ALL") && !audience.equals("STUDENT") && !audience.equals("TEACHER")) audience = "ALL";
        }
        boolean important = flag(b, "important");
        long id;
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                "INSERT INTO announcements(title, body, audience, author_id, author_name, created_at, important) "
                        + "VALUES (?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, title);
            ps.setString(2, body);
            ps.setString(3, audience);
            ps.setString(4, me.id());
            ps.setString(5, me.name());
            ps.setLong(6, System.currentTimeMillis());
            ps.setInt(7, important ? 1 : 0);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) { keys.next(); id = keys.getLong(1); }
        }
        audit(me, "ADD_NOTICE", (important ? "[important] " : "") + title);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "OK");
        out.put("id", id);
        ApiServer.json(ex, 201, out);
    }

    private static void deleteNotice(HttpExchange ex, User me, long id) throws SQLException, IOException {
        String author = null;
        boolean found = false;
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                "SELECT author_id FROM announcements WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) { found = true; author = rs.getString(1); }
            }
        }
        if (!found) throw new ApiServer.ApiException(404, "Announcement not found.");
        if (!me.is("ADMIN") && !me.id().equals(author))
            throw new SecurityException("You can only delete your own announcements.");
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement("DELETE FROM announcements WHERE id = ?")) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
        audit(me, "DELETE_NOTICE", String.valueOf(id));
        ApiServer.ok(ex);
    }

    // ================================================================
    //  Student profile, subjects, reports
    // ================================================================
    private static Map<String, Object> profileOf(String id, String name) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                "SELECT email, phone, address, date_of_birth, guardian_name, guardian_phone "
                        + "FROM student_profiles WHERE student_id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                boolean has = rs.next();
                m.put("email", has ? rs.getString("email") : null);
                m.put("phone", has ? rs.getString("phone") : null);
                m.put("address", has ? rs.getString("address") : null);
                m.put("dateOfBirth", has ? rs.getString("date_of_birth") : null);
                m.put("guardianName", has ? rs.getString("guardian_name") : null);
                m.put("guardianPhone", has ? rs.getString("guardian_phone") : null);
            }
        }
        m.put("className", classOf(id));
        return m;
    }

    private static void putMyProfile(HttpExchange ex, User me) throws SQLException, IOException {
        requireProfileOwner(me);
        Map<String, Object> b = ApiServer.body(ex);
        // students may change contact details only: never name, ID, date of birth or subjects
        String email = emailOrNull(ApiServer.str(b, "email"));
        String phone = phoneOrNull(ApiServer.str(b, "phone"), "Phone");
        String address = textOrNull(ApiServer.str(b, "address"), 200, "Address");
        String gName = textOrNull(ApiServer.str(b, "guardianName"), 100,
                me.is("TEACHER") ? "Emergency contact name" : "Guardian name");
        String gPhone = phoneOrNull(ApiServer.str(b, "guardianPhone"),
                me.is("TEACHER") ? "Emergency contact phone" : "Guardian phone");
        if (me.is("TEACHER")) {
            LocalDate dob = dobOrNull(ApiServer.str(b, "dateOfBirth"));
            try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                    "INSERT INTO student_profiles(student_id, email, phone, address, date_of_birth, guardian_name, guardian_phone, updated_at) "
                            + "VALUES (?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE email = VALUES(email), phone = VALUES(phone), "
                            + "address = VALUES(address), date_of_birth = VALUES(date_of_birth), "
                            + "guardian_name = VALUES(guardian_name), guardian_phone = VALUES(guardian_phone), updated_at = VALUES(updated_at)")) {
                ps.setString(1, me.id());
                ps.setString(2, email);
                ps.setString(3, phone);
                ps.setString(4, address);
                if (dob == null) ps.setNull(5, Types.DATE); else ps.setDate(5, java.sql.Date.valueOf(dob));
                ps.setString(6, gName);
                ps.setString(7, gPhone);
                ps.setLong(8, System.currentTimeMillis());
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                    "INSERT INTO student_profiles(student_id, email, phone, address, guardian_name, guardian_phone, updated_at) "
                            + "VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE email = VALUES(email), phone = VALUES(phone), "
                            + "address = VALUES(address), guardian_name = VALUES(guardian_name), "
                            + "guardian_phone = VALUES(guardian_phone), updated_at = VALUES(updated_at)")) {
                ps.setString(1, me.id());
                ps.setString(2, email);
                ps.setString(3, phone);
                ps.setString(4, address);
                ps.setString(5, gName);
                ps.setString(6, gPhone);
                ps.setLong(7, System.currentTimeMillis());
                ps.executeUpdate();
            }
        }
        audit(me, "UPDATE_PROFILE", me.id());
        ApiServer.ok(ex);
    }

    /** enrolled subjects plus any subject the student already has grades in */
    private static List<Map<String, Object>> enrolledSubjects(String studentId) throws SQLException {
        Connection c = ApiServer.db.conn;
        Map<String, Double> scores = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, Boolean> names = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        try (PreparedStatement ps = c.prepareStatement("SELECT subject FROM enrollments WHERE student_id = ?")) {
            ps.setString(1, studentId);
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) names.put(rs.getString(1), true); }
        }
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT subject, SUM(score * weight) / SUM(weight) FROM grade_components "
                        + "WHERE student_id = ? GROUP BY subject")) {
            ps.setString(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) { names.put(rs.getString(1), true); scores.put(rs.getString(1), rs.getDouble(2)); }
            }
        }
        Map<String, Double> credits = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT name, credits FROM subjects")) {
            while (rs.next()) credits.put(rs.getString(1), rs.getDouble(2));
        }
        Map<String, List<String>> teachers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT subject, name FROM users WHERE role = 'TEACHER' AND subject IS NOT NULL")) {
            while (rs.next()) teachers.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (String s : names.keySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("subject", s);
            m.put("credits", credits.getOrDefault(s, 1.0));
            m.put("teachers", teachers.getOrDefault(s, new ArrayList<>()));
            Double sc = scores.get(s);
            m.put("score", sc);
            m.put("letter", sc == null ? null : GradeCalculator.letter(sc));
            out.add(m);
        }
        return out;
    }

    private static List<Map<String, Object>> queryReports(String studentId, int limit) throws SQLException {
        String sql = "SELECT r.id, r.student_id, u.name AS student_name, r.field_name, r.current_value, "
                + "r.proposed_value, r.message, r.status, r.admin_note, r.created_at "
                + "FROM correction_requests r LEFT JOIN users u ON u.id = r.student_id"
                + (studentId != null ? " WHERE r.student_id = ?" : "")
                + " ORDER BY (r.status = 'PENDING') DESC, r.created_at DESC LIMIT " + limit;
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(sql)) {
            if (studentId != null) ps.setString(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("studentId", rs.getString("student_id"));
                    m.put("studentName", rs.getString("student_name"));
                    m.put("field", rs.getString("field_name"));
                    m.put("currentValue", rs.getString("current_value"));
                    m.put("proposedValue", rs.getString("proposed_value"));
                    m.put("message", rs.getString("message"));
                    m.put("status", rs.getString("status"));
                    m.put("adminNote", rs.getString("admin_note"));
                    m.put("createdAt", rs.getLong("created_at"));
                    out.add(m);
                }
            }
        }
        return out;
    }

    private static void addReport(HttpExchange ex, User me) throws SQLException, IOException {
        requireProfileOwner(me);
        Map<String, Object> b = ApiServer.body(ex);
        String field = ApiServer.str(b, "field");
        if (!REPORT_FIELDS.contains(field)) throw new IllegalArgumentException("Choose what is wrong.");
        String current = textOrNull(ApiServer.str(b, "currentValue"), 255, "Current value");
        String proposed = textOrNull(ApiServer.str(b, "proposedValue"), 255, "Correct value");
        String message = textOrNull(ApiServer.str(b, "message"), 500, "Details");
        if (proposed == null && message == null)
            throw new IllegalArgumentException("Tell us what the correct information is.");
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                "INSERT INTO correction_requests(student_id, field_name, current_value, proposed_value, message, created_at) "
                        + "VALUES (?,?,?,?,?,?)")) {
            ps.setString(1, me.id());
            ps.setString(2, field);
            ps.setString(3, current);
            ps.setString(4, proposed);
            ps.setString(5, message);
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        }
        audit(me, "REPORT_INFO", me.id() + " " + field);
        ApiServer.ok(ex);
    }

    // ================================================================
    //  Admin: student records
    // ================================================================
    private static void listRecords(HttpExchange ex, User me) throws SQLException, IOException {
        requireAdmin(me);
        Connection c = ApiServer.db.conn;
        Map<String, List<String>> enr = new TreeMap<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT student_id, subject FROM enrollments ORDER BY subject")) {
            while (rs.next()) enr.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
        }
        List<Map<String, Object>> students = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT u.id, u.name, p.email, p.phone, p.address, p.date_of_birth, p.guardian_name, p.guardian_phone, "
                             + "sc.class_name FROM users u LEFT JOIN student_profiles p ON p.student_id = u.id "
                             + "LEFT JOIN student_classes sc ON sc.student_id = u.id "
                             + "WHERE u.role = 'STUDENT' ORDER BY u.id")) {
            while (rs.next()) {
                Map<String, Object> m = new LinkedHashMap<>();
                String id = rs.getString("id");
                m.put("id", id);
                m.put("name", rs.getString("name"));
                m.put("email", rs.getString("email"));
                m.put("phone", rs.getString("phone"));
                m.put("address", rs.getString("address"));
                m.put("dateOfBirth", rs.getString("date_of_birth"));
                m.put("guardianName", rs.getString("guardian_name"));
                m.put("guardianPhone", rs.getString("guardian_phone"));
                m.put("className", rs.getString("class_name"));
                m.put("subjects", enr.getOrDefault(id, new ArrayList<>()));
                students.add(m);
            }
        }
        List<String> subjects = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT name FROM subjects ORDER BY name")) {
            while (rs.next()) subjects.add(rs.getString(1));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("students", students);
        out.put("subjects", subjects);
        out.put("reports", queryReports(null, 200));
        ApiServer.json(ex, 200, out);
    }

    private static String requireStudentId(String raw) throws SQLException {
        String id = raw.trim();
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                "SELECT id FROM users WHERE UPPER(id) = UPPER(?) AND role = 'STUDENT'")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new ApiServer.ApiException(404, "Student not found.");
                return rs.getString(1);
            }
        }
    }

    private static void putRecord(HttpExchange ex, User me, String rawId) throws SQLException, IOException {
        requireAdmin(me);
        String id = requireStudentId(rawId);
        Map<String, Object> b = ApiServer.body(ex);
        String name = ApiServer.str(b, "name").trim();
        if (name.isEmpty()) throw new IllegalArgumentException("Name cannot be empty.");
        if (name.length() > 100) throw new IllegalArgumentException("Name is too long (max 100).");
        LocalDate dob = dobOrNull(ApiServer.str(b, "dateOfBirth"));
        String email = emailOrNull(ApiServer.str(b, "email"));
        String phone = phoneOrNull(ApiServer.str(b, "phone"), "Phone");
        String address = textOrNull(ApiServer.str(b, "address"), 200, "Address");
        String gName = textOrNull(ApiServer.str(b, "guardianName"), 100, "Guardian name");
        String gPhone = phoneOrNull(ApiServer.str(b, "guardianPhone"), "Guardian phone");
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement("UPDATE users SET name = ? WHERE id = ?")) {
            ps.setString(1, name);
            ps.setString(2, id);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                "INSERT INTO student_profiles(student_id, email, phone, address, date_of_birth, guardian_name, "
                        + "guardian_phone, updated_at) VALUES (?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE "
                        + "email = VALUES(email), phone = VALUES(phone), address = VALUES(address), "
                        + "date_of_birth = VALUES(date_of_birth), guardian_name = VALUES(guardian_name), "
                        + "guardian_phone = VALUES(guardian_phone), updated_at = VALUES(updated_at)")) {
            ps.setString(1, id);
            ps.setString(2, email);
            ps.setString(3, phone);
            ps.setString(4, address);
            if (dob == null) ps.setNull(5, Types.DATE); else ps.setDate(5, java.sql.Date.valueOf(dob));
            ps.setString(6, gName);
            ps.setString(7, gPhone);
            ps.setLong(8, System.currentTimeMillis());
            ps.executeUpdate();
        }
        audit(me, "CORRECT_RECORD", id);
        ApiServer.ok(ex);
    }

    private static void putRecordSubjects(HttpExchange ex, User me, String rawId) throws SQLException, IOException {
        requireAdmin(me);
        String id = requireStudentId(rawId);
        Map<String, Object> b = ApiServer.body(ex);
        List<String> chosen = new ArrayList<>();
        for (String s : ApiServer.str(b, "subjects").split("\n")) {
            String t = s.trim();
            if (t.isEmpty()) continue;
            if (t.length() > 60) throw new IllegalArgumentException("Subject name is too long.");
            if (!chosen.contains(t)) chosen.add(t);
        }
        Connection c = ApiServer.db.conn;
        boolean prev = c.getAutoCommit();
        c.setAutoCommit(false);
        try {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM enrollments WHERE student_id = ?")) {
                ps.setString(1, id);
                ps.executeUpdate();
            }
            for (String s : chosen) {
                try (PreparedStatement ps = c.prepareStatement("INSERT IGNORE INTO subjects(name, credits) VALUES (?, 1.0)")) {
                    ps.setString(1, s);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT IGNORE INTO enrollments(student_id, subject) VALUES (?,?)")) {
                    ps.setString(1, id);
                    ps.setString(2, s);
                    ps.executeUpdate();
                }
            }
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(prev);
        }
        audit(me, "SET_SUBJECTS", id + ": " + String.join(", ", chosen));
        ApiServer.ok(ex);
    }

    private static void resolveReport(HttpExchange ex, User me, long reportId) throws SQLException, IOException {
        requireAdmin(me);
        Map<String, Object> b = ApiServer.body(ex);
        String status = ApiServer.str(b, "status").toUpperCase();
        if (!status.equals("RESOLVED") && !status.equals("REJECTED"))
            throw new IllegalArgumentException("Status must be RESOLVED or REJECTED.");
        String note = textOrNull(ApiServer.str(b, "note"), 300, "Note");
        boolean apply = flag(b, "apply");

        String studentId = null, field = null, proposed = null, current = null;
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                "SELECT student_id, field_name, proposed_value, status FROM correction_requests WHERE id = ?")) {
            ps.setLong(1, reportId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new ApiServer.ApiException(404, "Report not found.");
                studentId = rs.getString(1);
                field = rs.getString(2);
                proposed = rs.getString(3);
                current = rs.getString(4);
            }
        }
        if (!"PENDING".equals(current)) throw new IllegalArgumentException("This report is already closed.");

        if (apply && status.equals("RESOLVED")) {
            if (proposed == null || proposed.isBlank())
                throw new IllegalArgumentException("There is no new value to apply.");
            applyChange(studentId, field, proposed.trim());
            if (note == null) note = "Change applied";
        }
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                "UPDATE correction_requests SET status = ?, admin_note = ?, resolved_by = ?, resolved_at = ? WHERE id = ?")) {
            ps.setString(1, status);
            ps.setString(2, note);
            ps.setString(3, me.id());
            ps.setLong(4, System.currentTimeMillis());
            ps.setLong(5, reportId);
            ps.executeUpdate();
        }
        audit(me, "REVIEW_REPORT", studentId + " " + field + " " + status);
        ApiServer.ok(ex);
    }

    private static void applyChange(String studentId, String field, String value) throws SQLException {
        Connection c = ApiServer.db.conn;
        if (field.equals("name")) {
            if (value.length() > 100) throw new IllegalArgumentException("Name is too long (max 100).");
            try (PreparedStatement ps = c.prepareStatement("UPDATE users SET name = ? WHERE id = ?")) {
                ps.setString(1, value);
                ps.setString(2, studentId);
                ps.executeUpdate();
            }
            return;
        }
        String column = COLUMN.get(field);
        if (column == null)
            throw new IllegalArgumentException("This kind of report cannot be applied automatically. Use Open record.");
        String sql = "INSERT INTO student_profiles(student_id, " + column + ", updated_at) VALUES (?,?,?) "
                + "ON DUPLICATE KEY UPDATE " + column + " = VALUES(" + column + "), updated_at = VALUES(updated_at)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, studentId);
            switch (field) {
                case "email" -> ps.setString(2, emailOrNull(value));
                case "phone" -> ps.setString(2, phoneOrNull(value, "Phone"));
                case "guardianPhone" -> ps.setString(2, phoneOrNull(value, "Guardian phone"));
                case "dateOfBirth" -> {
                    LocalDate d = dobOrNull(value);
                    if (d == null) ps.setNull(2, Types.DATE); else ps.setDate(2, java.sql.Date.valueOf(d));
                }
                case "address" -> ps.setString(2, textOrNull(value, 200, "Address"));
                default -> ps.setString(2, textOrNull(value, 100, "Guardian name"));
            }
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    // ================================================================
    //  Classes
    // ================================================================
    private static final Pattern CLASS_NAME = Pattern.compile("^[A-Z0-9][A-Z0-9 _-]{0,19}$");

    /** "7a " -> "7A"; null when the name is blank or not allowed (letters, digits, space, - _ ; max 20) */
    static String normClass(String raw) {
        if (raw == null) return null;
        String n = raw.trim().replaceAll("\\s+", " ").toUpperCase(java.util.Locale.ROOT);
        return CLASS_NAME.matcher(n).matches() ? n : null;
    }

    private static long leadingNumber(String s) {
        int i = 0;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        return i == 0 ? Long.MAX_VALUE : Long.parseLong(s.substring(0, Math.min(i, 9)));
    }

    /** natural order: 7A, 7B, 8A, 10A, 12A, then names that do not start with a number */
    private static int classOrder(String a, String b) {
        int c = Long.compare(leadingNumber(a), leadingNumber(b));
        return c != 0 ? c : a.compareToIgnoreCase(b);
    }

    private static String classOf(String studentId) throws SQLException {
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                "SELECT class_name FROM student_classes WHERE student_id = ?")) {
            ps.setString(1, studentId);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
        }
    }

    private static String requireClass(String raw) throws SQLException {
        String name = normClass(raw);
        if (name != null) {
            try (PreparedStatement ps = ApiServer.db.conn.prepareStatement("SELECT name FROM classes WHERE name = ?")) {
                ps.setString(1, name);
                try (ResultSet rs = ps.executeQuery()) { if (rs.next()) return rs.getString(1); }
            }
        }
        throw new ApiServer.ApiException(404, "Class not found.");
    }

    private static void listClasses(HttpExchange ex) throws SQLException, IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Statement st = ApiServer.db.conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT c.name, c.description, c.created_at, COUNT(sc.student_id) AS students FROM classes c "
                             + "LEFT JOIN student_classes sc ON sc.class_name = c.name "
                             + "GROUP BY c.name, c.description, c.created_at")) {
            while (rs.next()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", rs.getString("name"));
                m.put("description", rs.getString("description"));
                m.put("studentCount", rs.getInt("students"));
                m.put("createdAt", rs.getLong("created_at"));
                out.add(m);
            }
        }
        out.sort((a, b) -> classOrder((String) a.get("name"), (String) b.get("name")));
        ApiServer.json(ex, 200, out);
    }

    private static void createClasses(HttpExchange ex, User me) throws SQLException, IOException {
        requireAdmin(me);
        Map<String, Object> b = ApiServer.body(ex);
        String raw = ApiServer.str(b, "names");
        if (raw.isBlank()) raw = ApiServer.str(b, "name");
        Set<String> names = new LinkedHashSet<>();
        List<String> bad = new ArrayList<>();
        for (String part : raw.split("[,;\\r\\n]+")) {
            if (part.isBlank()) continue;
            String n = normClass(part);
            if (n == null) bad.add(part.trim()); else names.add(n);
        }
        if (!bad.isEmpty())
            throw new IllegalArgumentException("Invalid class name: " + String.join(", ", bad)
                    + ". Use letters, numbers, space, - or _ (max 20 characters).");
        if (names.isEmpty()) throw new IllegalArgumentException("Enter at least one class name.");
        if (names.size() > 300) throw new IllegalArgumentException("You can create at most 300 classes at once.");
        String description = names.size() == 1 ? textOrNull(ApiServer.str(b, "description"), 100, "Description") : null;

        List<String> created = new ArrayList<>(), existing = new ArrayList<>();
        for (String n : names) {
            boolean exists;
            try (PreparedStatement ps = ApiServer.db.conn.prepareStatement("SELECT 1 FROM classes WHERE name = ?")) {
                ps.setString(1, n);
                try (ResultSet rs = ps.executeQuery()) { exists = rs.next(); }
            }
            if (exists) { existing.add(n); continue; }
            try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                    "INSERT INTO classes(name, description, created_at) VALUES (?,?,?)")) {
                ps.setString(1, n);
                ps.setString(2, description);
                ps.setLong(3, System.currentTimeMillis());
                ps.executeUpdate();
            }
            created.add(n);
        }
        if (!created.isEmpty()) audit(me, "ADD_CLASSES", String.join(",", created));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", created);
        out.put("existing", existing);
        ApiServer.json(ex, 201, out);
    }

    private static void deleteClass(HttpExchange ex, User me, String raw) throws SQLException, IOException {
        requireAdmin(me);
        String name = requireClass(raw);
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement("DELETE FROM classes WHERE name = ?")) {
            ps.setString(1, name);
            ps.executeUpdate();     // student_classes rows go away through ON DELETE CASCADE
        }
        audit(me, "DELETE_CLASS", name);
        ApiServer.ok(ex);
    }

    private static void classMembers(HttpExchange ex, User me, String raw) throws SQLException, IOException {
        if (me.is("STUDENT")) throw new SecurityException("Only teachers and admins can see class lists.");
        String name = requireClass(raw);
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                "SELECT u.id, u.name FROM student_classes sc JOIN users u ON u.id = sc.student_id "
                        + "WHERE sc.class_name = ? ORDER BY u.id")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString(1));
                    m.put("name", rs.getString(2));
                    out.add(m);
                }
            }
        }
        ApiServer.json(ex, 200, out);
    }

    /** replaces the members of a class; a student can be in one class only, so listed students move here */
    private static void setClassMembers(HttpExchange ex, User me, String raw) throws SQLException, IOException {
        requireAdmin(me);
        String name = requireClass(raw);
        Map<String, Object> b = ApiServer.body(ex);
        Connection c = ApiServer.db.conn;
        Map<String, String> known = new LinkedHashMap<>();           // UPPER(id) -> real id
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT id FROM users WHERE role = 'STUDENT'")) {
            while (rs.next()) known.put(rs.getString(1).toUpperCase(java.util.Locale.ROOT), rs.getString(1));
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String part : ApiServer.str(b, "students").split("[,\\r\\n]+")) {
            String t = part.trim();
            if (t.isEmpty()) continue;
            String real = known.get(t.toUpperCase(java.util.Locale.ROOT));
            if (real == null) throw new IllegalArgumentException("Unknown student: " + t);
            ids.add(real);
        }
        boolean prev = c.getAutoCommit();
        c.setAutoCommit(false);
        try {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM student_classes WHERE class_name = ?")) {
                ps.setString(1, name);
                ps.executeUpdate();
            }
            for (String id : ids) {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO student_classes(student_id, class_name) VALUES (?,?) "
                                + "ON DUPLICATE KEY UPDATE class_name = VALUES(class_name)")) {
                    ps.setString(1, id);
                    ps.setString(2, name);
                    ps.executeUpdate();
                }
            }
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(prev);
        }
        audit(me, "SET_CLASS", name + ": " + ids.size() + " students");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("count", ids.size());
        ApiServer.json(ex, 200, out);
    }

    // ================================================================
    //  Small helpers
    // ================================================================
    private static void requireStudent(User me) {
        if (!me.is("STUDENT")) throw new SecurityException("This page is for students.");
    }

    private static void requireProfileOwner(User me) {
        if (!me.is("STUDENT") && !me.is("TEACHER"))
            throw new SecurityException("This page is for students and teachers.");
    }

    private static void requireAdmin(User me) {
        if (!me.is("ADMIN")) throw new SecurityException("Only an admin can do this.");
    }

    private static long parseId(String s) {
        try { return Long.parseLong(s.trim()); }
        catch (NumberFormatException e) { throw new ApiServer.ApiException(400, "Bad id."); }
    }

    /** true/false sent as a JSON boolean, a number (1/0) or a string ("true"/"1"/"yes") */
    private static boolean flag(Map<String, Object> b, String key) {
        Object v = b.get(key);
        if (v instanceof Boolean x) return x;
        if (v instanceof Number n) return n.intValue() == 1;
        return v != null && truthy(String.valueOf(v));
    }

    private static boolean truthy(String s) {
        String t = s == null ? "" : s.trim().toLowerCase();
        return t.equals("true") || t.equals("1") || t.equals("yes");
    }

    private static String textOrNull(String v, int max, String label) {
        String t = v == null ? "" : v.trim();
        if (t.length() > max) throw new IllegalArgumentException(label + " is too long (max " + max + ").");
        return t.isEmpty() ? null : t;
    }

    private static String emailOrNull(String v) {
        String t = textOrNull(v, 100, "Email");
        if (t != null && !EMAIL.matcher(t).matches()) throw new IllegalArgumentException("Enter a valid email address.");
        return t;
    }

    private static String phoneOrNull(String v, String label) {
        String t = textOrNull(v, 30, label);
        if (t != null && !PHONE.matcher(t).matches())
            throw new IllegalArgumentException(label + " may only contain digits, spaces, + ( ) and -.");
        return t;
    }

    private static LocalDate dobOrNull(String v) {
        String t = v == null ? "" : v.trim();
        if (t.isEmpty()) return null;
        try {
            LocalDate d = LocalDate.parse(t);
            if (d.isAfter(LocalDate.now()) || d.getYear() < 1900) throw new IllegalArgumentException("Date of birth is not valid.");
            return d;
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("Date of birth must look like 2005-03-21.");
        }
    }

    private static void audit(User actor, String action, String details) {
        try (PreparedStatement ps = ApiServer.db.conn.prepareStatement(
                "INSERT INTO audit_log(ts, actor, action, details) VALUES (?,?,?,?)")) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setString(2, actor.id());
            ps.setString(3, action);
            ps.setString(4, details.length() > 500 ? details.substring(0, 500) : details);
            ps.executeUpdate();
        } catch (SQLException ignored) {
            // the audit trail must never break the real request
        }
    }
}