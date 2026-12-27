/* =====================================================================
   features.js  -  extra pages built on top of app.js   (Java API + MySQL version)

     • Attendance     (teacher/admin take it, student views own, class filter)
     • Assignments    (teacher creates + grades, student submits)
     • Announcements  (title, description, author, date, IMPORTANT notice)
     • My Profile     (student: view info, photo upload, update contact, report mistakes)
     • My Subjects    (student: enrolled subjects)
     • Student Records(admin: correct records, photo upload, enrolments, review reports)
     • Dashboard widgets

   This file only needs window.SMS from app.js.
   The new pages talk to the routes in ProfileApi.java
   (/api/notices, /api/me/..., /api/records/..., /api/students/.../photo).
   ===================================================================== */
(function () {
  "use strict";
  var S = window.SMS;
  if (!S) {
    console.error("features.js: app.js did not load");
    return;
  }
  var esc = S.esc,
    api = S.api,
    num = S.num,
    table = S.table,
    bind = S.bind,
    toast = S.toast;
  var ALL = ["ADMIN", "TEACHER", "STUDENT"],
    STAFF = ["ADMIN", "TEACHER"];

  function statusBadge(st) {
    var cls =
      { PRESENT: "pass", LATE: "c", EXCUSED: "b", ABSENT: "fail" }[st] ||
      "muted";
    return (
      '<span class="badge badge-' + cls + '">' + esc(st || "—") + "</span>"
    );
  }
  function fmtDay(s) {
    return s ? esc(s) : "no deadline";
  }
  function val(v) {
    return v === null || v === undefined ? "" : String(v);
  }
  function fail(e) {
    toast((e && e.message) || "Something went wrong", "error");
  }

  // =====================================================================
  //  PHOTO HELPERS  (shared by attendance, profile, records)
  // =====================================================================
  function initialsOf(name) {
    var s = String(name || "").trim();
    if (!s) return "??";
    var parts = s.split(/\s+/);
    if (parts.length === 1) return parts[0].slice(0, 2).toUpperCase();
    return (parts[0][0] + parts[parts.length - 1][0]).toUpperCase();
  }

  /** Student object -> photo src (URL or data URL) or null.
      Accepts {photoUrl}, {photo:"/api/..."} or {photo:"data:image/..."} */
  function studentPhoto(r) {
    if (!r) return null;
    var p = r.photoUrl || r.photo;
    if (!p) return null;
    if (/^data:/.test(p)) return p;
    if (/^(https?:|\/)/.test(p)) return p;
    return "data:image/jpeg;base64," + p; // raw base64 fallback
  }

  /** Renders either a photo or the initials avatar. cls defaults to att-avatar. */
  function avatarHtml(photoSrc, name, cls) {
    cls = cls || "att-avatar";
    if (photoSrc) {
      return (
        '<div class="' +
        cls +
        '"><img class="ph-avatar-img" src="' +
        esc(photoSrc) +
        "\" alt=\"\" onerror=\"this.style.display='none';this.parentNode.classList.add('ph-no-img');this.parentNode.insertAdjacentText('beforeend','" +
        esc(initialsOf(name)).replace(/'/g, "\\'") +
        "')\"></div>"
      );
    }
    return '<div class="' + cls + '">' + esc(initialsOf(name)) + "</div>";
  }

  /** Read a File, resize to <= maxSize px, return JPEG data URL. */
  function readImageFile(file) {
    return new Promise(function (resolve, reject) {
      if (!file) return reject(new Error("No file selected"));
      if (!/^image\//.test(file.type))
        return reject(new Error("Please choose an image file"));
      if (file.size > 10 * 1024 * 1024)
        return reject(new Error("Image is too large (max 10 MB)"));
      var reader = new FileReader();
      reader.onload = function () {
        var img = new Image();
        img.onload = function () {
          var MAX = 400;
          var w = img.width,
            h = img.height;
          if (w > MAX || h > MAX) {
            var ratio = Math.min(MAX / w, MAX / h);
            w = Math.max(1, Math.round(w * ratio));
            h = Math.max(1, Math.round(h * ratio));
          }
          var canvas = document.createElement("canvas");
          canvas.width = w;
          canvas.height = h;
          canvas.getContext("2d").drawImage(img, 0, 0, w, h);
          try {
            resolve(canvas.toDataURL("image/jpeg", 0.85));
          } catch (e) {
            reject(new Error("Could not process image"));
          }
        };
        img.onerror = function () {
          reject(new Error("Could not read image"));
        };
        img.src = reader.result;
      };
      reader.onerror = function () {
        reject(new Error("Could not read file"));
      };
      reader.readAsDataURL(file);
    });
  }

  function ensurePhotoStyles() {
    if (document.getElementById("photo-styles")) return;
    var style = document.createElement("style");
    style.id = "photo-styles";
    style.textContent =
      ".ph-avatar-img{width:100%;height:100%;object-fit:cover;border-radius:50%;display:block}" +
      ".ph-no-img{display:flex;align-items:center;justify-content:center}" +
      ".ph-upload-wrap{display:flex;align-items:center;gap:18px;margin:12px 0 18px;padding:16px;border-radius:14px;background:var(--bg-2);border:1px solid var(--border)}" +
      ".ph-upload-preview{width:88px;height:88px;border-radius:50%;overflow:hidden;background:linear-gradient(135deg,var(--primary),var(--primary-2));color:#fff;display:flex;align-items:center;justify-content:center;font-weight:700;font-size:28px;flex-shrink:0;border:3px solid var(--border-2);box-shadow:0 6px 20px rgba(99,102,241,.28)}" +
      ".ph-upload-preview img{width:100%;height:100%;object-fit:cover;display:block}" +
      ".ph-upload-input{display:none}" +
      ".ph-upload-label{padding:8px 14px;border:1px solid var(--border-2);border-radius:10px;background:var(--card);cursor:pointer;font-size:13px;font-weight:600;color:var(--text);display:inline-block;transition:background .15s,border-color .15s,transform .12s}" +
      ".ph-upload-label:hover{background:var(--card-hover);border-color:var(--primary);transform:translateY(-1px)}" +
      ".ph-upload-btn{padding:8px 14px;border:1px solid rgba(239,68,68,.32);border-radius:10px;background:var(--danger-soft);cursor:pointer;font-size:13px;font-weight:600;color:#fca5a5;margin-left:8px;transition:background .15s}" +
      "[data-theme='light'] .ph-upload-btn{color:#dc2626}" +
      ".ph-upload-btn:hover{background:rgba(239,68,68,.22)}" +
      ".ph-upload-hint{font-size:12px;color:var(--muted);margin-top:6px}" +
      ".ph-thumb-btn{width:40px;height:40px;border-radius:50%;padding:0;border:2px solid var(--border-2);overflow:hidden;cursor:pointer;background:linear-gradient(135deg,var(--primary),var(--primary-2));color:#fff;font-weight:600;font-size:13px;display:inline-flex;align-items:center;justify-content:center;transition:border-color .15s,transform .15s}" +
      ".ph-thumb-btn img{width:100%;height:100%;object-fit:cover;display:block}" +
      ".ph-thumb-btn:hover{border-color:var(--primary);transform:scale(1.06)}";
    document.head.appendChild(style);
  }

  // =====================================================================
  //  ATTENDANCE
  // =====================================================================
  S.registerPage({
    id: "attendance",
    title: "Attendance",
    icon: "🗓",
    group: "Academics",
    roles: ALL,
    order: 50,
    render: function (el, ctx) {
      var user = ctx.user;
      if (user.role === "STUDENT") return renderStudent(el, user);
      return renderStaff(el, user);
    },
  });

  function renderStudent(el, user) {
    return api(
      "/api/students/" + encodeURIComponent(user.id) + "/attendance",
    ).then(function (d) {
      var html =
        '<div class="grid grid-3" style="margin-bottom:20px">' +
        S.statCard(
          "Overall attendance",
          d.overallRate === null ? "—" : num(d.overallRate, 0) + "%",
          "present + late, excused days not counted",
        ) +
        "</div>";
      html +=
        '<div class="card" style="margin-bottom:16px"><h3 style="margin-bottom:12px">By subject</h3>' +
        table(
          ["Subject", "Present", "Late", "Absent", "Excused", "Rate"],
          d.summary.map(function (s) {
            return (
              "<tr><td>" +
              esc(s.subject) +
              "</td><td>" +
              s.present +
              "</td><td>" +
              s.late +
              "</td><td>" +
              s.absent +
              "</td><td>" +
              s.excused +
              "</td><td>" +
              (s.rate === null ? "—" : num(s.rate, 0) + "%") +
              "</td></tr>"
            );
          }),
          "No attendance recorded yet.",
        ) +
        "</div>";
      html +=
        '<div class="card"><h3 style="margin-bottom:12px">Recent days</h3>' +
        table(
          ["Date", "Subject", "Status", "Note"],
          d.records.map(function (r) {
            return (
              "<tr><td>" +
              esc(r.date) +
              "</td><td>" +
              esc(r.subject) +
              "</td><td>" +
              statusBadge(r.status) +
              "</td><td>" +
              esc(r.note || "") +
              "</td></tr>"
            );
          }),
          "Nothing yet.",
        ) +
        "</div>";
      el.innerHTML = html;
    });
  }

  /* Dead code kept for reference — overridden by the working renderStaff below. */
  function renderStaff(el, user) {
    var isTeacher = user.role === "TEACHER";
    return (
      isTeacher
        ? Promise.resolve([{ name: user.subject }])
        : api("/api/subjects")
    ).then(function (subjects) {
      if (!subjects.length) {
        el.innerHTML =
          '<div class="empty">Add a subject first (Subjects page, or add a teacher with a subject).</div>';
        return;
      }
      el.innerHTML =
        '<div class="toolbar"><label class="subtitle">Subject</label>' +
        (isTeacher
          ? "<strong>" + esc(user.subject) + "</strong>"
          : '<select class="input" id="att-subject" style="max-width:220px">' +
            subjects
              .map(function (s) {
                return "<option>" + esc(s.name) + "</option>";
              })
              .join("") +
            "</select>") +
        '<label class="subtitle">Date</label><input class="input" id="att-date" type="date" value="' +
        S.todayStr() +
        '" style="max-width:180px">' +
        '<div class="spacer"></div><button class="btn btn-secondary" data-act="allpresent">Mark all present</button>' +
        '<button class="btn btn-primary" data-act="save">Save attendance</button></div><div id="att-body"></div>';

      var subj = function () {
        return isTeacher
          ? user.subject
          : el.querySelector("#att-subject").value;
      };
      var date = function () {
        return el.querySelector("#att-date").value;
      };

      function load() {
        var body = el.querySelector("#att-body");
        if (!date()) {
          body.innerHTML = '<div class="empty">Pick a date.</div>';
          return Promise.resolve();
        }
        return api(
          "/api/attendance?subject=" +
            encodeURIComponent(subj()) +
            "&date=" +
            encodeURIComponent(date()),
        ).then(function (rows) {
          body.innerHTML = table(
            ["Student", "Status", "Note"],
            rows.map(function (r) {
              return (
                '<tr data-sid="' +
                esc(r.studentId) +
                '"><td><strong>' +
                esc(r.studentId) +
                "</strong> " +
                esc(r.name) +
                "</td><td>" +
                '<select class="input att-status" style="max-width:150px"><option value="">— not marked —</option>' +
                ["PRESENT", "LATE", "ABSENT", "EXCUSED"]
                  .map(function (st) {
                    return (
                      "<option" +
                      (r.status === st ? " selected" : "") +
                      ">" +
                      st +
                      "</option>"
                    );
                  })
                  .join("") +
                '</select></td><td><input class="input att-note" maxlength="200" value="' +
                esc(r.note || "") +
                '" placeholder="optional"></td></tr>'
              );
            }),
            "No students registered yet.",
          );
        });
      }
      el.querySelector("#att-date").addEventListener("change", load);
      var sel = el.querySelector("#att-subject");
      if (sel) sel.addEventListener("change", load);

      bind(el, {
        allpresent: function () {
          el.querySelectorAll(".att-status").forEach(function (s) {
            s.value = "PRESENT";
          });
        },
        save: function () {
          var records = Array.prototype.map.call(
            el.querySelectorAll("#att-body tbody tr"),
            function (tr) {
              return {
                studentId: tr.dataset.sid,
                status: tr.querySelector(".att-status").value,
                note: tr.querySelector(".att-note").value,
              };
            },
          );
          return api("/api/attendance", {
            method: "POST",
            body: { subject: subj(), date: date(), records: records },
          }).then(function (r) {
            toast("Attendance saved (" + r.saved + " students)", "success");
          });
        },
      });
      return load();
    });
  }

  // =====================================================================
  //  ASSIGNMENTS
  // =====================================================================
  S.registerPage({
    id: "assignments",
    title: "Assignments",
    icon: "📋",
    group: "Academics",
    roles: ALL,
    order: 60,
    render: function (el, ctx) {
      var user = ctx.user,
        isStaff = user.role !== "STUDENT",
        list = [],
        subjectNames = [];

      function card(a) {
        var h =
          '<div class="card post" style="margin-bottom:14px"><div class="toolbar" style="margin-bottom:0"><h3>' +
          esc(a.title) +
          "</h3>" +
          '<span class="badge badge-muted">' +
          esc(a.subject) +
          '</span><div class="spacer"></div>';
        if (isStaff) {
          h +=
            '<span class="subtitle">' +
            a.submissionCount +
            " submitted · " +
            a.ungradedCount +
            " to grade</span>" +
            '<button class="btn btn-secondary btn-sm" data-act="subs" data-id="' +
            a.id +
            '">Submissions</button>' +
            '<button class="btn btn-secondary btn-sm" data-act="edit" data-id="' +
            a.id +
            '">Edit</button>' +
            '<button class="btn btn-danger btn-sm" data-act="del" data-id="' +
            a.id +
            '">Delete</button>';
        } else {
          var m = a.mySubmission;
          if (m && m.score !== null)
            h +=
              '<span class="badge badge-pass">Graded ' +
              num(m.score) +
              " / " +
              num(a.maxScore, 0) +
              "</span>";
          else if (m)
            h +=
              '<span class="badge badge-b">Submitted' +
              (m.late ? " (late)" : "") +
              "</span>" +
              '<button class="btn btn-secondary btn-sm" data-act="submit" data-id="' +
              a.id +
              '">Edit answer</button>';
          else
            h +=
              (a.overdue
                ? '<span class="badge badge-fail">Overdue</span>'
                : '<span class="badge badge-c">To do</span>') +
              '<button class="btn btn-primary btn-sm" data-act="submit" data-id="' +
              a.id +
              '">Submit</button>';
        }
        h +=
          '</div><p class="subtitle" style="margin-top:4px">Due: ' +
          fmtDay(a.dueDate) +
          " · max " +
          num(a.maxScore, 0) +
          " points</p>";
        if (a.description) h += "<p>" + esc(a.description) + "</p>";
        if (!isStaff && a.mySubmission && a.mySubmission.feedback)
          h +=
            '<p class="subtitle" style="margin-top:8px">Teacher feedback: ' +
            esc(a.mySubmission.feedback) +
            "</p>";
        return h + "</div>";
      }
      function draw() {
        el.querySelector("#asg-list").innerHTML = list.length
          ? list.map(card).join("")
          : '<div class="empty">No assignments yet.</div>';
      }
      function load() {
        return api("/api/assignments").then(function (d) {
          list = d;
          draw();
        });
      }
      function find(id) {
        return list.filter(function (a) {
          return String(a.id) === String(id);
        })[0];
      }

      function assignmentForm(a) {
        var fields = [];
        if (!a) {
          fields.push(
            user.role === "TEACHER"
              ? {
                  name: "subject",
                  label: "Subject",
                  value: user.subject,
                  readonly: true,
                }
              : {
                  name: "subject",
                  label: "Subject",
                  required: true,
                  list: subjectNames,
                },
          );
        }
        fields.push(
          {
            name: "title",
            label: "Title",
            value: a ? a.title : "",
            required: true,
          },
          {
            name: "description",
            label: "Instructions",
            type: "textarea",
            value: a ? a.description : "",
          },
          {
            name: "dueDate",
            label: "Due date",
            type: "date",
            value: a ? a.dueDate : "",
          },
          {
            name: "maxScore",
            label: "Max score",
            type: "number",
            min: 1,
            max: 1000,
            step: "0.5",
            value: a ? a.maxScore : 100,
            required: true,
          },
        );
        S.openForm({
          title: a ? "Edit assignment" : "New assignment",
          fields: fields,
          onSubmit: function (v) {
            v.maxScore = Number(v.maxScore);
            return api(a ? "/api/assignments/" + a.id : "/api/assignments", {
              method: a ? "PUT" : "POST",
              body: v,
            }).then(function () {
              toast("Saved", "success");
              return load();
            });
          },
        });
      }

      function showSubmissions(id) {
        return api("/api/assignments/" + id + "/submissions").then(
          function (d) {
            var a = d.assignment;
            var m = S.openModal(
              "<h2>" +
                esc(a.title) +
                '</h2><p class="subtitle">' +
                esc(a.subject) +
                " · max " +
                num(a.maxScore, 0) +
                " · due " +
                fmtDay(a.dueDate) +
                "</p>" +
                table(
                  ["Student", "Status", "Score", "Answer", ""],
                  d.submissions.map(function (s) {
                    return (
                      '<tr><td><div class="student-cell">' +
                      avatarHtml(studentPhoto(s), s.name, "student-avatar") +
                      "<span><strong>" +
                      esc(s.studentId) +
                      "</strong> " +
                      esc(s.name) +
                      "</span></div></td><td>" +
                      (s.submitted
                        ? '<span class="badge badge-b">Submitted</span>' +
                          (s.late
                            ? ' <span class="badge badge-fail">late</span>'
                            : "")
                        : '<span class="badge badge-muted">Missing</span>') +
                      "</td><td>" +
                      (s.score === null ? "—" : num(s.score)) +
                      "</td><td>" +
                      (s.submitted
                        ? "<details><summary>Read</summary><pre>" +
                          esc(s.content) +
                          "</pre>" +
                          (s.feedback
                            ? "<pre>Feedback: " + esc(s.feedback) + "</pre>"
                            : "") +
                          "</details>"
                        : "") +
                      "</td><td>" +
                      (s.submitted
                        ? '<button class="btn btn-primary btn-sm" data-sid="' +
                          esc(s.studentId) +
                          '" data-score="' +
                          (s.score === null ? "" : s.score) +
                          '" data-fb="' +
                          esc(s.feedback || "") +
                          '">Grade</button>'
                        : "") +
                      "</td></tr>"
                    );
                  }),
                  "No students registered yet.",
                ) +
                '<div class="modal-actions"><button class="btn btn-secondary" data-close>Close</button></div>',
              { wide: true },
            );
            m.querySelector("[data-close]").onclick = S.closeModal;
            m.querySelectorAll("button[data-sid]").forEach(function (b) {
              b.onclick = function () {
                S.openForm({
                  title: "Grade " + b.dataset.sid,
                  subtitle: "Out of " + num(a.maxScore, 0),
                  fields: [
                    {
                      name: "score",
                      label: "Score",
                      type: "number",
                      step: "0.5",
                      min: 0,
                      max: a.maxScore,
                      value: b.dataset.score,
                      required: true,
                    },
                    {
                      name: "feedback",
                      label: "Feedback (optional)",
                      type: "textarea",
                      value: b.dataset.fb,
                    },
                  ],
                  onSubmit: function (v) {
                    return api("/api/assignments/" + id + "/grade", {
                      method: "POST",
                      body: {
                        studentId: b.dataset.sid,
                        score: Number(v.score),
                        feedback: v.feedback,
                      },
                    }).then(function () {
                      toast("Graded", "success");
                      load();
                      setTimeout(function () {
                        showSubmissions(id);
                      }, 0);
                    });
                  },
                });
              };
            });
          },
        );
      }

      el.innerHTML =
        '<div class="toolbar"><p class="subtitle">' +
        (isStaff
          ? "Create work for students and grade what they hand in."
          : "Your homework and deadlines.") +
        '</p><div class="spacer"></div>' +
        (isStaff
          ? '<button class="btn btn-primary" data-act="add">+ New assignment</button>'
          : "") +
        '</div><div id="asg-list"></div>';
      bind(el, {
        add: function () {
          assignmentForm(null);
        },
        edit: function (b) {
          assignmentForm(find(b.dataset.id));
        },
        del: function (b) {
          return S.confirmBox(
            "Delete this assignment and all submissions?",
            "Delete",
          ).then(function (ok) {
            if (ok)
              return api("/api/assignments/" + b.dataset.id, {
                method: "DELETE",
              }).then(function () {
                toast("Deleted", "success");
                return load();
              });
          });
        },
        subs: function (b) {
          return showSubmissions(b.dataset.id);
        },
        submit: function (b) {
          var a = find(b.dataset.id);
          S.openForm({
            title: a.title,
            subtitle: a.subject + " · due " + fmtDay(a.dueDate),
            submitText: "Hand in",
            fields: [
              {
                name: "content",
                label: "Your answer",
                type: "textarea",
                value: a.mySubmission ? a.mySubmission.content : "",
                required: true,
              },
            ],
            onSubmit: function (v) {
              return api("/api/assignments/" + a.id + "/submit", {
                method: "POST",
                body: v,
              }).then(function (r) {
                toast(
                  r.late ? "Submitted (marked late)" : "Submitted",
                  r.late ? "info" : "success",
                );
                return load();
              });
            },
          });
        },
      });
      return (
        isStaff && user.role === "ADMIN"
          ? api("/api/subjects")
          : Promise.resolve([])
      ).then(function (s) {
        subjectNames = s.map(function (x) {
          return x.name;
        });
        return load();
      });
    },
  });

  // =====================================================================
  //  ANNOUNCEMENTS
  // =====================================================================
  function audienceLabel(a) {
    return a === "ALL" ? "Everyone" : a === "STUDENT" ? "Students" : "Teachers";
  }
  function roleLabel(r) {
    return r === "ADMIN" ? "Administrator" : r === "TEACHER" ? "Teacher" : "";
  }

  S.registerPage({
    id: "announcements",
    title: "Announcements",
    icon: "📣",
    group: "Main",
    roles: ALL,
    order: 5,
    render: function (el, ctx) {
      var user = ctx.user,
        isStaff = user.role !== "STUDENT",
        all = [];

      function card(a) {
        var mine = user.role === "ADMIN" || a.authorId === user.id;
        var who = esc(a.authorName || a.authorId || "—");
        var role = roleLabel(a.authorRole);
        return (
          '<div class="card post" style="margin-bottom:14px;' +
          (a.important
            ? "border-color:#ef4444;background:rgba(239,68,68,.07)"
            : "") +
          '">' +
          (a.important
            ? '<div style="margin-bottom:8px"><span class="badge badge-fail">🚨 IMPORTANT NOTICE</span></div>'
            : "") +
          '<div class="toolbar" style="margin-bottom:0"><h3>' +
          esc(a.title) +
          "</h3>" +
          '<span class="badge badge-muted">' +
          esc(audienceLabel(a.audience)) +
          '</span><div class="spacer"></div>' +
          (mine
            ? '<button class="btn btn-danger btn-sm" data-act="del" data-id="' +
              a.id +
              '">Delete</button>'
            : "") +
          "</div>" +
          '<p class="subtitle" style="margin-top:2px">By ' +
          who +
          (role ? " (" + role + ")" : "") +
          " · Published " +
          S.fmtTime(a.createdAt) +
          "</p>" +
          '<p style="white-space:pre-wrap">' +
          esc(a.body) +
          "</p></div>"
        );
      }
      function draw() {
        var onlyImp = el.querySelector("#ann-filter").value === "important";
        var shown = onlyImp
          ? all.filter(function (a) {
              return a.important;
            })
          : all;
        var imp = all.filter(function (a) {
          return a.important;
        }).length;
        el.querySelector("#ann-count").textContent =
          shown.length + " shown · " + imp + " important";
        el.querySelector("#ann-list").innerHTML = shown.length
          ? shown.map(card).join("")
          : '<div class="empty">No announcements yet.</div>';
      }
      function load() {
        return api("/api/notices").then(function (list) {
          all = list;
          draw();
        });
      }

      el.innerHTML =
        '<div class="toolbar"><select class="input" id="ann-filter" style="max-width:240px">' +
        '<option value="all">All announcements</option><option value="important">Important notices only</option></select>' +
        '<span class="subtitle" id="ann-count"></span><div class="spacer"></div>' +
        (isStaff
          ? '<button class="btn btn-primary" data-act="add">+ New announcement</button>'
          : "") +
        '</div><div id="ann-list"></div>';
      el.querySelector("#ann-filter").addEventListener("change", draw);

      bind(el, {
        add: function () {
          var fields = [
            { name: "title", label: "Title", required: true },
            {
              name: "body",
              label: "Description",
              type: "textarea",
              required: true,
            },
          ];
          if (user.role === "ADMIN")
            fields.push({
              name: "audience",
              label: "Send to",
              type: "select",
              options: [
                { value: "ALL", label: "Everyone" },
                { value: "STUDENT", label: "Students" },
                { value: "TEACHER", label: "Teachers" },
              ],
              value: "ALL",
            });
          fields.push({
            name: "important",
            label: "Important notice?",
            type: "select",
            options: [
              { value: "0", label: "No — normal announcement" },
              {
                value: "1",
                label: "Yes — important notice (shown first, in red)",
              },
            ],
            value: "0",
          });
          S.openForm({
            title: "New announcement",
            submitText: "Post",
            fields: fields,
            onSubmit: function (v) {
              v.important = v.important === "1";
              if (user.role === "TEACHER") v.audience = "STUDENT";
              return api("/api/notices", { method: "POST", body: v }).then(
                function () {
                  toast("Posted", "success");
                  return load();
                },
              );
            },
          });
        },
        del: function (b) {
          return S.confirmBox("Delete this announcement?", "Delete").then(
            function (ok) {
              if (ok)
                return api("/api/notices/" + b.dataset.id, {
                  method: "DELETE",
                }).then(function () {
                  toast("Deleted", "success");
                  return load();
                });
            },
          );
        },
      });
      return load();
    },
  });

  // =====================================================================
  //  STUDENT: MY PROFILE  (photo upload + contact + report mistakes)
  // =====================================================================
  var REPORT_FIELDS = [
    ["name", "Full name"],
    ["id", "Student ID"],
    ["dateOfBirth", "Date of birth"],
    ["email", "Email"],
    ["phone", "Phone"],
    ["address", "Address"],
    ["guardianName", "Guardian name"],
    ["guardianPhone", "Guardian phone"],
    ["subjects", "Enrolled subjects"],
    ["grades", "A grade or score"],
    ["other", "Something else"],
  ];
  var FIELD_LABEL = {};
  REPORT_FIELDS.forEach(function (f) {
    FIELD_LABEL[f[0]] = f[1];
  });
  var CONTACT_FIELDS = [
    ["email", "Email", "email"],
    ["phone", "Phone", "tel"],
    ["address", "Address", "text"],
    ["guardianName", "Guardian name", "text"],
    ["guardianPhone", "Guardian phone", "tel"],
  ];
  function reportBadge(st) {
    var cls =
      { PENDING: "c", RESOLVED: "pass", REJECTED: "fail" }[st] || "muted";
    return (
      '<span class="badge badge-' +
      cls +
      '">' +
      esc(st.charAt(0) + st.slice(1).toLowerCase()) +
      "</span>"
    );
  }

  function openReport(preset, p, subs, done) {
    var extras = {
      subjects: subs
        .map(function (s) {
          return s.subject;
        })
        .join(", "),
    };
    var m = S.openModal(
      '<h2>Report incorrect information</h2><p class="subtitle">An administrator will review it and correct your record.</p>' +
        '<div class="field"><label>What is wrong?</label><select class="input" id="rp-field">' +
        REPORT_FIELDS.map(function (f) {
          return (
            '<option value="' +
            f[0] +
            '"' +
            (f[0] === preset ? " selected" : "") +
            ">" +
            esc(f[1]) +
            "</option>"
          );
        }).join("") +
        "</select></div>" +
        '<div class="field"><label>What it says now</label><input class="input" id="rp-current" maxlength="200"></div>' +
        '<div class="field"><label>What it should say</label><input class="input" id="rp-proposed" maxlength="200"></div>' +
        '<div class="field"><label>Details (optional)</label><textarea class="input" id="rp-msg" rows="3" maxlength="500"></textarea></div>' +
        '<div class="modal-actions"><button class="btn btn-secondary" data-close>Cancel</button>' +
        '<button class="btn btn-primary" data-send>Send report</button></div>',
    );
    var sel = m.querySelector("#rp-field"),
      cur = m.querySelector("#rp-current");
    function fill() {
      var f = sel.value;
      cur.value = extras[f] !== undefined ? extras[f] : val(p[f]);
    }
    sel.addEventListener("change", fill);
    fill();
    m.querySelector("[data-close]").onclick = S.closeModal;
    m.querySelector("[data-send]").onclick = function () {
      api("/api/me/reports", {
        method: "POST",
        body: {
          field: sel.value,
          currentValue: cur.value,
          proposedValue: m.querySelector("#rp-proposed").value,
          message: m.querySelector("#rp-msg").value,
        },
      })
        .then(function () {
          S.closeModal();
          toast("Report sent. An admin will review it.", "success");
          if (done) return done();
        })
        .catch(fail);
    };
  }

  S.registerPage({
    id: "my-profile",
    title: "My Profile",
    icon: "👤",
    group: "Main",
    roles: ["STUDENT", "TEACHER"],
    order: 6,
    render: function (el, ctx) {
      var isTeacher = ctx && ctx.user && ctx.user.role === "TEACHER";
      var contactFields = isTeacher
        ? [
            ["dateOfBirth", "Date of birth", "date"],
            ["email", "Email", "email"],
            ["phone", "Phone", "tel"],
            ["address", "Address", "text"],
            ["guardianName", "Emergency contact name", "text"],
            ["guardianPhone", "Emergency contact phone", "tel"],
          ]
        : CONTACT_FIELDS;
      var profile = {},
        subs = [];

      function draw(reports) {
        ensurePhotoStyles();
        var photo = studentPhoto(profile);
        if (S.setTopbarPhoto) S.setTopbarPhoto(photo);
        var info = isTeacher
          ? [
              ["Teacher ID", "<strong>" + esc(profile.id) + "</strong>"],
              ["Full name", "<strong>" + esc(profile.name) + "</strong>"],
              [
                "Subject",
                profile.subject
                  ? "<strong>" + esc(profile.subject) + "</strong>"
                  : "—",
              ],
              [
                "Date of birth",
                profile.dateOfBirth ? esc(profile.dateOfBirth) : "—",
              ],
              ["Role", '<span class="badge badge-teacher">TEACHER</span>'],
            ]
          : [
              ["Student ID", "<strong>" + esc(profile.id) + "</strong>"],
              ["Full name", "<strong>" + esc(profile.name) + "</strong>"],
              [
                "Date of birth",
                profile.dateOfBirth ? esc(profile.dateOfBirth) : "—",
              ],
              ["Role", '<span class="badge badge-b">STUDENT</span>'],
              ["Enrolled subjects", String(subs.length)],
            ];
        info = info.map(function (r) {
          return "<tr><td>" + r[0] + "</td><td>" + r[1] + "</td></tr>";
        });

        var photoWidget =
          '<div class="ph-upload-wrap">' +
          '<div class="ph-upload-preview" id="pf-photo-preview">' +
          (photo
            ? '<img src="' + esc(photo) + '" alt="">'
            : esc(initialsOf(profile.name))) +
          "</div>" +
          "<div>" +
          '<label class="ph-upload-label" for="pf-photo-input">' +
          (photo ? "Change picture" : "Choose picture") +
          "</label>" +
          '<input class="ph-upload-input" id="pf-photo-input" type="file" accept="image/*">' +
          '<div class="ph-upload-hint">JPG or PNG, up to 10 MB (auto-resized)</div>' +
          (photo
            ? '<button type="button" class="ph-upload-btn" data-act="removePhoto">Remove</button>'
            : "") +
          "</div>" +
          "</div>";

        el.querySelector("#pr-body").innerHTML =
          '<div class="grid grid-2">' +
          '<div class="card"><h3>👤 My information</h3>' +
          photoWidget +
          '<p class="subtitle" style="margin-bottom:12px">Only the school can change these. If something is wrong, report it below.</p>' +
          table(["Detail", "Value"], info, "") +
          "</div>" +
          '<div class="card"><h3>✏ Contact details</h3>' +
          '<p class="subtitle" style="margin-bottom:12px">You can update these yourself.</p>' +
          contactFields.map(function (f) {
            return (
              '<div class="field"><label>' +
              f[1] +
              '</label><input class="input" id="pf-' +
              f[0] +
              '" type="' +
              f[2] +
              '" maxlength="200" value="' +
              esc(val(profile[f[0]])) +
              '"></div>'
            );
          }).join("") +
          '<button class="btn btn-primary" data-act="save">Save changes</button></div></div>' +
          '<div class="card" style="margin-top:16px"><div class="toolbar" style="margin-bottom:12px">' +
          '<div><h3>⚠ Report incorrect information</h3><p class="subtitle">' +
          (isTeacher
            ? "Wrong name, ID or subject? Tell an administrator."
            : "Wrong name, date of birth, subject or grade? Tell the school.") +
          '</p></div>' +
          '<div class="spacer"></div><button class="btn btn-secondary" data-act="report">Report a mistake</button></div>' +
          table(
            ["Sent", "About", "Should say", "Status", "Admin note"],
            reports.map(function (r) {
              return (
                "<tr><td>" +
                S.fmtTime(r.createdAt) +
                "</td><td>" +
                esc(FIELD_LABEL[r.field] || r.field) +
                "</td><td>" +
                esc(r.proposedValue || r.message || "—") +
                "</td><td>" +
                reportBadge(r.status) +
                "</td><td>" +
                esc(r.adminNote || "—") +
                "</td></tr>"
              );
            }),
            "You have not sent any reports.",
          ) +
          "</div>";

        var photoInput = el.querySelector("#pf-photo-input");
        if (photoInput) {
          photoInput.addEventListener("change", function (e) {
            var f = e.target.files[0];
            if (!f) return;
            readImageFile(f)
              .then(function (dataUrl) {
                return api("/api/me/photo", {
                  method: "POST",
                  body: { photo: dataUrl },
                });
              })
              .then(function () {
                toast("Picture updated", "success");
                return load();
              })
              .catch(fail);
          });
        }
      }
      function load() {
        return Promise.all([
          api("/api/me/profile"),
          isTeacher ? Promise.resolve([]) : api("/api/me/subjects"),
          api("/api/me/reports"),
        ]).then(function (res) {
          profile = res[0];
          subs = res[1];
          draw(res[2]);
        });
      }

      el.innerHTML = '<div id="pr-body"></div>';
      bind(el, {
        save: function () {
          var body = {};
          contactFields.forEach(function (f) {
            body[f[0]] = el.querySelector("#pf-" + f[0]).value;
          });
          return api("/api/me/profile", { method: "PUT", body: body }).then(
            function () {
              toast("Profile updated", "success");
              return load();
            },
          );
        },
        report: function () {
          openReport(null, profile, subs, load);
        },
        removePhoto: function () {
          return S.confirmBox("Remove your profile picture?", "Remove").then(
            function (ok) {
              if (ok)
                return api("/api/me/photo", {
                  method: "POST",
                  body: { photo: null },
                }).then(function () {
                  toast("Picture removed", "success");
                  return load();
                });
            },
          );
        },
      });
      return load();
    },
  });

  // =====================================================================
  //  STUDENT: MY SUBJECTS
  // =====================================================================
  S.registerPage({
    id: "my-subjects",
    title: "My Subjects",
    icon: "📖",
    group: "Main",
    roles: ["STUDENT"],
    order: 7,
    render: function (el) {
      var profile = {},
        rows = [];
      el.innerHTML = '<div id="sj-body"></div>';
      bind(el, {
        report: function () {
          openReport("subjects", profile, rows);
        },
      });
      return Promise.all([
        api("/api/me/subjects"),
        api("/api/me/profile"),
      ]).then(function (res) {
        rows = res[0];
        profile = res[1];
        var credits = rows.reduce(function (a, r) {
          return a + Number(r.credits || 0);
        }, 0);
        el.querySelector("#sj-body").innerHTML =
          '<div class="toolbar"><div class="spacer"></div>' +
          '<button class="btn btn-secondary" data-act="report">⚠ Report a mistake in this list</button></div>' +
          '<div class="grid grid-3" style="margin-bottom:16px">' +
          S.statCard("Subjects", rows.length, "enrolled") +
          S.statCard("Total credits", num(credits, 1), "all subjects") +
          "</div>" +
          '<div class="card"><h3 style="margin-bottom:12px">📖 My subjects</h3>' +
          table(
            ["Subject", "Teacher", "Credits", "Score", "Letter"],
            rows.map(function (r) {
              return (
                "<tr><td><strong>" +
                esc(r.subject) +
                "</strong></td><td>" +
                (r.teachers && r.teachers.length
                  ? esc(r.teachers.join(", "))
                  : "—") +
                "</td><td>" +
                num(r.credits, 1) +
                "</td><td>" +
                (r.score === null ? "—" : num(r.score, 1)) +
                "</td><td>" +
                (r.letter
                  ? '<span class="badge badge-' +
                    esc(String(r.letter).toLowerCase()) +
                    '">' +
                    esc(r.letter) +
                    "</span>"
                  : "—") +
                "</td></tr>"
              );
            }),
            "You are not enrolled in any subject yet. Ask the school office.",
          ) +
          "</div>";
      });
    },
  });

  // =====================================================================
  //  ADMIN: STUDENT RECORDS  (correct records · photos · enrolments · reports)
  // =====================================================================
  var APPLY_FIELDS = [
    "name",
    "dateOfBirth",
    "email",
    "phone",
    "address",
    "guardianName",
    "guardianPhone",
  ];

  S.registerPage({
    id: "records",
    title: "Student Records",
    icon: "🗂",
    group: "People",
    roles: ["ADMIN"],
    order: 70,
    render: function (el) {
      var data = { students: [], subjects: [], reports: [] };

      function findStudent(id) {
        return data.students.filter(function (s) {
          return s.id === id;
        })[0];
      }
      function findReport(id) {
        return data.reports.filter(function (r) {
          return String(r.id) === String(id);
        })[0];
      }
      function nameOf(id) {
        var s = findStudent(id);
        return s ? s.name : id;
      }

      function drawReports() {
        var pending = data.reports.filter(function (r) {
          return r.status === "PENDING";
        });
        var history = data.reports
          .filter(function (r) {
            return r.status !== "PENDING";
          })
          .slice(0, 10);
        el.querySelector("#rec-count").textContent =
          pending.length + " waiting for review";
        el.querySelector("#rec-reports").innerHTML =
          table(
            ["Student", "About", "Now → Should be", "Details", ""],
            pending.map(function (r) {
              return (
                "<tr><td><strong>" +
                esc(r.studentName || r.studentId) +
                '</strong><br><span class="subtitle">' +
                esc(r.studentId) +
                " · " +
                S.fmtTime(r.createdAt) +
                "</span></td><td>" +
                esc(FIELD_LABEL[r.field] || r.field) +
                "</td><td>" +
                esc(r.currentValue || "—") +
                " → <strong>" +
                esc(r.proposedValue || "—") +
                "</strong></td><td>" +
                esc(r.message || "") +
                "</td><td>" +
                (APPLY_FIELDS.indexOf(r.field) >= 0 && r.proposedValue
                  ? '<button class="btn btn-primary btn-sm" data-act="apply" data-id="' +
                    r.id +
                    '">Apply &amp; resolve</button> '
                  : "") +
                '<button class="btn btn-secondary btn-sm" data-act="open" data-sid="' +
                esc(r.studentId) +
                '">Open record</button> ' +
                '<button class="btn btn-secondary btn-sm" data-act="resolve" data-id="' +
                r.id +
                '">Resolve</button> ' +
                '<button class="btn btn-danger btn-sm" data-act="reject" data-id="' +
                r.id +
                '">Reject</button>' +
                "</td></tr>"
              );
            }),
            "No reports waiting. 🎉",
          ) +
          (history.length
            ? '<p class="subtitle" style="margin:16px 0 8px">Recently closed</p>' +
              table(
                ["Student", "About", "Status", "Note"],
                history.map(function (r) {
                  return (
                    "<tr><td>" +
                    esc(r.studentName || r.studentId) +
                    "</td><td>" +
                    esc(FIELD_LABEL[r.field] || r.field) +
                    "</td><td>" +
                    reportBadge(r.status) +
                    "</td><td>" +
                    esc(r.adminNote || "") +
                    "</td></tr>"
                  );
                }),
                "",
              )
            : "");
      }

      function drawStudents() {
        ensurePhotoStyles();
        var q = el.querySelector("#rec-search").value.toLowerCase().trim();
        var list = data.students.filter(function (s) {
          return (
            !q ||
            s.id.toLowerCase().indexOf(q) >= 0 ||
            s.name.toLowerCase().indexOf(q) >= 0
          );
        });
        el.querySelector("#rec-students").innerHTML = table(
          ["Photo", "ID", "Name", "Email", "Phone", "Subjects", ""],
          list.map(function (s) {
            var photo = studentPhoto(s);
            var thumb =
              '<button class="ph-thumb-btn" data-act="photo" data-sid="' +
              esc(s.id) +
              '" title="Change photo">' +
              (photo
                ? '<img src="' + esc(photo) + '" alt="">'
                : esc(initialsOf(s.name))) +
              "</button>";
            return (
              "<tr><td>" +
              thumb +
              "</td><td><code>" +
              esc(s.id) +
              "</code></td><td>" +
              esc(s.name) +
              "</td><td>" +
              esc(s.email || "—") +
              "</td><td>" +
              esc(s.phone || "—") +
              "</td><td>" +
              (s.subjects || []).length +
              "</td><td>" +
              '<button class="btn btn-secondary btn-sm" data-act="edit" data-sid="' +
              esc(s.id) +
              '">Correct record</button> ' +
              '<button class="btn btn-secondary btn-sm" data-act="subs" data-sid="' +
              esc(s.id) +
              '">Subjects</button>' +
              "</td></tr>"
            );
          }),
          "No students found.",
        );
      }

      function load() {
        return api("/api/records").then(function (d) {
          data = d;
          drawReports();
          drawStudents();
        });
      }

      function editStudent(s) {
        S.openForm({
          title: "Correct student record",
          subtitle: s.id,
          fields: [
            { name: "name", label: "Full name", value: s.name, required: true },
            {
              name: "dateOfBirth",
              label: "Date of birth",
              type: "date",
              value: val(s.dateOfBirth),
            },
            { name: "email", label: "Email", value: val(s.email) },
            { name: "phone", label: "Phone", value: val(s.phone) },
            { name: "address", label: "Address", value: val(s.address) },
            {
              name: "guardianName",
              label: "Guardian name",
              value: val(s.guardianName),
            },
            {
              name: "guardianPhone",
              label: "Guardian phone",
              value: val(s.guardianPhone),
            },
          ],
          onSubmit: function (v) {
            return api("/api/records/" + encodeURIComponent(s.id), {
              method: "PUT",
              body: v,
            }).then(function () {
              toast("Record updated", "success");
              return load();
            });
          },
        });
      }

      function editSubjects(s) {
        var m = S.openModal(
          '<h2>Enrolled subjects</h2><p class="subtitle">' +
            esc(s.name) +
            " · " +
            esc(s.id) +
            "</p>" +
            (data.subjects.length
              ? data.subjects
                  .map(function (name) {
                    return (
                      '<label style="display:flex;gap:8px;align-items:center;margin-bottom:8px"><input type="checkbox" class="sb-chk" value="' +
                      esc(name) +
                      '"' +
                      ((s.subjects || []).indexOf(name) >= 0
                        ? " checked"
                        : "") +
                      "> " +
                      esc(name) +
                      "</label>"
                    );
                  })
                  .join("")
              : '<div class="empty">No subjects exist yet. Add them on the Subjects page.</div>') +
            '<div class="modal-actions"><button class="btn btn-secondary" data-close>Cancel</button>' +
            '<button class="btn btn-primary" data-save>Save subjects</button></div>',
        );
        m.querySelector("[data-close]").onclick = S.closeModal;
        m.querySelector("[data-save]").onclick = function () {
          var chosen = Array.prototype.filter
            .call(m.querySelectorAll(".sb-chk"), function (c) {
              return c.checked;
            })
            .map(function (c) {
              return c.value;
            });
          api("/api/records/" + encodeURIComponent(s.id) + "/subjects", {
            method: "PUT",
            body: { subjects: chosen.join("\n") },
          })
            .then(function () {
              S.closeModal();
              toast("Subjects saved", "success");
              return load();
            })
            .catch(fail);
        };
      }

      function photoModal(s) {
        ensurePhotoStyles();
        var current = studentPhoto(s);
        var m = S.openModal(
          "<h2>Photo for " +
            esc(s.name) +
            "</h2>" +
            '<p class="subtitle">' +
            esc(s.id) +
            "</p>" +
            '<div class="ph-upload-wrap">' +
            '<div class="ph-upload-preview" id="up-preview">' +
            (current
              ? '<img src="' + esc(current) + '" alt="">'
              : esc(initialsOf(s.name))) +
            "</div>" +
            "<div>" +
            '<label class="ph-upload-label" for="up-file">Choose picture</label>' +
            '<input class="ph-upload-input" id="up-file" type="file" accept="image/*">' +
            '<div class="ph-upload-hint">JPG or PNG, up to 10 MB (auto-resized)</div>' +
            (current
              ? '<button type="button" class="ph-upload-btn" data-act="remove">Remove</button>'
              : "") +
            "</div>" +
            "</div>" +
            '<div class="modal-actions">' +
            '<button class="btn btn-secondary" data-close>Cancel</button>' +
            '<button class="btn btn-primary" data-save>Save photo</button>' +
            "</div>",
        );
        var pending = undefined; // undefined = no change, null = remove, string = new
        m.querySelector("[data-close]").onclick = S.closeModal;
        m.querySelector("#up-file").addEventListener("change", function (e) {
          var f = e.target.files[0];
          if (!f) return;
          readImageFile(f)
            .then(function (dataUrl) {
              pending = dataUrl;
              m.querySelector("#up-preview").innerHTML =
                '<img src="' + esc(dataUrl) + '" alt="">';
            })
            .catch(fail);
        });
        var rm = m.querySelector('[data-act="remove"]');
        if (rm) {
          rm.onclick = function () {
            pending = null;
            m.querySelector("#up-preview").innerHTML = esc(initialsOf(s.name));
          };
        }
        m.querySelector("[data-save]").onclick = function () {
          if (pending === undefined) {
            toast("Nothing to save", "info");
            return;
          }
          api("/api/records/" + encodeURIComponent(s.id) + "/photo", {
            method: "POST",
            body: { photo: pending },
          })
            .then(function () {
              S.closeModal();
              toast(
                pending === null ? "Photo removed" : "Photo updated",
                "success",
              );
              return load();
            })
            .catch(fail);
        };
      }

      function closeReport(r, status) {
        S.openForm({
          title: (status === "RESOLVED" ? "Resolve" : "Reject") + " report",
          subtitle:
            nameOf(r.studentId) + " · " + (FIELD_LABEL[r.field] || r.field),
          submitText: status === "RESOLVED" ? "Mark resolved" : "Reject",
          fields: [
            {
              name: "note",
              label: "Note to the student (optional)",
              type: "textarea",
              value: "",
            },
          ],
          onSubmit: function (v) {
            return api("/api/records/reports/" + r.id + "/resolve", {
              method: "POST",
              body: { status: status, note: v.note, apply: false },
            }).then(function () {
              toast("Saved", "success");
              return load();
            });
          },
        });
      }

      el.innerHTML =
        '<div class="card" style="margin-bottom:16px"><h3>⚠ Reports from students</h3>' +
        '<p class="subtitle" id="rec-count" style="margin-bottom:12px"></p><div id="rec-reports"></div></div>' +
        '<div class="card"><h3>🗂 Student records</h3><div class="toolbar" style="margin:12px 0">' +
        '<input class="input" id="rec-search" placeholder="Search by ID or name…" style="max-width:320px"></div>' +
        '<div id="rec-students"></div></div>';
      el.querySelector("#rec-search").addEventListener("input", drawStudents);

      bind(el, {
        edit: function (b) {
          var s = findStudent(b.dataset.sid);
          if (s) editStudent(s);
        },
        open: function (b) {
          var s = findStudent(b.dataset.sid);
          if (s) editStudent(s);
        },
        subs: function (b) {
          var s = findStudent(b.dataset.sid);
          if (s) editSubjects(s);
        },
        photo: function (b) {
          var s = findStudent(b.dataset.sid);
          if (s) photoModal(s);
        },
        apply: function (b) {
          var r = findReport(b.dataset.id);
          if (!r) return;
          return S.confirmBox(
            "Change " +
              (FIELD_LABEL[r.field] || r.field) +
              " of " +
              nameOf(r.studentId) +
              ' to "' +
              r.proposedValue +
              '"?',
            "Apply",
          ).then(function (ok) {
            if (ok)
              return api("/api/records/reports/" + r.id + "/resolve", {
                method: "POST",
                body: { status: "RESOLVED", apply: true },
              }).then(function () {
                toast("Change applied", "success");
                return load();
              });
          });
        },
        resolve: function (b) {
          var r = findReport(b.dataset.id);
          if (r) closeReport(r, "RESOLVED");
        },
        reject: function (b) {
          var r = findReport(b.dataset.id);
          if (r) closeReport(r, "REJECTED");
        },
      });
      return load();
    },
  });

  // =====================================================================
  //  DASHBOARD WIDGETS
  // =====================================================================
  S.registerDashboardWidget({
    order: 10,
    render: function () {
      return api("/api/notices")
        .then(function (list) {
          return list.slice(0, 3);
        })
        .catch(function () {
          return api("/api/announcements?limit=3");
        })
        .then(function (list) {
          return (
            '<h3 style="margin-bottom:12px">Latest announcements</h3>' +
            (list.length
              ? list
                  .map(function (a) {
                    return (
                      '<div class="post card" style="margin-bottom:10px;padding:12px 16px">' +
                      (a.important
                        ? '<span class="badge badge-fail">Important</span> '
                        : "") +
                      "<strong>" +
                      esc(a.title) +
                      '</strong><p class="subtitle" style="margin-top:2px">' +
                      esc(a.authorName || "") +
                      " · " +
                      S.fmtTime(a.createdAt) +
                      '</p><p style="margin-top:6px">' +
                      esc(
                        a.body.length > 140
                          ? a.body.slice(0, 140) + "…"
                          : a.body,
                      ) +
                      "</p></div>"
                    );
                  })
                  .join("")
              : '<div class="empty">Nothing yet.</div>')
          );
        });
    },
  });
  S.registerDashboardWidget({
    order: 20,
    render: function (user) {
      if (user.role !== "STUDENT") return "";
      return api("/api/me/subjects").then(function (rows) {
        return (
          '<h3 style="margin-bottom:12px">My subjects &amp; grades</h3>' +
          table(
            ["Subject", "Credits", "Teacher", "Average", "Grade"],
            rows.map(function (row) {
              return (
                "<tr><td>" +
                esc(row.subject) +
                "</td><td>" +
                num(row.credits, 1) +
                "</td><td>" +
                esc((row.teachers || []).join(", ") || "—") +
                "</td><td>" +
                (row.score === null ? "—" : num(row.score)) +
                "</td><td>" +
                esc(row.letter || "—") +
                "</td></tr>"
              );
            }),
            "No subjects or grades have been added yet.",
          )
        );
      });
    },
  });
  S.registerDashboardWidget({
    order: 30,
    render: function (user) {
      if (user.role !== "STUDENT") return "";
      return api("/api/assignments").then(function (list) {
        var todo = list
          .filter(function (a) {
            return !a.mySubmission;
          })
          .slice(0, 5);
        return (
          '<h3 style="margin-bottom:12px">Assignments to do</h3>' +
          table(
            ["Title", "Subject", "Due"],
            todo.map(function (a) {
              return (
                "<tr><td>" +
                esc(a.title) +
                (a.overdue
                  ? ' <span class="badge badge-fail">overdue</span>'
                  : "") +
                "</td><td>" +
                esc(a.subject) +
                "</td><td>" +
                fmtDay(a.dueDate) +
                "</td></tr>"
              );
            }),
            "All caught up 🎉",
          )
        );
      });
    },
  });

  // =====================================================================
  //  ATTENDANCE - STAFF VIEW (photo-matched redesign + CLASS FILTER + PHOTOS)
  // =====================================================================
  function ensureAttStyles() {
    if (document.getElementById("att-styles")) return;
    var style = document.createElement("style");
    style.id = "att-styles";
    style.textContent =
      ".att-intro{font-size:13px;color:var(--text-dim);margin-bottom:14px}" +
      ".att-toolbar{display:flex;gap:10px;align-items:center;margin-bottom:16px;flex-wrap:wrap}" +
      ".att-search{flex:0 1 240px;padding:10px 14px;border:1px solid var(--border);border-radius:10px;font-size:13.5px;background:var(--bg-2);color:var(--text);outline:none;transition:border-color .16s,box-shadow .16s}" +
      ".att-search::placeholder{color:var(--muted)}" +
      ".att-search:focus,.att-select:focus,.att-date:focus{border-color:var(--primary);box-shadow:0 0 0 3px var(--primary-ring)}" +
      ".att-select,.att-date{padding:10px 14px;border:1px solid var(--border);border-radius:10px;font-size:13.5px;background:var(--bg-2);color:var(--text);outline:none;cursor:pointer;transition:border-color .16s,box-shadow .16s}" +
      ".att-btn{padding:10px 16px;border:1px solid var(--border);border-radius:10px;background:var(--bg-elev);cursor:pointer;font-size:13px;font-weight:600;color:var(--text);transition:background .15s,border-color .15s,transform .12s}" +
      ".att-btn:hover{background:var(--card-hover);border-color:var(--border-2);transform:translateY(-1px)}" +
      ".att-card{background:var(--card);border-radius:16px;border:1px solid var(--border);overflow:hidden;box-shadow:inset 0 1px 0 var(--specular),var(--shadow-sm)}" +
      ".att-summary{padding:18px 24px;border-bottom:1px solid var(--border);background:var(--bg-2)}" +
      ".att-summary-text{font-size:13.5px;color:var(--text-dim);margin-bottom:10px}" +
      ".att-summary-text strong{font-size:16px;color:var(--text);font-weight:800;font-variant-numeric:tabular-nums}" +
      ".att-progress{height:6px;background:var(--border);border-radius:999px;overflow:hidden}" +
      ".att-progress-fill{height:100%;background:linear-gradient(90deg,var(--primary),var(--success));border-radius:999px;transition:width .3s ease}" +
      ".att-head-row{display:grid;grid-template-columns:2fr 1fr 1.5fr;gap:20px;padding:12px 24px;border-bottom:1px solid var(--border);background:var(--bg-2);font-size:11px;color:var(--text-dim);text-transform:uppercase;letter-spacing:.06em;font-weight:600}" +
      ".att-row{display:grid;grid-template-columns:2fr 1fr 1.5fr;gap:20px;align-items:center;padding:13px 24px;border-bottom:1px solid var(--border);transition:background .14s}" +
      ".att-row:hover{background:var(--row-hover)}" +
      ".att-row:last-child{border-bottom:none}" +
      ".att-col-student{display:flex;align-items:center;gap:12px;min-width:0}" +
      ".att-avatar{width:38px;height:38px;border-radius:50%;background:linear-gradient(135deg,var(--primary),var(--primary-2));color:#fff;font-weight:700;font-size:12px;display:flex;align-items:center;justify-content:center;flex-shrink:0;overflow:hidden;border:1.5px solid var(--border-2)}" +
      ".att-avatar img{width:100%;height:100%;object-fit:cover;border-radius:50%;display:block}" +
      ".att-info{min-width:0}" +
      ".att-name{font-weight:600;color:var(--text);font-size:13.5px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}" +
      ".att-sub{font-size:12px;color:var(--muted);margin-top:2px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}" +
      ".att-col-class{font-size:13px;color:var(--text-dim);font-weight:500}" +
      ".att-col-status{display:flex;justify-content:flex-start;align-items:center;gap:8px;flex-wrap:wrap}" +
      ".att-seg{display:inline-flex;border:1px solid var(--border);border-radius:10px;overflow:hidden;background:var(--bg-2)}" +
      ".att-seg-btn{padding:6px 12px;border:none;background:transparent;cursor:pointer;font-size:12.5px;font-weight:600;color:var(--text-dim);border-right:1px solid var(--border);transition:background .14s,color .14s}" +
      ".att-seg-btn:last-child{border-right:none}" +
      ".att-seg-btn:hover{background:var(--card-hover);color:var(--text)}" +
      ".att-seg-btn.active{color:#fff}" +
      ".att-seg-btn.active.att-seg-present{background:linear-gradient(135deg,#10b981,#059669)}" +
      ".att-seg-btn.active.att-seg-late{background:linear-gradient(135deg,#f59e0b,#d97706)}" +
      ".att-seg-btn.active.att-seg-absent{background:linear-gradient(135deg,#ef4444,#dc2626)}" +
      ".att-seg-btn.active.att-seg-excused{background:linear-gradient(135deg,#38bdf8,#2563eb)}" +
      ".att-note-btn{background:none;border:none;cursor:pointer;font-size:14px;padding:4px 6px;border-radius:8px;opacity:.45;transition:opacity .15s,background .15s}" +
      ".att-note-btn:hover,.att-note-btn.has-note{opacity:1;background:var(--primary-soft)}" +
      "@media(max-width:860px){.att-head-row{display:none}.att-row{grid-template-columns:1fr;gap:10px;padding:14px 16px}}";
    document.head.appendChild(style);
  }

  function renderStaff(el, user) {
    var isTeacher = user.role === "TEACHER";
    return Promise.all([
      isTeacher
        ? Promise.resolve([{ name: user.subject }])
        : api("/api/subjects"),
      api("/api/classes").catch(function () {
        return [];
      }),
    ]).then(function (res) {
      var subjects = res[0];
      var classes = res[1] || [];
      if (!subjects.length) {
        el.innerHTML =
          '<div class="empty">Add a subject first (Subjects page, or add a teacher with a subject).</div>';
        return;
      }

      ensureAttStyles();
      ensurePhotoStyles();

      var state = {
        subject: isTeacher ? user.subject : subjects[0].name,
        date: S.todayStr(),
        allRows: [],
        rows: [],
        statuses: {},
        notes: {},
        search: "",
        classFilter: "",
      };

      el.innerHTML =
        '<div class="att-intro">Mark today\'s roll call. The rate updates as you go. Pick a class to only see its students.</div>' +
        '<div class="att-toolbar">' +
        '<input class="att-search" id="att-search" placeholder="Search name or ID">' +
        (isTeacher
          ? ""
          : '<select class="att-select" id="att-subject">' +
            subjects
              .map(function (s) {
                return "<option>" + esc(s.name) + "</option>";
              })
              .join("") +
            "</select>") +
        '<select class="att-select" id="att-class"><option value="">All classes</option>' +
        classes
          .map(function (c) {
            return (
              '<option value="' +
              esc(c.name) +
              '">' +
              esc(c.name) +
              " (" +
              c.studentCount +
              ")</option>"
            );
          })
          .join("") +
        "</select>" +
        '<input type="date" class="att-date" id="att-date" value="' +
        S.todayStr() +
        '">' +
        '<button class="att-btn" data-act="allpresent">Mark all present</button>' +
        "</div>" +
        '<div class="att-card">' +
        '<div class="att-summary" id="att-summary"></div>' +
        '<div class="att-table" id="att-table"></div>' +
        "</div>";

      function subj() {
        return state.subject;
      }
      function date() {
        return state.date;
      }
      function classOf(r) {
        return r.class || r.className || r.grade || "";
      }
      function applyFilters() {
        var q = (state.search || "").toLowerCase().trim();
        var cf = state.classFilter;
        state.rows = state.allRows.filter(function (r) {
          if (cf && classOf(r) !== cf) return false;
          if (q) {
            var n = (r.name || "").toLowerCase().indexOf(q) >= 0;
            var i = (r.studentId || "").toLowerCase().indexOf(q) >= 0;
            if (!n && !i) return false;
          }
          return true;
        });
      }

      function segBtn(sid, st, label, active) {
        return (
          '<button class="att-seg-btn att-seg-' +
          st.toLowerCase() +
          (active ? " active" : "") +
          '" data-sid="' +
          esc(sid) +
          '" data-status="' +
          st +
          '">' +
          label +
          "</button>"
        );
      }

      function draw() {
        applyFilters();

        var present = 0,
          late = 0,
          absent = 0,
          excused = 0;
        state.rows.forEach(function (r) {
          var s = state.statuses[r.studentId];
          if (s === "PRESENT") present++;
          else if (s === "LATE") late++;
          else if (s === "ABSENT") absent++;
          else if (s === "EXCUSED") excused++;
        });
        var total = present + late + absent;
        var attending = present + late;
        var rate = total > 0 ? Math.round((attending / total) * 100) : null;

        var summaryEl = el.querySelector("#att-summary");
        var summaryText;
        if (rate === null) {
          summaryText = "No attendance marked yet.";
        } else {
          summaryText =
            "<strong>" +
            rate +
            "%</strong> attending. " +
            present +
            " present, " +
            late +
            " late, " +
            absent +
            " absent." +
            (excused ? " " + excused + " excused." : "");
        }
        summaryEl.innerHTML =
          '<div class="att-summary-text">' +
          summaryText +
          "</div>" +
          '<div class="att-progress"><div class="att-progress-fill" style="width:' +
          (rate || 0) +
          '%"></div></div>';

        var tableEl = el.querySelector("#att-table");
        if (!state.rows.length) {
          tableEl.innerHTML =
            '<div style="padding:24px;text-align:center;color:#94a3b8">' +
            (state.allRows.length
              ? state.classFilter
                ? "No students in " + esc(state.classFilter) + "."
                : "No matching students."
              : "No students registered yet.") +
            "</div>";
          return;
        }

        var html =
          '<div class="att-head-row">' +
          "<div>Student</div><div>Class</div><div>Status</div>" +
          "</div>";

        html += state.rows
          .map(function (r) {
            var s = state.statuses[r.studentId] || "";
            var classVal = r.class || r.className || r.grade || subj();
            var note = state.notes[r.studentId] || "";
            var avatar = avatarHtml(studentPhoto(r), r.name, "att-avatar");
            return (
              '<div class="att-row" data-sid="' +
              esc(r.studentId) +
              '">' +
              '<div class="att-col-student">' +
              avatar +
              '<div class="att-info">' +
              '<div class="att-name">' +
              esc(r.name || "—") +
              "</div>" +
              '<div class="att-sub">' +
              esc(r.studentId) +
              ", class " +
              esc(classVal) +
              (note ? " · 📝" : "") +
              "</div>" +
              "</div>" +
              "</div>" +
              '<div class="att-col-class">' +
              esc(classVal) +
              "</div>" +
              '<div class="att-col-status">' +
              '<div class="att-seg">' +
              segBtn(r.studentId, "PRESENT", "Present", s === "PRESENT") +
              segBtn(r.studentId, "LATE", "Late", s === "LATE") +
              segBtn(r.studentId, "ABSENT", "Absent", s === "ABSENT") +
              segBtn(r.studentId, "EXCUSED", "Excused", s === "EXCUSED") +
              "</div>" +
              '<button class="att-note-btn' +
              (note ? " has-note" : "") +
              '" data-note-sid="' +
              esc(r.studentId) +
              '" title="Add / edit note">📝</button>' +
              "</div>" +
              "</div>"
            );
          })
          .join("");

        tableEl.innerHTML = html;

        tableEl.querySelectorAll(".att-seg-btn").forEach(function (btn) {
          btn.addEventListener("click", function () {
            var sid = btn.dataset.sid;
            var st = btn.dataset.status;
            state.statuses[sid] = state.statuses[sid] === st ? "" : st;
            draw();
            scheduleSave();
          });
        });

        tableEl.querySelectorAll(".att-note-btn").forEach(function (btn) {
          btn.addEventListener("click", function () {
            var sid = btn.dataset.noteSid;
            var row = state.allRows.filter(function (x) {
              return x.studentId === sid;
            })[0];
            S.openForm({
              title: "Note for " + ((row && row.name) || sid),
              submitText: "Save note",
              fields: [
                {
                  name: "note",
                  label: "Note (optional)",
                  type: "textarea",
                  value: state.notes[sid] || "",
                },
              ],
              onSubmit: function (v) {
                state.notes[sid] = v.note || "";
                draw();
                scheduleSave();
                return Promise.resolve();
              },
            });
          });
        });
      }

      var saveTimer = null;
      function scheduleSave() {
        if (saveTimer) clearTimeout(saveTimer);
        saveTimer = setTimeout(doSave, 500);
      }
      function doSave() {
        if (saveTimer) {
          clearTimeout(saveTimer);
          saveTimer = null;
        }
        var records = state.allRows.map(function (r) {
          return {
            studentId: r.studentId,
            status: state.statuses[r.studentId] || "",
            note: state.notes[r.studentId] || "",
          };
        });
        if (!records.length) return Promise.resolve();
        return api("/api/attendance", {
          method: "POST",
          body: { subject: subj(), date: date(), records: records },
        }).catch(function (e) {
          toast((e && e.message) || "Save failed", "error");
        });
      }

      function load() {
        var tableEl = el.querySelector("#att-table");
        if (!date()) {
          tableEl.innerHTML = '<div class="empty">Pick a date.</div>';
          return Promise.resolve();
        }
        tableEl.innerHTML =
          '<div style="padding:24px;text-align:center;color:#94a3b8">Loading…</div>';
        return api(
          "/api/attendance?subject=" +
            encodeURIComponent(subj()) +
            "&date=" +
            encodeURIComponent(date()),
        )
          .then(function (rows) {
            state.allRows = rows || [];
            state.statuses = {};
            state.notes = {};
            state.allRows.forEach(function (r) {
              state.statuses[r.studentId] = r.status || "";
              state.notes[r.studentId] = r.note || "";
            });
            draw();
          })
          .catch(fail);
      }

      el.querySelector("#att-search").addEventListener("input", function (e) {
        state.search = e.target.value;
        draw();
      });
      el.querySelector("#att-date").addEventListener("change", function (e) {
        state.date = e.target.value;
        load();
      });
      var subjSel = el.querySelector("#att-subject");
      if (subjSel)
        subjSel.addEventListener("change", function (e) {
          state.subject = e.target.value;
          load();
        });
      el.querySelector("#att-class").addEventListener("change", function (e) {
        state.classFilter = e.target.value;
        draw();
      });

      bind(el, {
        allpresent: function () {
          state.rows.forEach(function (r) {
            state.statuses[r.studentId] = "PRESENT";
          });
          draw();
          doSave();
        },
      });

      return load();
    });
  }

  /* =====================================================================
   classes.js  -  create any class (7A, 7B, ... 12A ... or any name)

     • Page "Classes"  (admin: create / delete / choose the students of a class;
                        teacher: see the classes and their student lists)
     • Student dashboard shows "My class"

   Load order in index.html:
       <script src="app.js"></script>
       <script src="classes.js"></script>
       <script src="features.js"></script>
       <script src="grades.js"></script>

   Talks to the routes in ProfileApi.java:  /api/classes ...
   ===================================================================== */
  (function () {
    "use strict";
    var S = window.SMS;
    if (!S) {
      console.error("classes.js: app.js did not load");
      return;
    }
    var esc = S.esc,
      table = S.table,
      bind = S.bind,
      toast = S.toast;
    var origApi = S.api;
    var attClass = "";

    function fail(e) {
      toast((e && e.message) || "Something went wrong", "error");
    }

    function addClassFilter(el, ctx) {
      if (!ctx || !ctx.user || ctx.user.role === "STUDENT") return;
      var dateEl = el.querySelector("#att-date");
      if (!dateEl || el.querySelector("#att-class")) return;
      return origApi("/api/classes")
        .then(function (list) {
          if (!list.length) return;
          var sel = document.createElement("select");
          sel.id = "att-class";
          sel.className =
            dateEl.className === "att-date" ? "att-select" : "input";
          sel.style.maxWidth = "170px";
          sel.innerHTML =
            '<option value="">All classes</option>' +
            list
              .map(function (c) {
                return (
                  '<option value="' +
                  esc(c.name) +
                  '">' +
                  esc(c.name) +
                  " (" +
                  c.studentCount +
                  ")</option>"
                );
              })
              .join("");
          sel.addEventListener("change", function () {
            attClass = sel.value;
            dateEl.dispatchEvent(new Event("change"));
          });
          dateEl.parentNode.insertBefore(sel, dateEl);
        })
        .catch(function () {});
    }

    try {
      var wrapped = function (path, opts) {
        if (
          attClass &&
          typeof path === "string" &&
          path.indexOf("/api/attendance?") === 0 &&
          (!opts || !opts.method || String(opts.method).toUpperCase() === "GET")
        )
          path += "&class=" + encodeURIComponent(attClass);
        return arguments.length > 1
          ? origApi.call(this, path, opts)
          : origApi.call(this, path);
      };
      Object.keys(origApi).forEach(function (k) {
        wrapped[k] = origApi[k];
      });
      S.api = wrapped;
      var origRegister = S.registerPage;
      S.registerPage = function (p) {
        if (p && p.id === "attendance" && typeof p.render === "function") {
          var inner = p.render;
          p.render = function (el, ctx) {
            attClass = "";
            return Promise.resolve(inner.call(this, el, ctx)).then(function () {
              return addClassFilter(el, ctx);
            });
          };
        }
        return origRegister.apply(S, arguments);
      };
    } catch (e) {
      console.warn(
        "classes.js: attendance class filter not installed (load classes.js before features.js)",
        e,
      );
    }

    function generate(from, to, sections) {
      from = parseInt(from, 10);
      to = parseInt(to, 10);
      var secs = String(sections || "")
        .split(/[\s,;]+/)
        .map(function (x) {
          return x.trim().toUpperCase();
        })
        .filter(Boolean);
      if (!(from >= 1 && to >= from && to <= 99))
        return { names: [], error: "Enter grades like 7 to 12." };
      if (!secs.length)
        return {
          names: [],
          error: "Enter at least one section, for example A, B, C.",
        };
      for (var i = 0; i < secs.length; i++)
        if (!/^[A-Z0-9]{1,5}$/.test(secs[i]))
          return {
            names: [],
            error: "Sections may only use letters and numbers.",
          };
      var names = [];
      for (var g = from; g <= to; g++)
        secs.forEach(function (s) {
          names.push(g + s);
        });
      if (names.length > 300)
        return { names: [], error: "That is more than 300 classes." };
      return { names: names, error: "" };
    }

    S.registerPage({
      id: "classes",
      title: "Classes",
      icon: "🏫",
      group: "Manage",
      roles: ["ADMIN", "TEACHER"],
      order: 11,
      render: function (el, ctx) {
        var isAdmin = ctx.user.role === "ADMIN",
          rows = [];

        function drawList() {
          el.querySelector("#cl-count").textContent =
            rows.length + " class" + (rows.length === 1 ? "" : "es");
          el.querySelector("#cl-list").innerHTML = table(
            ["Class", "Students", "Note", ""],
            rows.map(function (c) {
              return (
                "<tr><td><strong>" +
                esc(c.name) +
                "</strong></td><td>" +
                c.studentCount +
                "</td><td>" +
                esc(c.description || "") +
                '</td><td style="text-align:right">' +
                (isAdmin
                  ? '<button class="btn btn-secondary btn-sm" data-act="manage" data-name="' +
                    esc(c.name) +
                    '">Students</button> ' +
                    '<button class="btn btn-danger btn-sm" data-act="del" data-name="' +
                    esc(c.name) +
                    '">Delete</button>'
                  : '<button class="btn btn-secondary btn-sm" data-act="view" data-name="' +
                    esc(c.name) +
                    '">View students</button>') +
                "</td></tr>"
              );
            }),
            isAdmin
              ? "No classes yet. Create some above."
              : "No classes have been created yet.",
          );
        }
        function load() {
          return origApi("/api/classes").then(function (list) {
            rows = list;
            drawList();
          });
        }
        function create(names) {
          if (!names.length)
            return Promise.reject(new Error("Nothing to create."));
          return origApi("/api/classes", {
            method: "POST",
            body: { names: names.join(",") },
          }).then(function (r) {
            toast(
              "Created " +
                r.created.length +
                " class" +
                (r.created.length === 1 ? "" : "es") +
                (r.existing.length
                  ? " (" + r.existing.length + " already existed)"
                  : ""),
              r.created.length ? "success" : "info",
            );
            return load();
          });
        }
        function preview() {
          var g = generate(
            el.querySelector("#cl-from").value,
            el.querySelector("#cl-to").value,
            el.querySelector("#cl-sections").value,
          );
          var box = el.querySelector("#cl-preview");
          box.textContent = g.error
            ? g.error
            : "Will create " +
              g.names.length +
              " classes: " +
              g.names.slice(0, 12).join(", ") +
              (g.names.length > 12 ? ", …" : "");
          return g;
        }

        function members(name, editable) {
          return Promise.all([
            editable ? origApi("/api/records") : Promise.resolve(null),
            origApi("/api/classes/" + encodeURIComponent(name) + "/students"),
          ]).then(function (res) {
            var inClass = {};
            res[1].forEach(function (s) {
              inClass[s.id] = true;
            });
            if (!editable) {
              var v = S.openModal(
                "<h2>Class " +
                  esc(name) +
                  '</h2><p class="subtitle">' +
                  res[1].length +
                  " students</p>" +
                  table(
                    ["ID", "Name"],
                    res[1].map(function (s) {
                      return (
                        "<tr><td><code>" +
                        esc(s.id) +
                        '</code></td><td><div class="student-cell">' +
                        avatarHtml(studentPhoto(s), s.name, "student-avatar") +
                        "<span>" +
                        esc(s.name) +
                        "</span></div></td></tr>"
                      );
                    }),
                    "No students in this class yet.",
                  ) +
                  '<div class="modal-actions"><button class="btn btn-secondary" data-close>Close</button></div>',
              );
              v.querySelector("[data-close]").onclick = S.closeModal;
              return;
            }
            var students = res[0].students;
            var m = S.openModal(
              "<h2>Students in " +
                esc(name) +
                '</h2><p class="subtitle">Tick the students who belong to this class. ' +
                "A student is in one class only, so ticking a student moves them here.</p>" +
                '<input class="input" id="cm-search" placeholder="Search…" style="margin-bottom:10px">' +
                '<div style="max-height:340px;overflow:auto">' +
                (students.length
                  ? students
                      .map(function (s) {
                        return (
                          '<label class="cm-row" data-text="' +
                          esc((s.id + " " + s.name).toLowerCase()) +
                          '" style="display:flex;gap:8px;align-items:center;margin-bottom:6px"><input type="checkbox" class="cm-chk" value="' +
                          esc(s.id) +
                          '"' +
                          (inClass[s.id] ? " checked" : "") +
                          "> " +
                          avatarHtml(studentPhoto(s), s.name, "student-avatar") +
                          " <span><strong>" +
                          esc(s.id) +
                          "</strong> " +
                          esc(s.name) +
                          (s.className && s.className !== name
                            ? ' <span class="subtitle">(now in ' +
                              esc(s.className) +
                              ")</span>"
                            : "") +
                          "</span></label>"
                        );
                      })
                      .join("")
                  : '<div class="empty">No students exist yet.</div>') +
                '</div><div class="modal-actions"><button class="btn btn-secondary" data-close>Cancel</button>' +
                '<button class="btn btn-primary" data-save>Save students</button></div>',
            );
            m.querySelector("[data-close]").onclick = S.closeModal;
            m.querySelector("#cm-search").addEventListener(
              "input",
              function (e) {
                var q = e.target.value.toLowerCase().trim();
                m.querySelectorAll(".cm-row").forEach(function (r) {
                  r.style.display =
                    !q || r.dataset.text.indexOf(q) >= 0 ? "flex" : "none";
                });
              },
            );
            m.querySelector("[data-save]").onclick = function () {
              var chosen = Array.prototype.filter
                .call(m.querySelectorAll(".cm-chk"), function (c) {
                  return c.checked;
                })
                .map(function (c) {
                  return c.value;
                });
              origApi(
                "/api/classes/" + encodeURIComponent(name) + "/students",
                {
                  method: "PUT",
                  body: { students: chosen.join("\n") },
                },
              )
                .then(function (r) {
                  S.closeModal();
                  toast(
                    "Class " + name + " now has " + r.count + " students",
                    "success",
                  );
                  return load();
                })
                .catch(fail);
            };
          });
        }

        el.innerHTML =
          (isAdmin
            ? '<div class="card" style="margin-bottom:16px"><h3>➕ Create classes</h3>' +
              '<p class="subtitle" style="margin-bottom:12px">Make a whole range at once, for example grades 7 to 12 with sections A, B, C.</p>' +
              '<div class="grid grid-3"><div class="field"><label>From grade</label><input class="input" id="cl-from" type="number" min="1" max="99" value="7"></div>' +
              '<div class="field"><label>To grade</label><input class="input" id="cl-to" type="number" min="1" max="99" value="12"></div>' +
              '<div class="field"><label>Sections</label><input class="input" id="cl-sections" value="A, B, C" maxlength="60"></div></div>' +
              '<p class="subtitle" id="cl-preview" style="margin:4px 0 12px"></p>' +
              '<button class="btn btn-primary" data-act="gen">Create these classes</button>' +
              '<div class="field" style="margin-top:20px"><label>Or type any class names (comma separated)</label>' +
              '<textarea class="input" id="cl-names" rows="2" placeholder="7A, 7B, 12A, Science Club"></textarea></div>' +
              '<button class="btn btn-secondary" data-act="addnames">Add classes</button></div>'
            : "") +
          '<div class="card"><h3>🏫 Classes</h3><p class="subtitle" id="cl-count" style="margin-bottom:12px"></p><div id="cl-list"></div></div>';

        if (isAdmin) {
          ["#cl-from", "#cl-to", "#cl-sections"].forEach(function (id) {
            el.querySelector(id).addEventListener("input", preview);
          });
          preview();
        }

        bind(el, {
          gen: function () {
            var g = preview();
            if (g.error) return Promise.reject(new Error(g.error));
            return create(g.names);
          },
          addnames: function () {
            var box = el.querySelector("#cl-names");
            var names = box.value
              .split(/[,;\n]+/)
              .map(function (x) {
                return x.trim();
              })
              .filter(Boolean);
            return create(names).then(function () {
              box.value = "";
            });
          },
          manage: function (b) {
            return members(b.dataset.name, true);
          },
          view: function (b) {
            return members(b.dataset.name, false);
          },
          del: function (b) {
            var name = b.dataset.name;
            return S.confirmBox(
              "Delete class " +
                name +
                "? Its students are not deleted, they just have no class.",
              "Delete",
            ).then(function (ok) {
              if (ok)
                return origApi("/api/classes/" + encodeURIComponent(name), {
                  method: "DELETE",
                }).then(function () {
                  toast("Deleted " + name, "success");
                  return load();
                });
            });
          },
        });
        return load();
      },
    });

    S.registerDashboardWidget({
      order: 12,
      render: function (user) {
        if (user.role !== "STUDENT") return "";
        return origApi("/api/me/profile")
          .then(function (p) {
            return p.className
              ? '<h3 style="margin-bottom:8px">My class</h3><p style="font-size:28px;font-weight:700">' +
                  esc(p.className) +
                  "</p>"
              : "";
          })
          .catch(function () {
            return "";
          });
      },
    });
  })();

  /* =====================================================================
   grades.js  -  Grades & Average   (load AFTER app.js and features.js)
   ===================================================================== */
  (function () {
    "use strict";
    var S = window.SMS;
    if (!S) {
      console.error("grades.js: app.js did not load");
      return;
    }
    var esc = S.esc,
      api = S.api,
      num = S.num,
      table = S.table,
      bind = S.bind,
      toast = S.toast;
    var STAFF = ["ADMIN", "TEACHER"];

    var LOW_AVERAGE = 50;

    function isLow(x) {
      return x !== null && x !== undefined && Number(x) < LOW_AVERAGE;
    }
    function gradeSummary(subjects) {
      var sum = 0,
        credits = 0,
        points = 0;
      subjects.forEach(function (g) {
        sum += Number(g.score);
        credits += Number(g.credits || 0);
        points += Number(g.gpaPoints || 0) * Number(g.credits || 0);
      });
      return {
        count: subjects.length,
        average: subjects.length ? sum / subjects.length : null,
        gpa: credits ? points / credits : null,
        low: subjects.filter(function (g) {
          return isLow(g.score);
        }),
      };
    }
    function lowWarningHtml(sum, forMe, plain) {
      var msgs = [];
      if (isLow(sum.average))
        msgs.push(
          "The overall average is <strong>" +
            num(sum.average, 1) +
            "</strong>, below " +
            LOW_AVERAGE +
            ".",
        );
      if (sum.low.length)
        msgs.push(
          "Low average in: " +
            sum.low
              .map(function (g) {
                return (
                  "<strong>" +
                  esc(g.subject) +
                  "</strong> (" +
                  num(g.score, 1) +
                  ")"
                );
              })
              .join(", ") +
            ".",
        );
      if (!msgs.length) return "";
      var body =
        '<h3 style="color:#ef4444;margin-bottom:6px">⚠ Low average warning</h3>' +
        msgs
          .map(function (m) {
            return "<p>" + m + "</p>";
          })
          .join("") +
        '<p class="subtitle" style="margin-top:6px">' +
        (forMe
          ? "Please talk to your teacher or advisor soon and make a plan to improve."
          : "This student may need extra support.") +
        "</p>";
      return plain
        ? body
        : '<div class="card" style="border-color:#ef4444;background:rgba(239,68,68,.10);margin-bottom:16px">' +
            body +
            "</div>";
    }
    function gradeTableHtml(subjects, comps) {
      var by = {};
      comps.forEach(function (c) {
        (by[c.subject] = by[c.subject] || []).push(c);
      });
      return table(
        ["Subject", "Scores", "Average", "Letter", "Result", "Credits"],
        subjects.map(function (g) {
          var low = isLow(g.score);
          var parts = (by[g.subject] || [])
            .map(function (c) {
              return (
                esc(c.componentName) +
                " " +
                num(c.score, 1) +
                (c.weight && Number(c.weight) !== 1
                  ? " (×" + num(c.weight, 1) + ")"
                  : "")
              );
            })
            .join(" · ");
          return (
            '<tr style="' +
            (low ? "background:rgba(239,68,68,.12)" : "") +
            '"><td><strong>' +
            esc(g.subject) +
            "</strong>" +
            (low ? ' <span class="badge badge-fail">⚠ Low</span>' : "") +
            '</td><td class="subtitle">' +
            (parts || "—") +
            "</td><td><strong" +
            (low ? ' style="color:#ef4444"' : "") +
            ">" +
            num(g.score, 1) +
            "</strong></td><td>" +
            '<span class="badge badge-' +
            esc(String(g.letter).toLowerCase()) +
            '">' +
            esc(g.letter) +
            "</span></td><td>" +
            '<span class="badge badge-' +
            (g.result === "Pass" ? "pass" : "fail") +
            '">' +
            esc(g.result) +
            "</span></td><td>" +
            num(g.credits, 1) +
            "</td></tr>"
          );
        }),
        "No grades recorded yet.",
      );
    }
    function gradeCardsHtml(sum) {
      var low = isLow(sum.average);
      return (
        '<div class="grid grid-3" style="margin-bottom:16px">' +
        '<div class="card" style="' +
        (low ? "border-color:#ef4444;" : "") +
        '"><div class="subtitle">Overall average</div>' +
        '<div style="font-size:32px;font-weight:700;color:' +
        (low ? "#ef4444" : "#10b981") +
        '">' +
        (sum.average === null ? "—" : num(sum.average, 1)) +
        "</div>" +
        '<div class="subtitle">' +
        (sum.average === null
          ? "no grades yet"
          : low
            ? "⚠ below " + LOW_AVERAGE
            : "good standing") +
        "</div></div>" +
        S.statCard(
          "GPA",
          sum.gpa === null ? "—" : num(sum.gpa, 2),
          "credit-weighted",
        ) +
        S.statCard(
          "Subjects below " + LOW_AVERAGE,
          sum.low.length,
          "of " + sum.count + " subjects",
        ) +
        "</div>"
      );
    }
    function loadGradeData(studentId) {
      return api(
        "/api/students/" + encodeURIComponent(studentId) + "/grades",
      ).then(function (d) {
        return [d.subjects || [], d.components || []];
      });
    }

    S.registerPage({
      id: "grade-report",
      title: "Grades & Average",
      icon: "📝",
      group: "Main",
      roles: ["STUDENT"],
      order: 8,
      render: function (el, ctx) {
        return loadGradeData(ctx.user.id).then(function (res) {
          var subjects = res[0],
            comps = res[1],
            sum = gradeSummary(subjects);
          el.innerHTML =
            lowWarningHtml(sum, true) +
            gradeCardsHtml(sum) +
            '<div class="card"><h3 style="margin-bottom:12px">Grades by subject</h3>' +
            gradeTableHtml(subjects, comps) +
            '<p class="subtitle" style="margin-top:12px">Average = weighted mean of the scores in each subject. ' +
            "Overall average = mean of all subject averages. Red means below " +
            LOW_AVERAGE +
            ".</p></div>";
          if (sum.low.length || isLow(sum.average))
            toast("Warning: you have a low average", "error");
        });
      },
    });

    S.registerPage({
      id: "low-averages",
      title: "Low Averages",
      icon: "🚩",
      group: "Academics",
      roles: STAFF,
      order: 55,
      render: function (el, ctx) {
        var rows = [],
          failing = {};

        function draw() {
          var onlyLow = el.querySelector("#la-filter").value === "low";
          var lowCount = rows.filter(function (r) {
            return isLow(r.average);
          }).length;
          var shown = rows
            .filter(function (r) {
              return !onlyLow || isLow(r.average) || failing[r.studentId];
            })
            .sort(function (a, b) {
              return a.average - b.average;
            });
          el.querySelector("#la-count").textContent =
            lowCount +
            " student(s) below " +
            LOW_AVERAGE +
            " · " +
            rows.length +
            " with grades";
          el.querySelector("#la-list").innerHTML = table(
            ["Student", "Average", "GPA", "Subjects", "Status", ""],
            shown.map(function (r) {
              var low = isLow(r.average);
              return (
                '<tr style="' +
                (low ? "background:rgba(239,68,68,.12)" : "") +
                '"><td><div class="student-cell">' +
                avatarHtml(studentPhoto(r), r.name, "student-avatar") +
                "<span><strong>" +
                esc(r.studentId) +
                "</strong> " +
                esc(r.name) +
                "</span></div></td><td><strong" +
                (low ? ' style="color:#ef4444"' : "") +
                ">" +
                num(r.average, 1) +
                "</strong></td><td>" +
                num(r.gpa, 2) +
                "</td><td>" +
                r.subjectCount +
                "</td><td>" +
                (low
                  ? '<span class="badge badge-fail">⚠ Low average</span>'
                  : failing[r.studentId]
                    ? '<span class="badge badge-c">Failing a subject</span>'
                    : '<span class="badge badge-pass">OK</span>') +
                '</td><td><button class="btn btn-secondary btn-sm" data-act="view" data-sid="' +
                esc(r.studentId) +
                '" data-name="' +
                esc(r.name) +
                '">View grades</button></td></tr>'
              );
            }),
            onlyLow
              ? "No students need attention. 🎉"
              : "No grades recorded yet.",
          );
        }

        el.innerHTML =
          '<div class="toolbar"><select class="input" id="la-filter" style="max-width:260px">' +
          '<option value="low">Needs attention only</option><option value="all">All students</option></select>' +
          '<span class="subtitle" id="la-count"></span></div><div id="la-list"></div>' +
          '<p class="subtitle" style="margin-top:12px">' +
          (ctx.user.role === "TEACHER"
            ? "Averages are for your subject only. "
            : "") +
          "Red = average below " +
          LOW_AVERAGE +
          ".</p>";
        el.querySelector("#la-filter").addEventListener("change", draw);

        bind(el, {
          view: function (b) {
            return loadGradeData(b.dataset.sid).then(function (res) {
              var sum = gradeSummary(res[0]);
              var m = S.openModal(
                "<h2>" +
                  esc(b.dataset.name) +
                  '</h2><p class="subtitle">' +
                  esc(b.dataset.sid) +
                  "</p>" +
                  lowWarningHtml(sum, false) +
                  gradeCardsHtml(sum) +
                  gradeTableHtml(res[0], res[1]) +
                  '<div class="modal-actions"><button class="btn btn-secondary" data-close>Close</button></div>',
                { wide: true },
              );
              m.querySelector("[data-close]").onclick = S.closeModal;
            });
          },
        });
        return Promise.all([api("/api/leaderboard"), api("/api/failing")]).then(
          function (res) {
            rows = res[0].entries || [];
            res[1].forEach(function (r) {
              failing[r.studentId] = true;
            });
            draw();
          },
        );
      },
    });

    S.registerDashboardWidget({
      order: 5,
      render: function (user) {
        if (user.role !== "STUDENT") return "";
        return loadGradeData(user.id)
          .then(function (res) {
            var sum = gradeSummary(res[0]);
            var html = lowWarningHtml(sum, true, true);
            return html || "";
          })
          .catch(function () {
            return "";
          });
      },
    });
  })();
})();
