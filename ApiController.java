import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class ApiController {

    static class NameReq {
        public String name;
        public String name() { return name; }
    }

    static class StudentReq {
        public String name;
        public String cls;
        public String name() { return name; }
        public String cls() { return cls; }
    }

    static class PhotoReq {
        public String photo;
        public String photo() { return photo; }
    }

    static class StatusReq {
        public String status;
        public String status() { return status; }
    }

    static class BulkAttendanceReq {
        public String cls;
        public String status;
        public String cls() { return cls; }
        public String status() { return status; }
    }

    static class ScoreReq {
        public int studentId;
        public int courseId;
        public int quiz;
        public int midterm;
        public int finalExam;
        public int studentId() { return studentId; }
        public int courseId() { return courseId; }
        public int quiz() { return quiz; }
        public int midterm() { return midterm; }
        public int finalExam() { return finalExam; }
    }

    static class WeightsReq {
        public int quiz;
        public int midterm;
        public int finalExam;
        public int quiz() { return quiz; }
        public int midterm() { return midterm; }
        public int finalExam() { return finalExam; }
    }

    static class GradeReq {
        public int score;
        public int score() { return score; }
    }

    private final JdbcTemplate db;

    public ApiController(JdbcTemplate db) {
        this.db = db;
    }

    // ---------- helpers ----------
    private static String clean(String s) {
        return s == null ? "" : s.replaceAll("[^\\p{L}\\p{N}_\\- ]", "").trim();
    }

    private static void bad(String message) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static void found(int rows) {
        if (rows == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not found");
    }

    private static boolean pct(int v) {
        return v >= 0 && v <= 100;
    }

    // ---------- dashboard ----------
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return Map.of(
                "students", db.queryForObject("SELECT COUNT(*) FROM student", Integer.class),
                "teachers", db.queryForObject("SELECT COUNT(*) FROM teacher", Integer.class),
                "subjects", db.queryForObject("SELECT COUNT(*) FROM course", Integer.class));
    }

    // ---------- classes ----------
    @GetMapping("/classes")
    public List<String> classes() {
        return db.queryForList("SELECT name FROM school_class", String.class);
    }

    @PostMapping("/classes")
    public Map<String, String> addClass(@RequestBody NameReq r) {
        String name = clean(r.name());
        if (name.isEmpty()) bad("Class name is required");
        db.update("INSERT IGNORE INTO school_class(name) VALUES (?)", name);
        return Map.of("name", name);
    }

    // ---------- students ----------
    @GetMapping("/students")
    public List<Map<String, Object>> students() {
        return db.queryForList("SELECT id, CONCAT('S', 1000 + id) AS code, name, "
            + "class_name AS cls, photo, attendance FROM student ORDER BY id");
    }

    @PostMapping("/students")
    public Map<String, Object> addStudent(@RequestBody StudentReq r) {
        String name = r.name() == null ? "" : r.name().trim();
        String cls = clean(r.cls());
        if (name.isEmpty()) bad("Name is required");
        if (cls.isEmpty()) bad("Class is required");
        db.update("INSERT IGNORE INTO school_class(name) VALUES (?)", cls);

        KeyHolder keys = new GeneratedKeyHolder();
        db.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO student(name, class_name) VALUES (?, ?)", Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, name);
            ps.setString(2, cls);
            return ps;
        }, keys);
        int id = keys.getKey().intValue();
        db.update("INSERT INTO score(student_id, course_id) SELECT ?, id FROM course", id);
        return Map.of("id", id);
    }

    @PutMapping("/students/{id}")
    public void updateStudent(@PathVariable int id, @RequestBody StudentReq r) {
        String name = r.name() == null ? "" : r.name().trim();
        String cls = clean(r.cls());
        if (name.isEmpty() || cls.isEmpty()) bad("Name and class are required");
        db.update("INSERT IGNORE INTO school_class(name) VALUES (?)", cls);
        found(db.update("UPDATE student SET name = ?, class_name = ? WHERE id = ?", name, cls, id));
    }

    @DeleteMapping("/students/{id}")
    public void deleteStudent(@PathVariable int id) {
        found(db.update("DELETE FROM student WHERE id = ?", id));
    }

    @PutMapping("/students/{id}/photo")
    public void updatePhoto(@PathVariable int id, @RequestBody PhotoReq r) {
        String p = r.photo();
        if (p == null || !p.startsWith("data:image/")) bad("Photo must be an image data URL");
        if (p.length() > 500_000) bad("Photo is too large");
        found(db.update("UPDATE student SET photo = ? WHERE id = ?", p, id));
    }

    /** Stub: wire this to your email service or auth provider when you add real logins. */
    @PostMapping("/students/{id}/reset-password")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, String> resetPassword(@PathVariable int id) {
        Integer n = db.queryForObject("SELECT COUNT(*) FROM student WHERE id = ?", Integer.class, id);
        if (n == null || n == 0) found(0);
        return Map.of("message", "Password reset requested");
    }

    // ---------- attendance ----------
    private static void checkStatus(String s) {
        if (s == null || !s.matches("[PLA]")) bad("Status must be P, L or A");
    }

    @PutMapping("/students/{id}/attendance")
    public void setAttendance(@PathVariable int id, @RequestBody StatusReq r) {
        checkStatus(r.status());
        found(db.update("UPDATE student SET attendance = ? WHERE id = ?", r.status(), id));
    }

    @PutMapping("/attendance")
    public void setAttendanceBulk(@RequestBody BulkAttendanceReq r) {
        checkStatus(r.status());
        if (r.cls() == null || r.cls().equals("all")) {
            db.update("UPDATE student SET attendance = ?", r.status());
        } else {
            db.update("UPDATE student SET attendance = ? WHERE class_name = ?", r.status(), r.cls());
        }
    }

    // ---------- courses, scores, weights ----------
    @GetMapping("/courses")
    public List<Map<String, Object>> courses() {
        return db.queryForList("SELECT id, name, credits, max_score AS maxScore FROM course ORDER BY id");
    }

    static class CourseReq {
        public String name;
        public int credits;
        public int maxScore;
        public String name() { return name; }
        public int credits() { return credits; }
        public int maxScore() { return maxScore; }
    }

    private static String courseName(CourseReq r) {
        String name = r.name() == null ? "" : r.name().replaceAll("[<>&\"'`]", "").trim();
        if (name.isEmpty()) bad("Subject name is required");
        if (r.credits() < 1 || r.credits() > 10) bad("Credits must be 1 to 10");
        if (r.maxScore() < 1 || r.maxScore() > 1000) bad("Full score must be 1 to 1000");
        return name;
    }

    /** New subjects start every student at 70% of the full score; teachers then edit. */
    @PostMapping("/courses")
    public Map<String, Object> addCourse(@RequestBody CourseReq r) {
        String name = courseName(r);
        KeyHolder keys = new GeneratedKeyHolder();
        try {
            db.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO course(name, credits, max_score) VALUES (?, ?, ?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, name);
                ps.setInt(2, r.credits());
                ps.setInt(3, r.maxScore());
                return ps;
            }, keys);
        } catch (DuplicateKeyException e) {
            bad("Subject already exists");
        }
        int id = keys.getKey().intValue();
        int start = (int) Math.round(r.maxScore() * 0.7);
        db.update("INSERT INTO score(student_id, course_id, quiz, midterm, final_exam) SELECT id, ?, ?, ?, ? FROM student",
                id, start, start, start);
        return Map.of("id", id);
    }

    /** Changing the full score rescales existing scores so each student keeps the same percentage. */
    @PutMapping("/courses/{id}")
    public void updateCourse(@PathVariable int id, @RequestBody CourseReq r) {
        String name = courseName(r);
        List<Integer> old = db.queryForList("SELECT max_score FROM course WHERE id = ?", Integer.class, id);
        if (old.isEmpty()) found(0);
        int nm = r.maxScore(), om = old.get(0);
        try {
            db.update("UPDATE course SET name = ?, credits = ?, max_score = ? WHERE id = ?", name, r.credits(), nm, id);
        } catch (DuplicateKeyException e) {
            bad("Subject already exists");
        }
        db.update("UPDATE score SET quiz = LEAST(?, ROUND(quiz * ? / ?)), " +
            "midterm = LEAST(?, ROUND(midterm * ? / ?)), " +
            "final_exam = LEAST(?, ROUND(final_exam * ? / ?)) " +
            "WHERE course_id = ?", nm, nm, om, nm, nm, om, nm, nm, om, id);
    }

    @DeleteMapping("/courses/{id}")
    public void deleteCourse(@PathVariable int id) {
        Integer n = db.queryForObject("SELECT COUNT(*) FROM course", Integer.class);
        if (n != null && n <= 1) bad("Keep at least one subject");
        found(db.update("DELETE FROM course WHERE id = ?", id));
    }

    @GetMapping("/scores")
    public List<Map<String, Object>> scores() {
        return db.queryForList("SELECT student_id AS studentId, course_id AS courseId, "
            + "quiz, midterm, final_exam AS finalExam FROM score");
    }

    @PutMapping("/scores")
    public void saveScore(@RequestBody ScoreReq r) {
        List<Integer> mx = db.queryForList("SELECT max_score FROM course WHERE id = ?", Integer.class, r.courseId());
        if (mx.isEmpty()) found(0);
        int max = mx.get(0);
        for (int v : new int[]{r.quiz(), r.midterm(), r.finalExam()}) {
            if (v < 0 || v > max) bad("Scores must be 0 to " + max);
        }
        db.update("INSERT INTO score(student_id, course_id, quiz, midterm, final_exam) "
                + "VALUES (?, ?, ?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE quiz = VALUES(quiz), midterm = VALUES(midterm), "
                + "final_exam = VALUES(final_exam)",
                r.studentId(), r.courseId(), r.quiz(), r.midterm(), r.finalExam());
    }

    @GetMapping("/weights")
    public Map<String, Object> weights() {
        return db.queryForMap("SELECT quiz, midterm, final_exam AS finalExam FROM weights WHERE id = 1");
    }

    @PutMapping("/weights")
    public void saveWeights(@RequestBody WeightsReq r) {
        if (r.quiz() < 0 || r.midterm() < 0 || r.finalExam() < 0) bad("Weights cannot be negative");
        if (r.quiz() + r.midterm() + r.finalExam() <= 0) bad("At least one weight must be above 0");
        db.update("UPDATE weights SET quiz = ?, midterm = ?, final_exam = ? WHERE id = 1",
                r.quiz(), r.midterm(), r.finalExam());
    }

    // ---------- assignments ----------
    @GetMapping("/assignments")
    public List<Map<String, Object>> assignments() {
        return db.queryForList("SELECT id, title, course_id AS courseId, due_date AS due, status, score "
            + "FROM assignment ORDER BY id");
    }

    @PostMapping("/assignments/{id}/grade")
    public void grade(@PathVariable int id, @RequestBody GradeReq r) {
        if (!pct(r.score())) bad("Score must be 0 to 100");
        found(db.update("UPDATE assignment SET status = 'Graded', score = ? WHERE id = ? AND status = 'Submitted'",
                r.score(), id));
    }

    // ---------- teachers ----------
    @PostMapping("/teachers")
    public Map<String, String> addTeacher(@RequestBody NameReq r) {
        String name = r.name() == null ? "" : r.name().trim();
        if (name.isEmpty()) bad("Name is required");
        db.update("INSERT INTO teacher(name) VALUES (?)", name);
        return Map.of("name", name);
    }
}
