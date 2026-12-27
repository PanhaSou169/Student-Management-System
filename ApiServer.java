import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/*
 * =====================================================================
 *  HTTP layer: server + router + static files + ROUTES
 *
 *  Every route below matches what features.js calls:
 *    attendance      GET/POST /api/attendance, GET /api/students/{id}/attendance
 *    assignments     /api/assignments...
 *    announcements   /api/notices...            (ProfileApi.java)
 *    student pages   /api/me/profile|subjects|reports   (ProfileApi.java)
 *    profile photo   GET/POST/PUT /api/me/photo
 *    admin records   /api/records...            (ProfileApi.java)
 *    classes         /api/classes...            (ProfileApi.java)  1, 2 ... 12, 7A ...
 * =====================================================================
 */
final class Api {
    private static final int MAX_BODY = 1_000_000;
    private static final Set<String> VALID_STATUSES =
            Set.of("PRESENT", "LATE", "ABSENT", "EXCUSED");

    // ---------- tiny framework ----------

    @SuppressWarnings({"MismatchedQueryAndUpdate", "CollectionNeverUpdated"})
    record Ctx(HttpExchange ex, User user, String token, Map<String, String> path,
               Map<String, String> query, Map<String, Object> body) {
        String q(String k) { String v = query.get(k); return v == null ? "" : v; }
        String p(String k) { return path.get(k); }
        String s(String k) { return Json.str(body, k); }
        double n(String k, double fallback) { return Json.num(body, k, fallback); }
        boolean b(String k) { Object v = body.get(k); return Boolean.TRUE.equals(v) || "true".equals(v) || "yes".equals(v); }
        long id() {
            try { return Long.parseLong(path.get("id")); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Bad id."); }
        }
    }

    record Resp(int status, String type, byte[] body, Map<String, String> headers) {
        static Resp json(int status, Object o) {
            return new Resp(status, "application/json; charset=utf-8",
                    Json.write(o).getBytes(StandardCharsets.UTF_8), Map.of());
        }
    }

    interface Handler { Object handle(Ctx c) throws Exception; }

    private record Route(String method, Pattern pattern, List<String> names, boolean auth, Handler handler) {}

    private final List<Route> routes = new ArrayList<>();
    private final Object dbLock = new Object();
    private final Database db;
    private final AuthService auth;
    private final SchoolService school;
    private final FeatureService features;
    private final SessionStore sessions;
    private final Path publicDir;
    private final String allowedOrigin;

    Api(Database db, AuthService auth, SchoolService school, FeatureService features,
        SessionStore sessions, Path publicDir, String allowedOrigin) {
        this.db = db; this.auth = auth; this.school = school; this.features = features;
        this.sessions = sessions; this.publicDir = publicDir; this.allowedOrigin = allowedOrigin;
        ApiServer.db = db;
        registerRoutes();
    }

    private void add(String method, String path, boolean authRequired, Handler h) {
        List<String> names = new ArrayList<>();
        Matcher m = Pattern.compile("\\{(\\w+)}").matcher(path);
        StringBuilder rx = new StringBuilder();
        while (m.find()) {
            names.add(m.group(1));
            m.appendReplacement(rx, "([^/]+)");
        }
        m.appendTail(rx);
        routes.add(new Route(method, Pattern.compile("^" + rx + "/?$"), names, authRequired, h));
    }

    private static User need(Ctx c, String... roles) {
        for (String r : roles) if (c.user().is(r)) return c.user();
        throw new SecurityException("You are not allowed to do this.");
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static String text(Object o) { return o == null ? "" : String.valueOf(o); }

    // =================================================================
    //  PROFILE PHOTO
    // =================================================================

    private static final Pattern PHOTO_DATA_URL =
            Pattern.compile("^data:image/(jpeg|png|webp);base64,[A-Za-z0-9+/=]+$");
    private static final int MAX_PHOTO_CHARS = 350_000;

    private void ensurePhotoTable() throws SQLException {
        try (PreparedStatement ps = db.conn.prepareStatement(
                "CREATE TABLE IF NOT EXISTS student_photos (student_id VARCHAR(64) PRIMARY KEY, photo MEDIUMTEXT NOT NULL)")) {
            ps.execute();
        }
    }

    private String loadPhoto(String id) throws SQLException {
        ensurePhotoTable();
        try (PreparedStatement ps = db.conn.prepareStatement("SELECT photo FROM student_photos WHERE student_id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : "";
            }
        }
    }

    private Map<String, String> loadAllPhotos() throws SQLException {
        ensurePhotoTable();
        Map<String, String> out = new LinkedHashMap<>();
        try (PreparedStatement ps = db.conn.prepareStatement("SELECT student_id, photo FROM student_photos");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String id = rs.getString(1);
                String photo = rs.getString(2);
                if (id != null && photo != null && !photo.isBlank()) {
                    out.put(id.toUpperCase(Locale.ROOT), photo);
                }
            }
        }
        return out;
    }

    private static String photoFrom(Map<String, String> photos, String id) {
        if (id == null) return null;
        return photos.get(id.toUpperCase(Locale.ROOT));
    }

    private static Map<String, Object> userWithPhoto(User u, String photo) {
        return map("id", u.id(), "name", u.name(), "role", u.role(), "subject", u.subject(),
                "photo", (photo == null || photo.isBlank()) ? null : photo);
    }

    private static Map<String, Object> rankWithPhoto(StudentRank r, String photo) {
        return map("rank", r.rank(), "studentId", r.studentId(), "name", r.name(), "average", r.average(),
                "gpa", r.gpa(), "subjectCount", r.subjectCount(), "photo", photo);
    }

    private static List<Map<String, Object>> ranksWithPhotos(List<StudentRank> list, Map<String, String> photos) {
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (StudentRank r : list) out.add(rankWithPhoto(r, photoFrom(photos, r.studentId())));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void attachPhotos(List<?> rows, Map<String, String> photos, String idKey) {
        for (Object item : rows) {
            if (item instanceof Map<?, ?> raw) {
                Map<String, Object> m = (Map<String, Object>) raw;
                Object id = m.get(idKey);
                if (id != null) m.put("photo", photoFrom(photos, String.valueOf(id)));
            }
        }
    }

    private static long leadingNumber(String s) {
        int i = 0;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        return i == 0 ? Long.MAX_VALUE : Long.parseLong(s.substring(0, Math.min(i, 9)));
    }

    private static int classOrder(String a, String b) {
        int c = Long.compare(leadingNumber(a), leadingNumber(b));
        return c != 0 ? c : a.compareToIgnoreCase(b);
    }

    private Map<String, String> loadStudentClasses() throws SQLException {
        ProfileApi.ensureReady();
        Map<String, String> studentClass = new LinkedHashMap<>();
        try (PreparedStatement ps = db.conn.prepareStatement("SELECT student_id, class_name FROM student_classes");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String sid = rs.getString(1);
                String cls = rs.getString(2);
                if (sid != null && cls != null) studentClass.put(sid.toUpperCase(Locale.ROOT), cls);
            }
        }
        return studentClass;
    }

    /** Top N ranked students for each class, with photos attached (admin dashboard). */
    private List<Map<String, Object>> topByClass(User viewer, Map<String, String> photos, int limit)
            throws SQLException {
        ProfileApi.ensureReady();
        List<String> classNames = new ArrayList<>();
        try (PreparedStatement ps = db.conn.prepareStatement("SELECT name FROM classes");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) classNames.add(rs.getString(1));
        }
        classNames.sort(Api::classOrder);

        Map<String, String> studentClass = loadStudentClasses();

        Map<String, List<StudentRank>> grouped = new LinkedHashMap<>();
        for (String name : classNames) grouped.put(name, new ArrayList<>());
        for (StudentRank r : school.leaderboard(viewer)) {
            String cls = studentClass.get(r.studentId().toUpperCase(Locale.ROOT));
            if (cls != null && grouped.containsKey(cls)) {
                grouped.get(cls).add(r);
            }
        }

        List<Map<String, Object>> out = new ArrayList<>(classNames.size());
        for (String name : classNames) {
            List<StudentRank> rows = grouped.get(name);
            List<Map<String, Object>> top = new ArrayList<>();
            int currentRank = 0;
            double prevAvg = Double.NaN;
            for (int i = 0; i < rows.size() && i < limit; i++) {
                StudentRank r = rows.get(i);
                if (i == 0 || r.average() != prevAvg) currentRank = i + 1;
                prevAvg = r.average();
                top.add(map("rank", currentRank, "studentId", r.studentId(), "name", r.name(),
                        "average", r.average(), "gpa", r.gpa(), "subjectCount", r.subjectCount(),
                        "photo", photoFrom(photos, r.studentId())));
            }
            out.add(map("className", name, "top", top));
        }
        return out;
    }

