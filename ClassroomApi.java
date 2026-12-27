import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/*
 * ClassroomApi.java
 * =====================================================================
 * HTTP routes for classroom features + student photos.
 *
 * WIRING (must do BOTH):
 *   1. In Api.java's route dispatcher, add ONE line before the 404 fallback:
 *          if (ClassroomApi.handle(ex, method, path, query, me)) return;
 *   2. At server startup, set photoDb to an implementation of PhotoDb:
 *          ClassroomApi.photoDb = new ClassroomApi.PhotoDb() {
 *              public String queryString(String sql, Object... p) { return db.queryString(sql, p); }
 *              public int    update(String sql, Object... p)      { return db.update(sql, p); }
 *          };
 *      (replace `db` with whatever your project uses)
 *
 * Route table (paths relative to /api):
 *
 *   POST   /me/photo               {photo: "data:image/...;base64,..." | null}
 *   POST   /records/{id}/photo     admin only
 *   GET    /students/{id}/photo    serves raw image bytes
 *
 *   GET    /attendance[?subject=..&date=..&class=12A]
 *   POST   /attendance
 *   GET    /students/{id}/attendance
 *
 *   GET    /announcements[?limit=N]
 *   POST   /announcements
 *   DELETE /announcements/{id}
 *
 *   GET    /assignments[?subject=S]
 *   POST   /assignments
 *   PUT    /assignments/{id}
 *   DELETE /assignments/{id}
 *   GET    /assignments/{id}/submissions
 *   POST   /assignments/{id}/submit
 *   POST   /assignments/{id}/grade
 * =====================================================================
 */
final class ClassroomApi {

    // ---- Photo DB interface (wire once at server startup) ----
    interface PhotoDb {
        String queryString(String sql, Object... params);
        int    update(String sql, Object... params);
    }
    static PhotoDb photoDb;

    private ClassroomApi() {}

    /** Returns the public URL for a student photo, or null when none stored. */
    static String photoUrlFor(String studentId, String photo) {
        return (photo == null || photo.isEmpty())
            ? null
            : "/api/students/" + studentId + "/photo";
    }

    /** Adds "photoUrl" onto a student row map based on the stored photo string. */
    static void attachPhotoUrl(Map<String, Object> row, String photo) {
        if (row == null) return;
        Object sid = row.get("studentId");
        if (sid == null) sid = row.get("id");
        if (sid == null) return;
        row.put("photoUrl", photoUrlFor(String.valueOf(sid), photo));
    }

