import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/*
 * =====================================================================
 *  HTTP layer: server + router + static files + ROUTES
 * =====================================================================
 */
final class Api {
    private static final int MAX_BODY = 1_000_000;

    // ---------- tiny framework ----------

    record Ctx(HttpExchange ex, User user, String token, Map<String, String> path,
               Map<String, String> query, Map<String, Object> body) {
        String q(String k) { String v = query.get(k); return v == null ? "" : v; }
        String p(String k) { return path.get(k); }
        String s(String k) { return Json.str(body, k); }
        double n(String k, double fallback) { return Json.num(body, k, fallback); }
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

    // =================================================================
    //  ROUTES  (add new endpoints here)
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
        add("GET", "/api/me", true, c -> c.user());
        add("POST", "/api/me/password", true, c -> {
            auth.changePassword(c.user(), c.s("oldPassword") == null ? "" : c.s("oldPassword"),
                    c.s("newPassword") == null ? "" : c.s("newPassword"));
            return map("ok", true);
        });
        add("GET", "/api/dashboard", true, c -> features.dashboard(c.user()));

        // ----- users -----
        add("GET", "/api/users", true, c -> {
            if (c.user().is("STUDENT")) throw new SecurityException("You are not allowed to do this.");
            boolean studentsOnly = c.user().is("TEACHER");
            String q = c.q("q").trim();
            if (!q.isEmpty()) return school.search(q, studentsOnly);
            return studentsOnly ? school.students() : school.allUsers();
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
        add("DELETE", "/api/users/{id}", true, c -> { school.deleteUser(c.user(), c.p("id")); return map("ok", true); });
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
            return map("student", student, "components", comps, "subjects", subjects,
                    "average", avg, "gpa", school.gpaOf(subjects), "credits", credits);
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
            return map("limited", limited, "entries", limited ? school.topN(c.user(), 5) : school.leaderboard(c.user()));
        });
        add("GET", "/api/my-rank", true, c -> {
            need(c, "STUDENT");
            return map("rank", school.rankOf(c.user(), c.user().id()).orElse(null));
        });
        add("GET", "/api/honor-roll", true, c -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (StudentRank r : school.honorRoll(c.user()))
                out.add(map("rank", r.rank(), "studentId", r.studentId(), "name", r.name(), "average", r.average(),
                        "gpa", r.gpa(), "subjectCount", r.subjectCount(), "deansList", r.average() >= Config.DEAN_LIST_MIN));
            return out;
        });
        add("GET", "/api/failing", true, c -> school.failingStudents(c.user()));
        add("GET", "/api/stats", true, c -> school.classStats(c.user()));

        // ----- admin tools -----
        add("GET", "/api/audit", true, c -> {
            int limit = 50;
            try { if (!c.q("limit").isBlank()) limit = Math.max(1, Math.min(500, Integer.parseInt(c.q("limit")))); }
            catch (NumberFormatException ignored) {}
            return map("lines", school.auditTrail(c.user(), limit));
        });
        add("GET", "/api/export/grades.csv", true, c -> {
            Path f = school.exportCsv(c.user());
            return new Resp(200, "text/csv; charset=utf-8", Files.readAllBytes(f),
                    Map.of("Content-Disposition", "attachment; filename=\"grades.csv\""));
        });
        add("GET", "/api/backup", true, c -> {
            Path f = school.backup(c.user());
            return new Resp(200, "text/plain; charset=utf-8", Files.readAllBytes(f),
                    Map.of("Content-Disposition", "attachment; filename=\"" + f.getFileName() + "\""));
        });

        // ----- attendance -----
        add("GET", "/api/attendance", true, c -> features.roster(c.user(), c.q("subject"), c.q("date")));
        add("POST", "/api/attendance", true, c -> {
            Object recs = c.body().get("records");
            int n = features.saveAttendance(c.user(), c.s("subject"), c.s("date"),
                    recs instanceof List<?> l ? l : List.of());
            return map("saved", n);
        });
        add("GET", "/api/students/{id}/attendance", true, c -> features.studentAttendance(c.user(), c.p("id")));