    private void savePhoto(String id, String photo) throws SQLException {
        if (photo == null || photo.isBlank()) {
            deletePhoto(id);
            return;
        }
        if (photo.length() > MAX_PHOTO_CHARS || !PHOTO_DATA_URL.matcher(photo).matches())
            throw new IllegalArgumentException("Please choose a JPG or PNG picture.");
        ensurePhotoTable();
        try (PreparedStatement ps = db.conn.prepareStatement(
                "REPLACE INTO student_photos(student_id, photo) VALUES (?, ?)")) {
            ps.setString(1, id);
            ps.setString(2, photo);
            ps.executeUpdate();
        }
    }

    private void deletePhoto(String id) throws SQLException {
        ensurePhotoTable();
        try (PreparedStatement ps = db.conn.prepareStatement("DELETE FROM student_photos WHERE student_id = ?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        }
    }

    // =================================================================
    //  ATTENDANCE
    // =================================================================

    private static boolean blankOrUndefined(String s) {
        if (s == null) return true;
        String t = s.trim();
        return t.isEmpty() || t.equalsIgnoreCase("undefined") || t.equalsIgnoreCase("null");
    }

    /** subject sent by the JS; falls back to the teacher's own subject, then to the first subject */
    private String resolveAttendanceSubject(Ctx c, String subject) {
        if (!blankOrUndefined(subject)) return subject.trim();
        if (c.user().is("TEACHER")) {
            String s = c.user().subject();
            if (s != null && !s.isBlank()) return s.trim();
        }
        try {
            List<String[]> subs = school.subjects();
            if (subs != null && !subs.isEmpty() && !blankOrUndefined(subs.get(0)[0])) return subs.get(0)[0].trim();
        } catch (Exception ignored) { /* no subjects yet */ }
        return null;
    }

    /** a teacher may only work with their own subject; admins with any */
    private static void requireOwnSubject(Ctx c, String subject) {
        if (!c.user().is("TEACHER")) return;
        String own = c.user().subject();
        if (own == null || own.isBlank()) throw new SecurityException("You have no subject assigned.");
        if (!own.trim().equalsIgnoreCase(subject.trim()))
            throw new SecurityException("You can only take attendance for your own subject (" + own + ").");
    }

    private static LocalDate parseDate(String raw) {
        if (blankOrUndefined(raw)) return LocalDate.now();
        try { return LocalDate.parse(raw.trim()); }
        catch (DateTimeParseException e) { throw new IllegalArgumentException("Date must look like 2026-12-17."); }
    }

    /** className == null -> every student; otherwise only the students of that class */
    private List<Map<String, Object>> attendanceRoster(String subject, LocalDate date, String className)
            throws SQLException {
        ensurePhotoTable();
        String sql = "SELECT u.id, u.name, a.status, a.note, sc.class_name, sp.photo FROM users u "
                + "LEFT JOIN attendance a ON a.student_id = u.id AND a.subject = ? AND a.att_date = ? "
                + "LEFT JOIN student_classes sc ON sc.student_id = u.id "
                + "LEFT JOIN student_photos sp ON sp.student_id = u.id "
                + "WHERE u.role = 'STUDENT'" + (className != null ? " AND sc.class_name = ?" : "")
                + " ORDER BY u.id";
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn.prepareStatement(sql)) {
            ps.setString(1, subject);
            ps.setDate(2, java.sql.Date.valueOf(date));
            if (className != null) ps.setString(3, className);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String cls = rs.getString("class_name");
                    String photo = rs.getString("photo");
                    out.add(map("studentId", rs.getString("id"), "name", text(rs.getString("name")),
                            "status", text(rs.getString("status")), "note", text(rs.getString("note")),
                            "class", cls == null ? "—" : cls,
                            "photo", (photo == null || photo.isBlank()) ? null : photo));
                }
            }
        }
        return out;
    }

    private Map<String, Object> saveAttendanceRows(Ctx c, String subject, LocalDate date, List<?> records)
            throws SQLException {
        Connection conn = db.conn;
        Map<String, String> students = new LinkedHashMap<>(); // UPPER(id) -> real id
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM users WHERE role = 'STUDENT'");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) students.put(rs.getString(1).toUpperCase(Locale.ROOT), rs.getString(1));
        }
        int saved = 0, cleared = 0, skipped = 0;
        boolean prev = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try (PreparedStatement up = conn.prepareStatement(
                "INSERT INTO attendance(student_id, subject, att_date, status, note, marked_by) VALUES (?,?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE status = VALUES(status), note = VALUES(note), marked_by = VALUES(marked_by)");
             PreparedStatement del = conn.prepareStatement(
                     "DELETE FROM attendance WHERE student_id = ? AND subject = ? AND att_date = ?")) {
            java.sql.Date day = java.sql.Date.valueOf(date);
            for (Object rec : records) {
                if (!(rec instanceof Map<?, ?> m)) { skipped++; continue; }
                String sid = students.get(text(m.get("studentId")).trim().toUpperCase(Locale.ROOT));
                if (sid == null) { skipped++; continue; }              // unknown id or not a student
                String status = text(m.get("status")).trim().toUpperCase(Locale.ROOT);
                String note = text(m.get("note")).trim();
                if (note.length() > 200) note = note.substring(0, 200);
                if (status.isEmpty()) {                                // "not marked" -> remove any old mark
                    del.setString(1, sid);
                    del.setString(2, subject);
                    del.setDate(3, day);
                    del.executeUpdate();
                    cleared++;
                } else if (VALID_STATUSES.contains(status)) {
                    up.setString(1, sid);
                    up.setString(2, subject);
                    up.setDate(3, day);
                    up.setString(4, status);
                    up.setString(5, note.isEmpty() ? null : note);
                    up.setString(6, c.user().id());
                    up.executeUpdate();
                    saved++;
                } else {
                    skipped++;
                }
            }
            conn.commit();
        } catch (SQLException | RuntimeException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(prev);
        }
        return map("saved", saved, "cleared", cleared, "skipped", skipped);
    }

    // =================================================================
    //  SCORE PARSING (used by the grading route)
    // =================================================================

    /** Reads the score from the JSON body, tolerating "score", "marks", "points", "grade" and numeric strings. */
    private static double readScore(Ctx c) {
        for (String key : new String[]{"score", "marks", "points", "grade"}) {
            Object raw = c.body().get(key);
            if (raw == null) continue;
            if (raw instanceof Number n) return n.doubleValue();
            try { return Double.parseDouble(String.valueOf(raw).trim()); }
            catch (NumberFormatException ignored) { /* try next key */ }
        }
        return Double.NaN;
    }

    private static String csvCell(Object v) {
        String s = v == null ? "" : String.valueOf(v);
        if (s.startsWith("=") || s.startsWith("+") || s.startsWith("-") || s.startsWith("@"))
            s = "'" + s;
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r"))
            return "\"" + s.replace("\"", "\"\"") + "\"";
        return s;
    }

    private static String safeFilePart(String s) {
        if (s == null || s.isBlank()) return "all";
        if (s.equals("__NONE__")) return "no_class";
        return s.trim().replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private static Resp csvResp(String filename, String content) {
        String safe = filename.replaceAll("[^A-Za-z0-9._-]", "_");
        byte[] bytes = ("\uFEFF" + content).getBytes(StandardCharsets.UTF_8);
        return new Resp(200, "text/csv; charset=utf-8", bytes,
                Map.of("Content-Disposition", "attachment; filename=\"" + safe + "\""));
    }

    private static boolean matchesClassFilter(String studentClass, String filter) {
        if (blankOrUndefined(filter) || filter.equalsIgnoreCase("all")) return true;
        if (filter.equals("__NONE__")) return studentClass == null || studentClass.isBlank();
        return studentClass != null && studentClass.equalsIgnoreCase(filter.trim());
    }

    private Resp buildGradesCsv(User viewer, String classFilter) throws SQLException {
        Map<String, String> classes = loadStudentClasses();
        StringBuilder sb = new StringBuilder(
                "class,student_id,student_name,subject,component,score,weight,graded_by,comment\n");
        for (User s : school.students()) {
            String cls = classes.get(s.id().toUpperCase(Locale.ROOT));
            if (!matchesClassFilter(cls, classFilter)) continue;
            for (GradeComponent gc : school.listComponents(viewer, s.id(), null)) {
                sb.append(csvCell(cls == null ? "" : cls)).append(',')
                        .append(csvCell(s.id())).append(',')
                        .append(csvCell(s.name())).append(',')
                        .append(csvCell(gc.subject())).append(',')
                        .append(csvCell(gc.componentName())).append(',')
                        .append(gc.score()).append(',')
                        .append(gc.weight()).append(',')
                        .append(csvCell(gc.gradedBy())).append(',')
                        .append(csvCell(gc.comment())).append('\n');
            }
        }
        String name = blankOrUndefined(classFilter) || classFilter.equalsIgnoreCase("all")
                ? "grades.csv" : "grades_" + safeFilePart(classFilter) + ".csv";
        return csvResp(name, sb.toString());
    }

    private Resp buildSummaryCsv(User viewer, String classFilter) throws SQLException {
        Map<String, String> classes = loadStudentClasses();
        Map<String, StudentRank> byId = new LinkedHashMap<>();
        List<StudentRank> ranked = school.leaderboard(viewer);
        for (StudentRank r : ranked) byId.put(r.studentId().toUpperCase(Locale.ROOT), r);

        StringBuilder sb = new StringBuilder(
                "rank,class,student_id,student_name,subject_count,average,gpa,letter,result\n");
        List<User> ordered = new ArrayList<>();
        for (StudentRank r : ranked) {
            User u = school.find(r.studentId()).orElse(null);
            if (u != null) ordered.add(u);
        }
        for (User s : school.students()) {
            if (!byId.containsKey(s.id().toUpperCase(Locale.ROOT))) ordered.add(s);
        }
        for (User s : ordered) {
            String cls = classes.get(s.id().toUpperCase(Locale.ROOT));
            if (!matchesClassFilter(cls, classFilter)) continue;
            StudentRank r = byId.get(s.id().toUpperCase(Locale.ROOT));
            if (r == null) {
                sb.append(',').append(csvCell(cls == null ? "" : cls)).append(',')
                        .append(csvCell(s.id())).append(',')
                        .append(csvCell(s.name())).append(",0,,,,No grades\n");
            } else {
                String letter = GradeCalculator.letter(r.average());
                String result = r.average() >= Config.PASS_MARK ? "Pass" : "Fail";
                sb.append(r.rank()).append(',')
                        .append(csvCell(cls == null ? "" : cls)).append(',')
                        .append(csvCell(s.id())).append(',')
                        .append(csvCell(s.name())).append(',')
                        .append(r.subjectCount()).append(',')
                        .append(String.format(Locale.ROOT, "%.2f", r.average())).append(',')
                        .append(String.format(Locale.ROOT, "%.2f", r.gpa())).append(',')
                        .append(csvCell(letter)).append(',')
                        .append(csvCell(result)).append('\n');
            }
        }
        String name = blankOrUndefined(classFilter) || classFilter.equalsIgnoreCase("all")
                ? "scores_summary.csv" : "scores_summary_" + safeFilePart(classFilter) + ".csv";
        return csvResp(name, sb.toString());
    }

    // =================================================================
    //  ROUTES
    // =================================================================
    private void registerRoutes() {
        // ----- public -----
        add("GET", "/api", false, c -> map("name", "Student Management API", "status", "ok"));
        add("GET", "/api/health", false, c -> map("status", "ok", "db", true, "time", System.currentTimeMillis()));

        add("POST", "/api/login", false, c -> {
            String id = c.s("id"), pw = c.s("password");
            if (id == null || id.isBlank() || pw == null || pw.isEmpty())
                throw new IllegalArgumentException("Enter your User ID and password.");
            AuthService.LoginResult r = auth.login(id, pw);
            switch (r.status()) {
                case OK -> {
                    return map("token", sessions.create(r.user().id()), "user", r.user());
                }
                case LOCKED -> {
                    return new Resp(423, "application/json; charset=utf-8", Json.write(map("error",
                            "This account is locked for " + AuthService.lockMinutes() + " minutes.")).getBytes(StandardCharsets.UTF_8), Map.of());
                }
                default -> {
                    return new Resp(401, "application/json; charset=utf-8", Json.write(map("error",
                            "Wrong ID or password.")).getBytes(StandardCharsets.UTF_8), Map.of());
                }
            }
        });

        // ----- me -----
        add("POST", "/api/logout", true, c -> { sessions.delete(c.token()); return map("ok", true); });
        add("GET", "/api/me", true, c ->
                userWithPhoto(c.user(), (c.user().is("STUDENT") || c.user().is("TEACHER")) ? loadPhoto(c.user().id()) : null));
        add("POST", "/api/me/password", true, c -> {
            auth.changePassword(c.user(), c.s("oldPassword") == null ? "" : c.s("oldPassword"),
                    c.s("newPassword") == null ? "" : c.s("newPassword"));
            return map("ok", true);
        });
        add("GET", "/api/dashboard", true, c -> {
            Map<String, Object> d = features.dashboard(c.user());
            if (c.user().is("ADMIN")) {
                Map<String, String> photos = loadAllPhotos();
                d.put("top", ranksWithPhotos(school.topN(c.user(), 5), photos));
                d.put("classTop", topByClass(c.user(), photos, 5));
            } else if (d.get("top") instanceof List<?> top) {
                Map<String, String> photos = loadAllPhotos();
                List<Map<String, Object>> enriched = new ArrayList<>(top.size());
                for (Object item : top) {
                    if (item instanceof StudentRank r) enriched.add(rankWithPhoto(r, photoFrom(photos, r.studentId())));
                }
                d.put("top", enriched);
            }
            return d;
        });

        // ----- profile photo -----
        add("GET", "/api/me/photo", true, c -> {
            need(c, "STUDENT", "TEACHER");
            return map("photo", loadPhoto(c.user().id()));
        });
        Handler saveMyPhoto = c -> {
            need(c, "STUDENT", "TEACHER");
            savePhoto(c.user().id(), c.s("photo"));
            return map("ok", true);
        };
        add("PUT", "/api/me/photo", true, saveMyPhoto);
        add("POST", "/api/me/photo", true, saveMyPhoto);
        add("POST", "/api/records/{id}/photo", true, c -> {
            need(c, "ADMIN");
            User student = school.find(c.p("id"))
                    .filter(u -> u.is("STUDENT"))
                    .orElseThrow(() -> new NotFoundException("Student not found."));
            savePhoto(student.id(), c.s("photo"));
            return map("ok", true);
        });

        // ----- users -----
        add("GET", "/api/users", true, c -> {
            if (c.user().is("STUDENT")) throw new SecurityException("You are not allowed to do this.");
            boolean studentsOnly = c.user().is("TEACHER");
            String q = c.q("q").trim();
            List<User> list = !q.isEmpty() ? school.search(q, studentsOnly)
                    : (studentsOnly ? school.students() : school.allUsers());
            Map<String, String> photos = loadAllPhotos();
            Map<String, String> classes = loadStudentClasses();
            List<Map<String, Object>> out = new ArrayList<>(list.size());
            for (User u : list) {
                boolean hasProfile = u.is("STUDENT") || u.is("TEACHER");
                Map<String, Object> row = userWithPhoto(u, hasProfile ? photoFrom(photos, u.id()) : null);
                if (u.is("STUDENT")) row.put("className", classes.get(u.id().toUpperCase(Locale.ROOT)));
                out.add(row);
            }
            return out;
        });
        add("POST", "/api/users", true, c -> {
            User me = need(c, "ADMIN");
            String role = c.s("role") == null ? "" : c.s("role").trim().toUpperCase();
            String id = auth.createUser(me.id(), role, c.s("name"), c.s("subject"),
                    c.s("password") == null ? "" : c.s("password"));
            if (role.equals("TEACHER") && c.s("subject") != null) school.ensureSubject(c.s("subject"));
            return map("id", id);
        });
        add("PUT", "/api/users/{id}", true, c -> {
            school.updateUser(c.user(), c.p("id"), c.s("name"), c.s("subject"));
            if (c.s("subject") != null && !c.s("subject").isBlank()) school.ensureSubject(c.s("subject"));
            return map("ok", true);
        });
        add("DELETE", "/api/users/{id}", true, c -> {
            school.deleteUser(c.user(), c.p("id"));
            deletePhoto(c.p("id"));
            return map("ok", true);
        });
        add("POST", "/api/users/{id}/reset-password", true, c -> {
            auth.resetPassword(c.user(), c.p("id"), c.s("password") == null ? "" : c.s("password"));
            return map("ok", true);
        });

        // ----- subjects -----
        add("GET", "/api/subjects", true, c -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (String[] s : school.subjects()) out.add(map("name", s[0], "credits", Double.parseDouble(s[1])));
            return out;
        });
        add("PUT", "/api/subjects", true, c -> {
            if (c.s("name") == null || c.s("name").isBlank()) throw new IllegalArgumentException("Subject name is required.");
            school.setSubjectCredits(c.user(), c.s("name"), c.n("credits", Double.NaN));
            return map("ok", true);
        });

        // ----- grades -----
        add("GET", "/api/students/{id}/grades", true, c -> {
            String sid = c.p("id");
            List<GradeComponent> comps = school.listComponents(c.user(), sid, null);
            User student = school.find(sid).orElseThrow(() -> new IllegalArgumentException("Student not found."));
            List<SubjectGrade> subjects = school.getAllSubjectGrades(c.user(), sid);
            double avg = subjects.stream().mapToDouble(SubjectGrade::score).average().orElse(Double.NaN);
            double credits = subjects.stream().mapToDouble(SubjectGrade::credits).sum();
            Map<String, Object> studentMap = userWithPhoto(student, loadPhoto(student.id()));
            studentMap.put("className", loadStudentClasses().get(student.id().toUpperCase(Locale.ROOT)));
            return map("student", studentMap, "components", comps,
                    "subjects", subjects, "average", avg, "gpa", school.gpaOf(subjects), "credits", credits);
        });
        add("GET", "/api/students/{id}/transcript", true, c -> map("text", school.transcript(c.user(), c.p("id"))));
        add("POST", "/api/grades", true, c -> {
            school.addComponent(c.user(), c.s("studentId") == null ? "" : c.s("studentId"), c.s("subject"),
                    c.s("component"), c.n("score", Double.NaN), c.n("weight", 1.0), c.s("comment"));
            return map("ok", true);
        });
        add("PUT", "/api/grades", true, c -> {
            school.updateComponent(c.user(), c.s("studentId") == null ? "" : c.s("studentId"), c.s("subject"),
                    c.s("component"), c.n("score", Double.NaN), c.n("weight", 1.0), c.s("comment"));
            return map("ok", true);
        });
        add("DELETE", "/api/grades", true, c -> {
            String comp = c.q("component");
            if (comp.isBlank()) school.deleteSubjectGrade(c.user(), c.q("studentId"), c.q("subject"));
            else school.deleteComponent(c.user(), c.q("studentId"), c.q("subject"), comp);
            return map("ok", true);
        });

        // ----- rankings + stats -----
        add("GET", "/api/leaderboard", true, c -> {
            boolean limited = c.user().is("STUDENT");
            List<StudentRank> entries = limited ? school.topN(c.user(), 5) : school.leaderboard(c.user());
            return map("limited", limited, "entries", ranksWithPhotos(entries, loadAllPhotos()));
        });
        add("GET", "/api/my-rank", true, c -> {
            need(c, "STUDENT");
            return map("rank", school.rankOf(c.user(), c.user().id()).orElse(null));
        });
        add("GET", "/api/honor-roll", true, c -> {
            Map<String, String> photos = loadAllPhotos();
            List<Map<String, Object>> out = new ArrayList<>();
            for (StudentRank r : school.honorRoll(c.user()))
                out.add(map("rank", r.rank(), "studentId", r.studentId(), "name", r.name(), "average", r.average(),
                        "gpa", r.gpa(), "subjectCount", r.subjectCount(),
                        "deansList", r.average() >= Config.DEAN_LIST_MIN,
                        "photo", photoFrom(photos, r.studentId())));
            return out;
        });
        add("GET", "/api/failing", true, c -> ranksWithPhotos(school.failingStudents(c.user()), loadAllPhotos()));
        add("GET", "/api/stats", true, c -> school.classStats(c.user()));

        // ----- admin tools -----
        add("GET", "/api/audit", true, c -> {
            int limit = 50;
            try { if (!c.q("limit").isBlank()) limit = Math.max(1, Math.min(500, Integer.parseInt(c.q("limit")))); }
            catch (NumberFormatException ignored) {}
            return map("lines", school.auditTrail(c.user(), limit));
        });
        add("GET", "/api/export/grades.csv", true, c -> {
            need(c, "ADMIN", "TEACHER");
            return buildGradesCsv(c.user(), c.q("class"));
        });
        add("GET", "/api/export/summary.csv", true, c -> {
            need(c, "ADMIN", "TEACHER");
            return buildSummaryCsv(c.user(), c.q("class"));
        });
        add("GET", "/api/students/{id}/grades.csv", true, c -> {
            String sid = c.p("id");
            User student = school.find(sid).orElseThrow(() -> new IllegalArgumentException("Student not found."));
            List<GradeComponent> comps = school.listComponents(c.user(), sid, null);
            String cls = loadStudentClasses().get(student.id().toUpperCase(Locale.ROOT));
            StringBuilder sb = new StringBuilder(
                    "class,student_id,student_name,subject,component,score,weight,graded_by,comment\n");
            for (GradeComponent gc : comps) {
                sb.append(csvCell(cls == null ? "" : cls)).append(',')
                        .append(csvCell(student.id())).append(',')
                        .append(csvCell(student.name())).append(',')
                        .append(csvCell(gc.subject())).append(',')
                        .append(csvCell(gc.componentName())).append(',')
                        .append(gc.score()).append(',')
                        .append(gc.weight()).append(',')
                        .append(csvCell(gc.gradedBy())).append(',')
                        .append(csvCell(gc.comment())).append('\n');
            }
            return csvResp("grades_" + safeFilePart(student.id()) + ".csv", sb.toString());
        });
        add("GET", "/api/backup", true, c -> {
            Path f = school.backup(c.user());
            return new Resp(200, "text/plain; charset=utf-8", Files.readAllBytes(f),
                    Map.of("Content-Disposition", "attachment; filename=\"" + f.getFileName() + "\""));
        });

        // ----- attendance -----
        add("GET", "/api/attendance", true, c -> {
            need(c, "ADMIN", "TEACHER");
            String subject = resolveAttendanceSubject(c, c.q("subject"));
            if (subject == null) return new ArrayList<>();
            requireOwnSubject(c, subject);
            ProfileApi.ensureReady();
            String cq = c.q("class").trim();   // optional: ?class=7 or ?class=7A
            String className = blankOrUndefined(cq) || cq.equalsIgnoreCase("all") ? null : cq;
            return attendanceRoster(subject, parseDate(c.q("date")), className);
        });

        add("POST", "/api/attendance", true, c -> {
            need(c, "ADMIN", "TEACHER");
            String subject = resolveAttendanceSubject(c, c.s("subject"));
            if (subject == null) throw new IllegalArgumentException("Subject is required.");
            if (subject.length() > 60) throw new IllegalArgumentException("Subject name is too long.");
            requireOwnSubject(c, subject);
            LocalDate date = parseDate(c.s("date"));
            if (date.isAfter(LocalDate.now().plusDays(1)))
                throw new IllegalArgumentException("You cannot take attendance for a future date.");
            Object recs = c.body().get("records");
            if (!(recs instanceof List<?> records))
                throw new IllegalArgumentException("Attendance records must be an array.");
            try {
                return saveAttendanceRows(c, subject, date, records);
            } catch (java.sql.SQLException e) {
                e.printStackTrace();
                return new Resp(500, "application/json; charset=utf-8",
                        Json.write(map("error", "Save failed: " + e.getMessage())).getBytes(StandardCharsets.UTF_8),
                        Map.of());
            }
        });

        add("GET", "/api/students/{id}/attendance", true, c -> features.studentAttendance(c.user(), c.p("id")));

        // ----- assignments (FIXED) -----
        add("GET", "/api/assignments", true, c -> features.assignments(c.user(), c.q("subject")));

        // FIX: teachers can no longer create assignments with a null subject
        add("POST", "/api/assignments", true, c -> {
            need(c, "ADMIN", "TEACHER");
            String subject = c.user().is("TEACHER") ? c.user().subject() : c.s("subject");
            if (subject == null || subject.isBlank()) {
                throw new IllegalArgumentException("Subject is required. "
                        + (c.user().is("TEACHER")
                           ? "Ask an admin to assign a subject to your account."
                           : "Please provide a subject."));
            }
            return map("id", features.createAssignment(c.user(), subject, c.s("title"), c.s("description"),
                    c.s("dueDate"), c.n("maxScore", 100)));
        });

        // FIX: added role check
        add("PUT", "/api/assignments/{id}", true, c -> {
            need(c, "ADMIN", "TEACHER");
            features.updateAssignment(c.user(), c.id(), c.s("title"), c.s("description"),
                    c.s("dueDate"), c.n("maxScore", 100));
            return map("ok", true);
        });

        // FIX: added role check
        add("DELETE", "/api/assignments/{id}", true, c -> {
            need(c, "ADMIN", "TEACHER");
            features.deleteAssignment(c.user(), c.id());
            return map("ok", true);
        });

        add("POST", "/api/assignments/{id}/submit", true, c ->
                features.submit(c.user(), c.id(), c.s("content")));

        add("GET", "/api/assignments/{id}/submissions", true, c -> {
            Map<String, Object> res = features.submissions(c.user(), c.id());
            if (res.get("submissions") instanceof List<?> subs) {
                attachPhotos(subs, loadAllPhotos(), "studentId");
            }
            return res;
        });

        // FIX: teacher can grade assignments in their own subject, with real error messages
        add("POST", "/api/assignments/{id}/grade", true, c -> {
            User me = need(c, "ADMIN", "TEACHER");

            long assignmentId = c.id();                 // "Bad id." -> 400

            String studentId = text(c.body().get("studentId")).trim();
            if (studentId.isBlank())
                throw new IllegalArgumentException("Student ID is required.");

            double score = readScore(c);
            if (Double.isNaN(score))
                throw new IllegalArgumentException("Score is required.");

            if (me.is("TEACHER")) {
                String subject = me.subject();
                if (subject == null || subject.isBlank())
                    throw new IllegalArgumentException(
                            "You have no subject assigned. Ask an admin to set your subject first.");
            }

            try {
                features.gradeSubmission(me, assignmentId, studentId, score, c.s("feedback"));
            } catch (SecurityException | IllegalArgumentException e) {
                throw e;                                // keep 403 / 400 behavior
            } catch (Exception e) {
                e.printStackTrace();                    // full stack trace to server console
                return Resp.json(500, map("error",
                        "Grading failed: " + e.getClass().getSimpleName()
                                + (e.getMessage() == null ? "" : " - " + e.getMessage())));
            }
            return map("ok", true);
        });

        // ----- announcements (old routes; the JS now uses /api/notices from ProfileApi) -----
        add("GET", "/api/announcements", true, c -> {
            int limit = 50;
            try { if (!c.q("limit").isBlank()) limit = Integer.parseInt(c.q("limit")); } catch (NumberFormatException ignored) {}
            return features.announcements(c.user(), limit);
        });
        add("POST", "/api/announcements", true, c ->
                map("id", features.postAnnouncement(c.user(), c.s("title"), c.s("body"), c.s("audience"))));
        add("DELETE", "/api/announcements/{id}", true, c -> { features.deleteAnnouncement(c.user(), c.id()); return map("ok", true); });
    }

    // =================================================================
    //  Server
    // =================================================================
    void start(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
    }

    private void handle(HttpExchange ex) throws IOException {
        Resp resp;
        try {
            resp = dispatch(ex);
        } catch (IllegalArgumentException e) {
            resp = Resp.json(400, map("error", e.getMessage()));
        } catch (Exception e) {
            e.printStackTrace();
            resp = Resp.json(500, map("error", "Internal server error."));
        }
        send(ex, resp);
    }

    private Resp dispatch(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
        String path = ex.getRequestURI().getPath();
        if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);

        if (method.equals("OPTIONS")) return new Resp(204, "text/plain", new byte[0], Map.of());

        if (!(path.equals("/api") || path.startsWith("/api/"))) {
            if (!method.equals("GET") && !method.equals("HEAD")) return Resp.json(405, map("error", "Method not allowed."));
            return serveStatic(path);
        }

        // routes that live in ProfileApi.java
        if (ApiServer.handles(path)) {
            if (!ApiServer.allows(method, path))
                return Resp.json(405, map("error", "Method not allowed: " + method + " " + path));
            return dispatchProfileApi(ex, method, path);
        }

        Route matched = null;
        Matcher mm = null;
        boolean pathExists = false;
        for (Route r : routes) {
            Matcher m = r.pattern().matcher(path);
            if (!m.matches()) continue;
            pathExists = true;
            if (r.method().equals(method)) { matched = r; mm = m; break; }
        }
        if (matched == null) {
            return pathExists ? Resp.json(405, map("error", "Method not allowed: " + method + " " + path))
                              : Resp.json(404, map("error", "Not found: " + method + " " + path));
        }

        Map<String, String> pathVars = new LinkedHashMap<>();
        for (int i = 0; i < matched.names().size(); i++)
            pathVars.put(matched.names().get(i), mm.group(i + 1));
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());

        Map<String, Object> body = new LinkedHashMap<>();
        if (!method.equals("GET") && !method.equals("HEAD")) {
            byte[] raw = ex.getRequestBody().readNBytes(MAX_BODY + 1);
            if (raw.length > MAX_BODY) return Resp.json(413, map("error", "Request is too large."));
            try { body.putAll(Json.parseObject(new String(raw, StandardCharsets.UTF_8))); }
            catch (IllegalArgumentException e) { return Resp.json(400, map("error", e.getMessage())); }
        }

        String header = ex.getRequestHeaders().getFirst("Authorization");
        String token = header != null && header.regionMatches(true, 0, "Bearer ", 0, 7) ? header.substring(7).trim() : null;

        synchronized (dbLock) {   // one JDBC connection -> one request at a time
            try {
                try {
                    db.ensureConnected();
                } catch (SQLException e) {
                    e.printStackTrace();
                    return Resp.json(503, map("error", "Cannot connect to MySQL database: " + e.getMessage()));
                }
                User user = null;
                if (matched.auth()) {
                    user = sessions.find(token).orElse(null);
                    if (user == null) return Resp.json(401, map("error", "Session expired. Please sign in again."));
                }
                Object result = matched.handler().handle(new Ctx(ex, user, token, pathVars, query, body));
                return result instanceof Resp r ? r : Resp.json(200, result);
            } catch (IllegalArgumentException e) {
                return Resp.json(400, map("error", e.getMessage()));
            } catch (SecurityException e) {
                return Resp.json(403, map("error", e.getMessage()));
            } catch (NotFoundException e) {
                return Resp.json(404, map("error", e.getMessage()));
            } catch (Exception e) {
                e.printStackTrace();
                return Resp.json(500, map("error", "Internal server error: " + e.getMessage()));
            }
        }
    }

    private Resp dispatchProfileApi(HttpExchange ex, String method, String path) {
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
        String header = ex.getRequestHeaders().getFirst("Authorization");
        String token = header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)
                ? header.substring(7).trim() : null;

        synchronized (dbLock) {
            try {
                db.ensureConnected();
            } catch (SQLException e) {
                e.printStackTrace();
                return Resp.json(503, map("error", "Cannot connect to MySQL database: " + e.getMessage()));
            }
            User user = sessions.find(token).orElse(null);
            if (user == null) return Resp.json(401, map("error", "Session expired. Please sign in again."));

            ApiServer.clearResponse();
            try {
                if (!ProfileApi.handle(ex, method, path.substring(4), query, user))
                    return Resp.json(404, map("error", "Not found: " + method + " " + path));
                Resp response = ApiServer.takeResponse();
                if (response == null)
                    return Resp.json(500, map("error", "The profile API did not create a response."));
                if (method.equals("GET") && response.status() == 200) {
                    if (path.equals("/api/me/profile")) {
                        Map<String, Object> profile = Json.parseObject(new String(response.body(), StandardCharsets.UTF_8));
                        String photo = loadPhoto(user.id());
                        profile.put("photo", photo.isEmpty() ? null : photo);
                        return Resp.json(200, profile);
                    }
                    if (path.equals("/api/records")) {
                        Map<String, Object> data = Json.parseObject(new String(response.body(), StandardCharsets.UTF_8));
                        if (data.get("students") instanceof List<?> students) {
                            attachPhotos(students, loadAllPhotos(), "id");
                        }
                        return Resp.json(200, data);
                    }
                    if (path.matches("^/api/classes/[^/]+/students$")) {
                        Object parsed = Json.parse(new String(response.body(), StandardCharsets.UTF_8));
                        if (parsed instanceof List<?> students) {
                            attachPhotos(students, loadAllPhotos(), "id");
                        }
                        return Resp.json(200, parsed);
                    }
                }
                return response;
            } catch (ApiServer.PayloadTooLargeException e) {
                return Resp.json(413, map("error", e.getMessage()));
            } catch (ApiServer.ApiException e) {
                return Resp.json(e.status(), map("error", e.getMessage()));
            } catch (IllegalArgumentException e) {
                return Resp.json(400, map("error", e.getMessage()));
            } catch (SecurityException e) {
                return Resp.json(403, map("error", e.getMessage()));
            } catch (Exception e) {
                e.printStackTrace();
                return Resp.json(500, map("error", "Internal server error."));
            } finally {
                ApiServer.clearResponse();
            }
        }
    }

    private Resp serveStatic(String path) throws IOException {
        if (publicDir == null) {
            if (path.equals("/")) return Resp.json(200, map("name", "Student Management API", "status", "ok",
                    "hint", "Open /api/health to test the connection."));
            return Resp.json(404, map("error", "Not found: " + path));
        }
        String rel = path.equals("/") ? "index.html" : path.substring(1);
        Path f = publicDir.resolve(rel).normalize();
        if (!f.startsWith(publicDir) || !Files.isRegularFile(f))
            return new Resp(404, "text/plain; charset=utf-8", ("Not found: " + path).getBytes(StandardCharsets.UTF_8), Map.of());
        String name = f.getFileName().toString().toLowerCase(Locale.ROOT);
        String type = name.endsWith(".html") ? "text/html; charset=utf-8"
                : name.endsWith(".js") ? "application/javascript; charset=utf-8"
                : name.endsWith(".css") ? "text/css; charset=utf-8"
                : name.endsWith(".json") ? "application/json; charset=utf-8"
                : name.endsWith(".svg") ? "image/svg+xml"
                : name.endsWith(".png") ? "image/png"
                : name.endsWith(".ico") ? "image/x-icon" : "application/octet-stream";
        byte[] content = Files.readAllBytes(f);
        return new Resp(200, type, content, Map.of("Cache-Control", "no-cache"));
    }

    private void send(HttpExchange ex, Resp r) throws IOException {
        var h = ex.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", allowedOrigin);
        h.set("Access-Control-Allow-Headers", "Content-Type, Authorization");
        h.set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
        h.set("Access-Control-Expose-Headers", "Content-Disposition");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Content-Type", r.type());
        if (r.headers() != null) r.headers().forEach(h::set);
        if (ex.getRequestURI().getPath().startsWith("/api/")) {
            h.set("Cache-Control", "no-store");
        }
        boolean head = ex.getRequestMethod().equalsIgnoreCase("HEAD");
        if (r.status() == 204 || head) {
            ex.sendResponseHeaders(r.status(), -1);
        } else {
            ex.sendResponseHeaders(r.status(), r.body().length);
            try (OutputStream os = ex.getResponseBody()) { os.write(r.body()); }
        }
        ex.close();
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return m;
        for (String part : raw.split("&")) {
            int i = part.indexOf('=');
            String k = URLDecoder.decode(i < 0 ? part : part.substring(0, i), StandardCharsets.UTF_8);
            String v = i < 0 ? "" : URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8);
            m.put(k, v);
        }
        return m;
    }
}