    /**
     * Single entry point.  Returns true if a route matched and the response
     * was written; false otherwise (caller will try its own routes / 404).
     */
    static boolean handle(HttpExchange ex, String method, String path,
                          Map<String, String> q, User me) throws IOException {

        // ============ PHOTO ROUTES (work without ClassroomService) ============

        // POST /api/me/photo  — student uploads own photo
        if (method.equals("POST") && path.equals("/me/photo")) {
            if (photoDb == null)
                throw new IllegalStateException("ClassroomApi.photoDb not wired");
            Map<String, Object> b = ApiServer.body(ex);
            String photo = readPhotoField(b);
            long now = System.currentTimeMillis() / 1000;
            photoDb.update(
                "INSERT INTO student_profiles (student_id, photo, updated_at) "
                + "VALUES (?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE photo = VALUES(photo), updated_at = VALUES(updated_at)",
                me.id, photo, now);
            ApiServer.ok(ex);
            return true;
        }

        // POST /api/records/{id}/photo  — admin uploads for any student
        if (method.equals("POST") && path.matches("^/records/[^/]+/photo$")) {
            if (photoDb == null)
                throw new IllegalStateException("ClassroomApi.photoDb not wired");
            if (!"ADMIN".equals(me.role))
                throw new IllegalArgumentException("Admin only.");
            String sid = path.substring("/records/".length(),
                                        path.length() - "/photo".length());
            Map<String, Object> b = ApiServer.body(ex);
            String photo = readPhotoField(b);
            long now = System.currentTimeMillis() / 1000;
            photoDb.update(
                "INSERT INTO student_profiles (student_id, photo, updated_at) "
                + "VALUES (?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE photo = VALUES(photo), updated_at = VALUES(updated_at)",
                sid, photo, now);
            ApiServer.ok(ex);
            return true;
        }

        // GET /api/students/{id}/photo  — serve image bytes
        if (method.equals("GET") && path.matches("^/students/[^/]+/photo$")) {
            if (photoDb == null)
                throw new IllegalStateException("ClassroomApi.photoDb not wired");
            String sid = path.substring("/students/".length(),
                                        path.length() - "/photo".length());
            String dataUrl = photoDb.queryString(
                "SELECT photo FROM student_profiles WHERE student_id=?", sid);
            if (dataUrl == null || dataUrl.isEmpty()
                || !dataUrl.startsWith("data:") || dataUrl.indexOf(',') < 0) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return true;
            }
            int comma = dataUrl.indexOf(',');
            String mime = dataUrl.substring(5, comma).split(";")[0];
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(dataUrl.substring(comma + 1));
            } catch (IllegalArgumentException e) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return true;
            }
            ex.getResponseHeaders().set("Content-Type", mime);
            ex.getResponseHeaders().set("Cache-Control", "public, max-age=3600");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
            return true;
        }

        // ============ CLASSROOM ROUTES (need ClassroomService) ============

        ClassroomService c = null; // wire via ApiServer.classroom if you want these live
        if (c == null) return false;

        // ---------------- attendance ----------------
        if (method.equals("GET") && path.equals("/attendance")) {
            String cls = q.getOrDefault("class", "").trim();
            Object roster = c.roster(me,
                    q.getOrDefault("subject", ""),
                    q.getOrDefault("date", ""));
            // attach photoUrl to each roster row
            if (photoDb != null && roster instanceof List<?>) {
                for (Object o : (List<?>) roster) {
                    if (o instanceof Map<?, ?>) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> row = (Map<String, Object>) o;
                        if (!row.containsKey("photoUrl")) {
                            Object sid = row.get("studentId");
                            if (sid != null) {
                                String photo = photoDb.queryString(
                                    "SELECT photo FROM student_profiles WHERE student_id=?",
                                    String.valueOf(sid));
                                attachPhotoUrl(row, photo);
                            }
                        }
                    }
                }
            }
            if (!cls.isBlank() && roster instanceof List<?> list) {
                List<Object> filtered = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        Object itemCls = m.get("className");
                        if (itemCls == null) itemCls = m.get("class");
                        if (itemCls == null) itemCls = m.get("grade");
                        if (cls.equals(String.valueOf(itemCls))) filtered.add(item);
                    }
                }
                ApiServer.json(ex, 200, filtered);
            } else {
                ApiServer.json(ex, 200, roster);
            }
            return true;
        }
        if (method.equals("POST") && path.equals("/attendance")) {
            Map<String, Object> b = ApiServer.body(ex);
            List<Object> records = new ArrayList<>();
            if (b.get("records") instanceof List<?> list) records.addAll(list);
            int n = c.saveAttendance(me,
                    ApiServer.str(b, "subject"),
                    ApiServer.str(b, "date"),
                    records);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("saved", n);
            ApiServer.json(ex, 200, out);
            return true;
        }
        if (method.equals("GET") && path.matches("^/students/[^/]+/attendance$")) {
            String sid = path.substring("/students/".length(),
                    path.length() - "/attendance".length());
            ApiServer.json(ex, 200, c.studentAttendance(me, sid));
            return true;
        }

        // ---------------- announcements ----------------
        if (method.equals("GET") && path.equals("/announcements")) {
            int limit = 50;
            try {
                if (q.get("limit") != null && !q.get("limit").isBlank())
                    limit = Integer.parseInt(q.get("limit"));
            } catch (NumberFormatException ignored) {}
            ApiServer.json(ex, 200, c.announcements(me, limit));
            return true;
        }
        if (method.equals("POST") && path.equals("/announcements")) {
            Map<String, Object> b = ApiServer.body(ex);
            long id = c.postAnnouncement(me,
                    ApiServer.str(b, "title"),
                    ApiServer.str(b, "body"),
                    ApiServer.str(b, "audience"));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            ApiServer.json(ex, 200, out);
            return true;
        }
        if (method.equals("DELETE") && path.matches("^/announcements/[^/]+$")) {
            String mid = path.substring("/announcements/".length());
            long id;
            try { id = Long.parseLong(mid); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Bad announcement id."); }
            c.deleteAnnouncement(me, id);
            ApiServer.ok(ex);
            return true;
        }

        // ---------------- assignments ----------------
        if (method.equals("GET") && path.equals("/assignments")) {
            ApiServer.json(ex, 200, c.assignments(me, q.getOrDefault("subject", "")));
            return true;
        }
        if (method.equals("POST") && path.equals("/assignments")) {
            Map<String, Object> b = ApiServer.body(ex);
            double max = Json.num(b, "maxScore", 100);
            long id = c.createAssignment(me,
                    ApiServer.str(b, "subject"),
                    ApiServer.str(b, "title"),
                    ApiServer.str(b, "description"),
                    ApiServer.str(b, "dueDate"),
                    max);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            ApiServer.json(ex, 200, out);
            return true;
        }
        if (method.equals("PUT") && path.matches("^/assignments/[^/]+$")) {
            long id;
            try { id = Long.parseLong(path.substring("/assignments/".length())); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Bad assignment id."); }
            Map<String, Object> b = ApiServer.body(ex);
            double max = Json.num(b, "maxScore", 100);
            c.updateAssignment(me, id,
                    ApiServer.str(b, "title"),
                    ApiServer.str(b, "description"),
                    ApiServer.str(b, "dueDate"),
                    max);
            ApiServer.ok(ex);
            return true;
        }
        if (method.equals("DELETE") && path.matches("^/assignments/[^/]+$")) {
            long id;
            try { id = Long.parseLong(path.substring("/assignments/".length())); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Bad assignment id."); }
            c.deleteAssignment(me, id);
            ApiServer.ok(ex);
            return true;
        }
        if (method.equals("GET") && path.matches("^/assignments/[^/]+/submissions$")) {
            String mid = path.substring("/assignments/".length(),
                    path.length() - "/submissions".length());
            long id;
            try { id = Long.parseLong(mid); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Bad assignment id."); }
            ApiServer.json(ex, 200, c.submissions(me, id));
            return true;
        }
        if (method.equals("POST") && path.matches("^/assignments/[^/]+/submit$")) {
            String mid = path.substring("/assignments/".length(),
                    path.length() - "/submit".length());
            long id;
            try { id = Long.parseLong(mid); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Bad assignment id."); }
            Map<String, Object> b = ApiServer.body(ex);
            ApiServer.json(ex, 200, c.submit(me, id, ApiServer.str(b, "content")));
            return true;
        }
        if (method.equals("POST") && path.matches("^/assignments/[^/]+/grade$")) {
            String mid = path.substring("/assignments/".length(),
                    path.length() - "/grade".length());
            long id;
            try { id = Long.parseLong(mid); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Bad assignment id."); }
            Map<String, Object> b = ApiServer.body(ex);
            c.gradeSubmission(me, id,
                    ApiServer.str(b, "studentId"),
                    Json.num(b, "score", Double.NaN),
                    ApiServer.str(b, "feedback"));
            ApiServer.ok(ex);
            return true;
        }

        return false;
    }

    /** Validates the "photo" field in the request body. */
    private static String readPhotoField(Map<String, Object> b) {
        Object raw = b.get("photo");
        if (raw == null || "".equals(raw)) return null;
        String photo = String.valueOf(raw);
        if (!photo.startsWith("data:image/"))
            throw new IllegalArgumentException("photo must be a data:image/... URL");
        if (photo.length() > 5_000_000)
            throw new IllegalArgumentException("photo too large (max ~5 MB)");
        return photo;
    }
}