        // ----- assignments -----
        add("GET", "/api/assignments", true, c -> features.assignments(c.user(), c.q("subject")));
        add("POST", "/api/assignments", true, c -> {
            need(c, "ADMIN", "TEACHER");
            String subject = c.user().is("TEACHER") ? c.user().subject() : c.s("subject");
            return map("id", features.createAssignment(c.user(), subject, c.s("title"), c.s("description"),
                    c.s("dueDate"), c.n("maxScore", 100)));
        });
        add("PUT", "/api/assignments/{id}", true, c -> {
            features.updateAssignment(c.user(), c.id(), c.s("title"), c.s("description"), c.s("dueDate"), c.n("maxScore", 100));
            return map("ok", true);
        });
        add("DELETE", "/api/assignments/{id}", true, c -> { features.deleteAssignment(c.user(), c.id()); return map("ok", true); });
        add("POST", "/api/assignments/{id}/submit", true, c -> features.submit(c.user(), c.id(), c.s("content")));
        add("GET", "/api/assignments/{id}/submissions", true, c -> features.submissions(c.user(), c.id()));
        add("POST", "/api/assignments/{id}/grade", true, c -> {
            features.gradeSubmission(c.user(), c.id(), c.s("studentId") == null ? "" : c.s("studentId"),
                    c.n("score", Double.NaN), c.s("feedback"));
            return map("ok", true);
        });

        // ----- announcements -----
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
        } catch (Throwable t) {
            t.printStackTrace();
            resp = Resp.json(500, map("error", "Internal server error."));
        }
        send(ex, resp);
    }

    private Resp dispatch(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod().toUpperCase();
        String path = ex.getRequestURI().getPath();
        if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);

        if (method.equals("OPTIONS")) return new Resp(204, "text/plain", new byte[0], Map.of());

        if (!(path.equals("/api") || path.startsWith("/api/"))) {
            if (!method.equals("GET") && !method.equals("HEAD")) return Resp.json(405, map("error", "Method not allowed."));
            return serveStatic(path);
        }

        // find route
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
            pathVars.put(matched.names().get(i), URLDecoder.decode(mm.group(i + 1), StandardCharsets.UTF_8));
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());

        Map<String, Object> body = new LinkedHashMap<>();
        if (!method.equals("GET") && !method.equals("HEAD")) {
            byte[] raw = ex.getRequestBody().readNBytes(MAX_BODY + 1);
            if (raw.length > MAX_BODY) return Resp.json(413, map("error", "Request is too large."));
            try { body = Json.parseObject(new String(raw, StandardCharsets.UTF_8)); }
            catch (IllegalArgumentException e) { return Resp.json(400, map("error", e.getMessage())); }
        }

        String header = ex.getRequestHeaders().getFirst("Authorization");
        String token = header != null && header.regionMatches(true, 0, "Bearer ", 0, 7) ? header.substring(7).trim() : null;

        synchronized (dbLock) {   // one JDBC connection -> one request at a time
            try {
                db.ensureConnected();
            } catch (SQLException e) {
                System.out.println("Database unavailable: " + e.getMessage());
                return Resp.json(503, map("error", "Database is not reachable. Check the MySQL settings of the backend."));
            }
            try {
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
                return Resp.json(500, map("error", "Internal server error."));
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
        String name = f.getFileName().toString().toLowerCase();
        String type = name.endsWith(".html") ? "text/html; charset=utf-8"
                : name.endsWith(".js") ? "application/javascript; charset=utf-8"
                : name.endsWith(".css") ? "text/css; charset=utf-8"
                : name.endsWith(".json") ? "application/json; charset=utf-8"
                : name.endsWith(".svg") ? "image/svg+xml"
                : name.endsWith(".png") ? "image/png"
                : name.endsWith(".ico") ? "image/x-icon" : "application/octet-stream";
        return new Resp(200, type, Files.readAllBytes(f), Map.of("Cache-Control", "no-cache"));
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