/**
 * Small bridge used by ProfileApi.java: it lets ProfileApi write its answer into a
 * thread-local response that Api.dispatchProfileApi() then sends.
 */
final class ApiServer {
    private static final int MAX_BODY = 1_000_000;
    private static final ThreadLocal<Api.Resp> RESPONSE = new ThreadLocal<>();
    static Database db;

    private ApiServer() {}

    static boolean handles(String path) {
        if (path.matches("^/api/records/[^/]+/photo$")) return false;
        return path.equals("/api/notices") || path.startsWith("/api/notices/")
                || path.equals("/api/me/profile") || path.equals("/api/me/subjects")
                || path.equals("/api/me/reports") || path.equals("/api/records")
                || path.startsWith("/api/records/")
                || path.equals("/api/classes") || path.startsWith("/api/classes/");
    }

    static boolean allows(String method, String path) {
        if (path.equals("/api/notices")) return method.equals("GET") || method.equals("POST");
        if (path.matches("^/api/notices/[^/]+$")) return method.equals("DELETE");
        if (path.equals("/api/classes")) return method.equals("GET") || method.equals("POST");
        if (path.matches("^/api/classes/[^/]+/students$")) return method.equals("GET") || method.equals("PUT");
        if (path.matches("^/api/classes/[^/]+$")) return method.equals("DELETE");
        if (path.equals("/api/me/profile")) return method.equals("GET") || method.equals("PUT");
        if (path.equals("/api/me/subjects") || path.equals("/api/records")) return method.equals("GET");
        if (path.equals("/api/me/reports")) return method.equals("GET") || method.equals("POST");
        if (path.matches("^/api/records/reports/[^/]+/resolve$")) return method.equals("POST");
        if (path.matches("^/api/records/[^/]+/subjects$")) return method.equals("PUT");
        return path.matches("^/api/records/[^/]+$") && method.equals("PUT");
    }

    static void json(HttpExchange ex, int status, Object value) {
        RESPONSE.set(Api.Resp.json(status, value));
    }

    static void ok(HttpExchange ex) {
        json(ex, 200, Map.of("ok", true));
    }

    static Map<String, Object> body(HttpExchange ex) throws IOException {
        byte[] raw = ex.getRequestBody().readNBytes(MAX_BODY + 1);
        if (raw.length > MAX_BODY) throw new PayloadTooLargeException();
        return Json.parseObject(new String(raw, StandardCharsets.UTF_8));
    }

    static String str(Map<String, Object> body, String key) {
        String value = Json.str(body, key);
        return value == null ? "" : value;
    }

    static Api.Resp takeResponse() {
        Api.Resp response = RESPONSE.get();
        RESPONSE.remove();
        return response;
    }

    static void clearResponse() {
        RESPONSE.remove();
    }

    static final class PayloadTooLargeException extends RuntimeException {
        PayloadTooLargeException() {
            super("Request is too large.");
        }
    }

    static final class ApiException extends RuntimeException {
        private final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }

        int status() {
            return status;
        }
    }
}
