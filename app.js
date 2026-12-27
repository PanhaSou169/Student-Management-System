/* =====================================================================
   app.js  -  core of the Student Management website
   ---------------------------------------------------------------------
   Contains: API client, login/logout, router, modal + form helpers,
   and the main pages (dashboard, users, subjects, grades, leaderboard,
   reports, audit, settings).

   ADD A NEW PAGE (in features.js or here):
       SMS.registerPage({
         id: 'mypage', title: 'My Page', icon: '⭐', group: 'Academics',
         roles: ['ADMIN','TEACHER','STUDENT'],          // who can see it
         render: async (el, ctx) => { el.innerHTML = '...'; }
       });
   ===================================================================== */
(function () {
  "use strict";
  window.__smsReady = true; // tells index.html that this file started

  var API_BASE = String(window.SMS_API_BASE || "")
    .trim()
    .replace(/\/+$/, "");
  var TOKEN_KEY = "sms_token";

  // ---------------------------------------------------------------- helpers
  var store = {
    get: function (k) {
      try {
        return localStorage.getItem(k);
      } catch (e) {
        return null;
      }
    },
    set: function (k, v) {
      try {
        localStorage.setItem(k, v);
      } catch (e) {
        /* ignore */
      }
    },
    del: function (k) {
      try {
        localStorage.removeItem(k);
      } catch (e) {
        /* ignore */
      }
    },
  };
  var $ = function (id) {
    return document.getElementById(id);
  };
  function esc(s) {
    return String(s === null || s === undefined ? "" : s).replace(
      /[&<>"']/g,
      function (c) {
        return {
          "&": "&amp;",
          "<": "&lt;",
          ">": "&gt;",
          '"': "&quot;",
          "'": "&#39;",
        }[c];
      },
    );
  }
  function num(v, d) {
    if (v === null || v === undefined || (typeof v === "number" && isNaN(v)))
      return "—";
    return Number(v).toFixed(d === undefined ? 1 : d);
  }
  function fmtTime(ms) {
    return ms ? new Date(ms).toLocaleString() : "—";
  }
  function todayStr() {
    var d = new Date();
    return (
      d.getFullYear() +
      "-" +
      String(d.getMonth() + 1).padStart(2, "0") +
      "-" +
      String(d.getDate()).padStart(2, "0")
    );
  }
  function roleBadge(role) {
    return (
      '<span class="badge badge-' +
      esc(String(role).toLowerCase()) +
      '">' +
      esc(role) +
      "</span>"
    );
  }
  function letterBadge(l) {
    return (
      '<span class="badge badge-' +
      esc(String(l).toLowerCase()) +
      '">' +
      esc(l) +
      "</span>"
    );
  }
  function resultBadge(r) {
    return (
      '<span class="badge badge-' +
      (r === "Pass" ? "pass" : "fail") +
      '">' +
      esc(r) +
      "</span>"
    );
  }
  function table(headers, rows, emptyText) {
    if (!rows.length)
      return (
        '<div class="empty">' + esc(emptyText || "Nothing here yet.") + "</div>"
      );
    return (
      '<div class="table-wrap"><table><thead><tr>' +
      headers
        .map(function (h) {
          return "<th>" + h + "</th>";
        })
        .join("") +
      "</tr></thead><tbody>" +
      rows.join("") +
      "</tbody></table></div>"
    );
  }
  function statCard(label, value, hint) {
    return (
      '<div class="stat-card"><div class="label">' +
      esc(label) +
      '</div><div class="value">' +
      esc(value) +
      "</div>" +
      (hint ? '<div class="hint">' + esc(hint) + "</div>" : "") +
      "</div>"
    );
  }
  function rankBadge(r) {
    var cls =
      r === 1 ? " gold" : r === 2 ? " silver" : r === 3 ? " bronze" : "";
    return '<span class="rank-badge' + cls + '">#' + esc(r) + "</span>";
  }
  function initialsOf(name) {
    var s = String(name || "").trim();
    if (!s) return "??";
    var parts = s.split(/\s+/);
    if (parts.length === 1) return parts[0].slice(0, 2).toUpperCase();
    return (parts[0][0] + parts[parts.length - 1][0]).toUpperCase();
  }
  function photoSrc(obj) {
    if (!obj) return null;
    var p = typeof obj === "string" ? obj : obj.photoUrl || obj.photo;
    if (!p) return null;
    if (/^data:/.test(p) || /^(https?:|\/)/.test(p)) return p;
    return "data:image/jpeg;base64," + p;
  }
  function avatarHtml(obj, name, size) {
    var src = photoSrc(obj);
    var st = size
      ? ' style="width:' + size + "px;height:" + size + 'px"'
      : "";
    if (src) {
      return (
        '<span class="student-avatar"' +
        st +
        '><img src="' +
        esc(src) +
        '" alt=""></span>'
      );
    }
    return (
      '<span class="student-avatar"' +
      st +
      ">" +
      esc(initialsOf(name)) +
      "</span>"
    );
  }
  function setTopbarPhoto(photo) {
    var el = $("user-avatar");
    if (!el) return;
    var src = photoSrc(photo);
    if (src) {
      el.innerHTML = '<img src="' + esc(src) + '" alt="">';
    } else {
      el.textContent = (SMS.user && SMS.user.name ? SMS.user.name : "?")
        .trim()
        .charAt(0)
        .toUpperCase();
    }
  }

  // ---------------------------------------------------------------- toast + modal
  function toast(msg, type) {
    var t = document.createElement("div");
    t.className = "toast " + (type || "info");
    t.textContent = msg;
    $("toast-root").appendChild(t);
    setTimeout(function () {
      t.remove();
    }, 4000);
  }
  function openModal(html, opts) {
    var m = $("modal-content");
    m.className = "modal" + (opts && opts.wide ? " wide" : "");
    m.innerHTML = html;
    $("modal-root").classList.add("show");
    return m;
  }
  function closeModal() {
    $("modal-root").classList.remove("show");
    $("modal-content").innerHTML = "";
  }
  function confirmBox(message, okText) {
    return new Promise(function (resolve) {
      var m = openModal(
        '<h2 style="margin-bottom:12px">Are you sure?</h2><p style="color:var(--text-dim)">' +
          esc(message) +
          '</p><div class="modal-actions"><button class="btn btn-secondary" data-no>Cancel</button>' +
          '<button class="btn btn-danger" data-yes>' +
          esc(okText || "Yes, continue") +
          "</button></div>",
      );
      m.querySelector("[data-no]").onclick = function () {
        closeModal();
        resolve(false);
      };
      m.querySelector("[data-yes]").onclick = function () {
        closeModal();
        resolve(true);
      };
    });
  }
  /* openForm({title, subtitle, fields:[{name,label,type,value,required,options,list,readonly,placeholder,step,min,max}],
              submitText, wide, onSubmit(values)})  - closes on success, shows the error on failure */
  function openForm(o) {
    var fields = o.fields
      .map(function (f) {
        var id = "ff_" + f.name,
          input;
        var attrs =
          'id="' +
          id +
          '" name="' +
          esc(f.name) +
          '" class="input"' +
          (f.required ? " required" : "") +
          (f.readonly ? " readonly" : "") +
          (f.placeholder ? ' placeholder="' + esc(f.placeholder) + '"' : "");
        if (f.type === "select") {
          input =
            "<select " +
            attrs +
            ">" +
            (f.options || [])
              .map(function (op) {
                var v = typeof op === "object" ? op.value : op,
                  l = typeof op === "object" ? op.label : op;
                return (
                  '<option value="' +
                  esc(v) +
                  '"' +
                  (String(v) ===
                  String(
                    f.value === undefined || f.value === null ? "" : f.value,
                  )
                    ? " selected"
                    : "") +
                  ">" +
                  esc(l) +
                  "</option>"
                );
              })
              .join("") +
            "</select>";
        } else if (f.type === "textarea") {
          input = "<textarea " + attrs + ">" + esc(f.value) + "</textarea>";
        } else {
          input =
            "<input " +
            attrs +
            ' type="' +
            (f.type || "text") +
            '" value="' +
            esc(f.value) +
            '"' +
            (f.step ? ' step="' + f.step + '"' : "") +
            (f.min !== undefined ? ' min="' + f.min + '"' : "") +
            (f.max !== undefined ? ' max="' + f.max + '"' : "") +
            (f.list ? ' list="' + id + '_dl"' : "") +
            (f.type === "password" ? ' autocomplete="new-password"' : "") +
            ">" +
            (f.list
              ? '<datalist id="' +
                id +
                '_dl">' +
                f.list
                  .map(function (x) {
                    return '<option value="' + esc(x) + '">';
                  })
                  .join("") +
                "</datalist>"
              : "");
        }
        return (
          '<div class="field"><label for="' +
          id +
          '">' +
          esc(f.label) +
          "</label>" +
          input +
          "</div>"
        );
      })
      .join("");
    var m = openModal(
      '<form id="modal-form" autocomplete="off"><h2' +
        (o.subtitle ? "" : ' style="margin-bottom:16px"') +
        ">" +
        esc(o.title) +
        "</h2>" +
        (o.subtitle ? '<p class="subtitle">' + esc(o.subtitle) + "</p>" : "") +
        fields +
        '<div class="modal-actions"><button type="button" class="btn btn-secondary" data-close>Cancel</button>' +
        '<button class="btn btn-primary" type="submit">' +
        esc(o.submitText || "Save") +
        "</button></div></form>",
      { wide: o.wide },
    );
    var form = m.querySelector("#modal-form");
    m.querySelector("[data-close]").onclick = closeModal;
    form.addEventListener("submit", function (ev) {
      ev.preventDefault();
      var btn = form.querySelector("[type=submit]");
      btn.disabled = true;
      var vals = {};
      new FormData(form).forEach(function (v, k) {
        vals[k] = v;
      });
      Promise.resolve()
        .then(function () {
          return o.onSubmit(vals);
        })
        .then(function () {
          closeModal();
        })
        .catch(function (e) {
          toast(e.message, "error");
        })
        .then(function () {
          btn.disabled = false;
        });
    });
    var first = form.querySelector("input:not([readonly]),select,textarea");
    if (first) first.focus();
  }
  /* click delegation: bind(el, {actionName: function(button){...}}) with <button data-act="actionName"> */
  function bind(el, handlers) {
    el.addEventListener("click", function (ev) {
      var b = ev.target.closest("[data-act]");
      if (!b || !el.contains(b)) return;
      var h = handlers[b.dataset.act];
      if (!h) return;
      ev.preventDefault();
      Promise.resolve()
        .then(function () {
          return h(b);
        })
        .catch(function (e) {
          toast(e.message, "error");
        });
    });
  }

  // ---------------------------------------------------------------- API client
  function api(path, opts) {
    opts = opts || {};
    var headers = {};
    var token = store.get(TOKEN_KEY);
    if (token) headers.Authorization = "Bearer " + token;
    if (opts.body !== undefined) headers["Content-Type"] = "application/json";
    return fetch(API_BASE + path, {
      method: opts.method || "GET",
      headers: headers,
      body: opts.body !== undefined ? JSON.stringify(opts.body) : undefined,
    })
      .catch(function (err) {
        throw new Error(
          "Cannot reach the server" +
            (err && err.message ? " (" + err.message + ")" : "") +
            ". Check that run-browser.bat is running and config.js is correct.",
        );
      })
      .then(function (res) {
        if (opts.blob && res.ok) return res.blob();
        return res.text().then(function (text) {
          var data = null;
          try {
            data = text ? JSON.parse(text) : null;
          } catch (e) {
            /* not json */
          }
          if (!res.ok) {
            if (res.status === 401 && token && path !== "/api/login") {
              forceLogout("Session expired. Please sign in again.");
            }
            var err = new Error(
              (data && data.error) ||
                "Request failed (HTTP " + res.status + ")",
            );
            err.status = res.status;
            throw err;
          }
          if (data === null && text)
            throw new Error(
              "The server answered with something that is not JSON. Is SMS_API_BASE correct?",
            );
          return data;
        });
      });
  }
  function download(path, filename) {
    return api(path, { blob: true }).then(function (blob) {
      var a = document.createElement("a");
      a.href = URL.createObjectURL(blob);
      a.download = filename;
      document.body.appendChild(a);
      a.click();
      setTimeout(function () {
        URL.revokeObjectURL(a.href);
        a.remove();
      }, 500);
    });
  }

  // ---------------------------------------------------------------- page registry + router
  var SMS = (window.SMS = {
    api: api,
    download: download,
    toast: toast,
    openModal: openModal,
    closeModal: closeModal,
    openForm: openForm,
    confirmBox: confirmBox,
    bind: bind,
    esc: esc,
    num: num,
    fmtTime: fmtTime,
    todayStr: todayStr,
    table: table,
    statCard: statCard,
    rankBadge: rankBadge,
    roleBadge: roleBadge,
    letterBadge: letterBadge,
    resultBadge: resultBadge,
    avatarHtml: avatarHtml,
    setTopbarPhoto: setTopbarPhoto,
    user: null,
    pages: [],
    widgets: [],
    registerPage: function (p) {
      SMS.pages.push(p);
    },
    registerDashboardWidget: function (w) {
      SMS.widgets.push(w);
    },
    reload: function () {
      return route();
    },
    go: function (id, query) {
      location.hash = "#/" + id + (query ? "?" + query : "");
    },
  });

  var GROUPS = ["Main", "Academics", "Manage"];
  var renderToken = 0;

  function visiblePages() {
    return SMS.pages
      .filter(function (p) {
        return p.roles.indexOf(SMS.user.role) >= 0;
      })
      .sort(function (a, b) {
        return (a.order || 50) - (b.order || 50);
      });
  }
  function buildNav() {
    var pages = visiblePages(),
      html = "";
    GROUPS.forEach(function (g) {
      var list = pages.filter(function (p) {
        return (p.group || "Main") === g;
      });
      if (!list.length) return;
      html += '<div class="nav-group-title">' + esc(g) + "</div>";
      list.forEach(function (p) {
        html +=
          '<button class="nav-item" data-page="' +
          esc(p.id) +
          '"><span style="font-size:16px;width:18px;text-align:center">' +
          (p.icon || "•") +
          "</span> " +
          esc(p.title) +
          "</button>";
      });
    });
    $("nav").innerHTML = html;
  }
  function parseHash() {
    var h = (location.hash || "").replace(/^#\/?/, "");
    var parts = h.split("?");
    return { id: parts[0] || "", params: new URLSearchParams(parts[1] || "") };
  }
  var PAGE_SUBTITLES = {
    dashboard: "Overview, top performers & quick insights",
    announcements: "School-wide notices & important updates",
    "my-profile": "Your photo, account information & contact details",
    "my-subjects": "Enrolled subjects, teachers & grades",
    "grade-report": "Subject averages, GPA & academic standing",
    students: "Browse students & view grade records",
    attendance: "Daily roll call & attendance rates",
    "low-averages": "Students needing extra academic support",
    assignments: "Homework, submissions & grading",
    grades: "Manage student scores, classes & CSV exports",
    leaderboard: "Rankings by overall or subject average",
    reports: "Class statistics, honor roll & score downloads",
    users: "Manage students, teachers & admin accounts",
    classes: "Create classes & organize student rosters",
    subjects: "Configure subjects & credit weights",
    records: "Correct student records, photos & reports",
    audit: "Recent system & grading activity",
    settings: "Account security & password",
  };
  function syncThemeIcon() {
    var btn = $("theme-toggle");
    if (!btn) return;
    var light = document.documentElement.getAttribute("data-theme") === "light";
    btn.textContent = light ? "🌙" : "☀️";
    btn.title = light ? "Switch to dark theme" : "Switch to light theme";
  }
  function route() {
    if (!SMS.user) return Promise.resolve();
    var pages = visiblePages();
    var r = parseHash();
    var page =
      pages.filter(function (p) {
        return p.id === r.id;
      })[0] || pages[0];
    var myToken = ++renderToken;
    document.querySelectorAll("#nav .nav-item").forEach(function (b) {
      b.classList.toggle("active", b.dataset.page === page.id);
    });
    $("page-title").textContent = page.title;
    var subEl = $("page-subtitle");
    if (subEl) subEl.textContent = PAGE_SUBTITLES[page.id] || "";
    var content = $("content");
    content.innerHTML = "";
    var el = document.createElement("div");
    el.className = "page-enter";
    content.appendChild(el);
    el.innerHTML = '<div class="empty">Loading…</div>';
    return Promise.resolve()
      .then(function () {
        return page.render(el, { params: r.params, user: SMS.user });
      })
      .catch(function (e) {
        if (myToken !== renderToken) return;
        el.innerHTML =
          '<div class="card"><h3>Could not load this page</h3><p class="subtitle" style="margin-top:6px">' +
          esc(e.message) +
          "</p></div>";
      });
  }

  // ---------------------------------------------------------------- login / logout / start
  function showLogin(message) {
    $("app-view").hidden = true;
    $("login-view").hidden = false;
    $("login-password").value = "";
    if (message) setStatus(message, "warn");
    else checkBackend();
  }
  function enterApp(user) {
    SMS.user = user;
    $("login-view").hidden = true;
    $("app-view").hidden = false;
    $("user-name").textContent = user.name;
    setTopbarPhoto(user.photo);
    var rb = $("user-role");
    rb.textContent = user.role;
    rb.className = "badge badge-" + user.role.toLowerCase();
    $("brand-sub").textContent =
      user.role.charAt(0) + user.role.slice(1).toLowerCase() + " · " + user.id;
    buildNav();
    route();
  }
  function forceLogout(message) {
    store.del(TOKEN_KEY);
    SMS.user = null;
    closeModal();
    showLogin(message);
  }
  function setStatus(text, kind) {
    var s = $("login-status");
    s.style.color =
      kind === "ok"
        ? "#6ee7b7"
        : kind === "warn" || kind === "error"
          ? "#fca5a5"
          : "#94a3b8";
    s.textContent = text;
  }
  function checkBackend() {
    var shown = API_BASE || location.origin;
    setStatus("Connecting to the server…");
    return fetch(API_BASE + "/api/health")
      .then(function (res) {
        return res.text().then(function (text) {
          var data = null;
          try {
            data = JSON.parse(text);
          } catch (e) {
            /* not json */
          }
          if (res.ok && data && data.status === "ok") {
            setStatus("✓ Connected to the server", "ok");
            return true;
          }
          if (res.status === 404 || !data) {
            setStatus(
              "⚠ The website cannot reach the backend (HTTP " +
                res.status +
                "). Put your real backend link in config.js (SMS_API_BASE), redeploy, and check that " +
                shown +
                "/api/health opens.",
              "error",
            );
          } else {
            setStatus(
              "⚠ The backend answered but reports a problem: " +
                (data.error || data.message || "HTTP " + res.status),
              "error",
            );
          }
          return false;
        });
      })
      .catch(function () {
        setStatus(
          "⚠ Cannot connect to " +
            shown +
            ". Is the backend running, and is SMS_API_BASE in config.js correct?",
          "error",
        );
        return false;
      });
  }

  $("login-form").addEventListener("submit", function (ev) {
    ev.preventDefault();
    var btn = $("login-btn");
    btn.disabled = true;
    setStatus("Signing in…");
    api("/api/login", {
      method: "POST",
      body: {
        id: $("login-id").value.trim(),
        password: $("login-password").value,
      },
    })
      .then(function (d) {
        store.set(TOKEN_KEY, d.token);
        setStatus("");
        enterApp(d.user);
      })
      .catch(function (e) {
        setStatus("⚠ " + e.message, "error");
      })
      .then(function () {
        btn.disabled = false;
      });
  });
  $("logout-btn").addEventListener("click", function () {
    api("/api/logout", { method: "POST", body: {} })
      .catch(function () {
        /* ignore */
      })
      .then(function () {
        store.del(TOKEN_KEY);
        SMS.user = null;
        location.hash = "";
        showLogin();
      });
  });
  $("nav").addEventListener("click", function (ev) {
    var b = ev.target.closest("[data-page]");
    if (b) location.hash = "#/" + b.dataset.page;
  });
  $("modal-root").addEventListener("mousedown", function (ev) {
    if (ev.target === $("modal-root")) closeModal();
  });
  document.addEventListener("keydown", function (ev) {
    if (ev.key === "Escape") closeModal();
  });
  window.addEventListener("hashchange", function () {
    route();
  });

  window.addEventListener("load", function () {
    // load = features.js has also registered its pages
    syncThemeIcon();
    var themeBtn = $("theme-toggle");
    if (themeBtn) {
      themeBtn.addEventListener("click", function () {
        var isLight =
          document.documentElement.getAttribute("data-theme") === "light";
        var next = isLight ? "dark" : "light";
        document.documentElement.setAttribute("data-theme", next);
        store.set("sms_theme", next);
        syncThemeIcon();
      });
    }
    var token = store.get(TOKEN_KEY);
    if (!token) {
      checkBackend();
      return;
    }
    api("/api/me")
      .then(function (u) {
        enterApp(u);
      })
      .catch(function (e) {
        store.del(TOKEN_KEY);
        if (e.status === 401) checkBackend();
        else {
          checkBackend();
        }
      });
  });

  // =====================================================================
  //  PAGES
  // =====================================================================
  var ALL = ["ADMIN", "TEACHER", "STUDENT"],
    STAFF = ["ADMIN", "TEACHER"],
    ADMIN = ["ADMIN"];

  // ----- dashboard -----
  SMS.registerPage({
    id: "dashboard",
    title: "Dashboard",
    icon: "🏠",
    group: "Main",
    roles: ALL,
    order: 1,
    render: function (el, ctx) {
      var role = ctx.user.role;
      return api("/api/dashboard").then(function (d) {
        var cards = "";
        if (role === "ADMIN") {
          cards =
            statCard("Students", d.students) +
            statCard("Teachers", d.teachers) +
            statCard("Admins", d.admins) +
            statCard("Subjects", d.subjects) +
            statCard("Grade entries", d.gradeEntries) +
            statCard("Assignments", d.assignments) +
            statCard("Waiting to be graded", d.ungradedSubmissions);
        } else if (role === "TEACHER") {
          cards =
            statCard("My subject", d.subject || "—") +
            statCard("Students", d.students) +
            statCard("Grade entries", d.gradeEntries, d.subject) +
            statCard("Assignments", d.assignments) +
            statCard("Waiting to be graded", d.ungradedSubmissions);
        } else {
          cards =
            statCard(
              "Average",
              num(d.average),
              "across " + d.subjects + " subject(s)",
            ) +
            statCard("GPA", num(d.gpa, 2)) +
            statCard("Class rank", d.rank ? "#" + d.rank.rank : "—") +
            statCard(
              "Attendance",
              d.attendanceRate === null ? "—" : num(d.attendanceRate, 0) + "%",
            ) +
            statCard("Assignments to do", d.pendingAssignments);
        }
        var html =
          '<div class="grid grid-4" style="margin-bottom:20px">' +
          cards +
          "</div>";
        if (role !== "STUDENT") {
          html +=
            '<div class="grid grid-2" style="margin-bottom:20px"><div class="card"><h3>Top students</h3>' +
            '<p class="subtitle" style="margin-bottom:12px">' +
            (role === "TEACHER"
              ? "By your subject only"
              : "By overall average · Top 5") +
            "</p>" +
            table(
              ["Rank", "Student", "Average"],
              (d.top || []).map(function (r) {
                return (
                  "<tr><td>" +
                  rankBadge(r.rank) +
                  '</td><td><div class="student-cell">' +
                  avatarHtml(r, r.name) +
                  "<span>" +
                  esc(r.name) +
                  ' <span class="subtitle">' +
                  esc(r.studentId) +
                  "</span></span></div></td><td>" +
                  num(r.average) +
                  "</td></tr>"
                );
              }),
              "No grades yet.",
            ) +
            "</div>" +
            '<div class="card"><h3>Class statistics</h3><p class="subtitle" style="margin-bottom:12px">Average and pass rate per subject</p>' +
            table(
              ["Subject", "Students", "Average", "Pass"],
              (d.stats || []).map(function (s) {
                return (
                  "<tr><td>" +
                  esc(s.subject) +
                  "</td><td>" +
                  s.count +
                  "</td><td>" +
                  num(s.average) +
                  "</td><td>" +
                  num(s.passRate, 0) +
                  "%</td></tr>"
                );
              }),
              "No grades yet.",
            ) +
            "</div></div>";
        }
        if (role === "ADMIN") {
          var classTop = d.classTop || [];
          html +=
            '<div class="card" style="margin-bottom:20px">' +
            '<div class="toolbar" style="margin-bottom:12px">' +
            '<div><h3>Top 5 students by class</h3>' +
            '<p class="subtitle">Ranking 1 to 5 in each class</p></div>' +
            '<div class="spacer"></div>' +
            (classTop.length
              ? '<select class="input" id="dash-class-filter" style="max-width:200px">' +
                '<option value="">All classes</option>' +
                classTop
                  .map(function (c) {
                    return (
                      '<option value="' +
                      esc(c.className) +
                      '">Class ' +
                      esc(c.className) +
                      "</option>"
                    );
                  })
                  .join("") +
                "</select>"
              : "") +
            "</div>" +
            '<div id="dash-class-top"></div></div>';
        }
        el.innerHTML = html + '<div class="grid grid-2" id="widgets"></div>';
        if (role === "ADMIN") {
          var classTopList = d.classTop || [];
          var classTopEl = el.querySelector("#dash-class-top");
          var classFilterEl = el.querySelector("#dash-class-filter");
          function drawClassTop() {
            var chosen = classFilterEl ? classFilterEl.value : "";
            var shown = chosen
              ? classTopList.filter(function (c) {
                  return c.className === chosen;
                })
              : classTopList;
            if (!shown.length) {
              classTopEl.innerHTML =
                '<div class="empty">No classes yet. Create classes on the Classes page.</div>';
              return;
            }
            classTopEl.innerHTML =
              '<div class="grid grid-2">' +
              shown
                .map(function (c) {
                  return (
                    '<div class="card" style="background:var(--bg-2)">' +
                    '<h3 style="margin-bottom:10px">Class ' +
                    esc(c.className) +
                    ' <span class="subtitle">· Top 1–5</span></h3>' +
                    table(
                      ["Rank", "Student", "Average"],
                      (c.top || []).map(function (r) {
                        return (
                          "<tr><td>" +
                          rankBadge(r.rank) +
                          '</td><td><div class="student-cell">' +
                          avatarHtml(r, r.name) +
                          "<span>" +
                          esc(r.name) +
                          ' <span class="subtitle">' +
                          esc(r.studentId) +
                          "</span></span></div></td><td>" +
                          num(r.average) +
                          "</td></tr>"
                        );
                      }),
                      "No grades in this class yet.",
                    ) +
                    "</div>"
                  );
                })
                .join("") +
              "</div>";
          }
          if (classFilterEl) {
            classFilterEl.addEventListener("change", drawClassTop);
          }
          drawClassTop();
        }
        var box = el.querySelector("#widgets");
        SMS.widgets
          .slice()
          .sort(function (a, b) {
            return (a.order || 50) - (b.order || 50);
          })
          .forEach(function (w) {
            var slot = document.createElement("div");
            slot.className = "card";
            slot.innerHTML =
              '<div class="empty" style="padding:12px">Loading…</div>';
            box.appendChild(slot);
            Promise.resolve()
              .then(function () {
                return w.render(ctx.user);
              })
              .then(function (h) {
                if (h) slot.innerHTML = h;
                else slot.remove();
              })
              .catch(function (e) {
                if (myToken !== renderToken) return;
                slot.innerHTML =
                  '<div class="empty" role="status">Could not load this dashboard section: ' +
                  esc(e && e.message ? e.message : "Request failed.") +
                  '<br><button class="btn btn-secondary btn-sm" type="button" data-retry-dashboard>Retry</button></div>';
                slot
                  .querySelector("[data-retry-dashboard]")
                  .addEventListener("click", function () {
                    SMS.reload();
                  });
              });
          });
      });
    },
  });

  // ----- users (admin) -----
  function userRow(u) {
    return (
      "<tr><td><strong>" +
      esc(u.id) +
      "</strong></td><td>" +
      (u.role === "STUDENT" || u.role === "TEACHER"
        ? '<div class="student-cell">' +
          avatarHtml(u, u.name) +
          "<span>" +
          esc(u.name) +
          "</span></div>"
        : esc(u.name)) +
      "</td><td>" +
      roleBadge(u.role) +
      "</td><td>" +
      esc(u.subject || "—") +
      '</td><td><div class="row-actions">' +
      (u.role === "STUDENT"
        ? '<button class="btn btn-secondary btn-sm" data-act="grades" data-id="' +
          esc(u.id) +
          '">Grades</button>'
        : "") +
      '<button class="btn btn-secondary btn-sm" data-act="edit" data-id="' +
      esc(u.id) +
      '">Edit</button>' +
      '<button class="btn btn-secondary btn-sm" data-act="reset" data-id="' +
      esc(u.id) +
      '">Reset password</button>' +
      '<button class="btn btn-danger btn-sm" data-act="del" data-id="' +
      esc(u.id) +
      '">Delete</button></div></td></tr>'
    );
  }
  SMS.registerPage({
    id: "users",
    title: "Users",
    icon: "👥",
    group: "Manage",
    roles: ADMIN,
    order: 10,
    render: function (el, ctx) {
      var users = [];
      var query = "";
      function draw() {
        var list = users.filter(function (u) {
          return (
            !query ||
            (u.id + " " + u.name + " " + u.role).toLowerCase().indexOf(query) >=
              0
          );
        });
        el.querySelector("#user-table").innerHTML = table(
          ["ID", "Name", "Role", "Subject", ""],
          list.map(userRow),
          "No users found.",
        );
      }
      function load() {
        return api("/api/users").then(function (d) {
          users = d;
          draw();
        });
      }
      el.innerHTML =
        '<div class="toolbar"><input class="input" id="user-search" placeholder="Search by ID, name or role…" style="max-width:320px">' +
        '<div class="spacer"></div><button class="btn btn-primary" data-act="add">+ Add user</button></div><div id="user-table"></div>';
      el.querySelector("#user-search").addEventListener("input", function (e) {
        query = e.target.value.trim().toLowerCase();
        draw();
      });
      function find(id) {
        return users.filter(function (u) {
          return u.id === id;
        })[0];
      }
      bind(el, {
        add: function () {
          openForm({
            title: "Add user",
            submitText: "Create user",
            fields: [
              {
                name: "role",
                label: "Role",
                type: "select",
                options: ["STUDENT", "TEACHER", "ADMIN"],
                value: "STUDENT",
              },
              { name: "name", label: "Full name", required: true },
              {
                name: "subject",
                label: "Subject (teachers only)",
                placeholder: "e.g. Math",
              },
              {
                name: "password",
                label: "Initial password",
                type: "password",
                required: true,
                placeholder: "min 8 chars, letters + digits",
              },
            ],
            onSubmit: function (v) {
              return api("/api/users", { method: "POST", body: v }).then(
                function (r) {
                  toast("Created user " + r.id, "success");
                  return load();
                },
              );
            },
          });
        },
        edit: function (b) {
          var u = find(b.dataset.id);
          openForm({
            title: "Edit " + u.id,
            fields: [
              {
                name: "name",
                label: "Full name",
                value: u.name,
                required: true,
              },
            ].concat(
              u.role === "TEACHER"
                ? [
                    {
                      name: "subject",
                      label: "Subject",
                      value: u.subject || "",
                    },
                  ]
                : [],
            ),
            onSubmit: function (v) {
              return api("/api/users/" + encodeURIComponent(u.id), {
                method: "PUT",
                body: v,
              }).then(function () {
                toast("User updated", "success");
                return load();
              });
            },
          });
        },
        reset: function (b) {
          var id = b.dataset.id;
          openForm({
            title: "Reset password for " + id,
            submitText: "Reset",
            fields: [
              {
                name: "password",
                label: "New password",
                type: "password",
                required: true,
              },
            ],
            onSubmit: function (v) {
              return api(
                "/api/users/" + encodeURIComponent(id) + "/reset-password",
                { method: "POST", body: v },
              ).then(function () {
                toast("Password reset", "success");
              });
            },
          });
        },
        del: function (b) {
          var u = find(b.dataset.id);
          return confirmBox(
            "Delete " +
              u.id +
              " (" +
              u.name +
              ")? Their grades, attendance and submissions are deleted too.",
            "Delete",
          ).then(function (ok) {
            if (!ok) return;
            return api("/api/users/" + encodeURIComponent(u.id), {
              method: "DELETE",
            }).then(function () {
              toast("User deleted", "success");
              return load();
            });
          });
        },
        grades: function (b) {
          SMS.go("grades", "student=" + encodeURIComponent(b.dataset.id));
        },
      });
      return load();
    },
  });

  // ----- students list (teacher) -----
  SMS.registerPage({
    id: "students",
    title: "Students",
    icon: "🎓",
    group: "Academics",
    roles: ["TEACHER"],
    order: 10,
    render: function (el) {
      var students = [],
        query = "";
      function draw() {
        var list = students.filter(function (u) {
          return (
            !query || (u.id + " " + u.name).toLowerCase().indexOf(query) >= 0
          );
        });
        el.querySelector("#st-table").innerHTML = table(
          ["ID", "Name", ""],
          list.map(function (u) {
            return (
              "<tr><td><strong>" +
              esc(u.id) +
              '</strong></td><td><div class="student-cell">' +
              avatarHtml(u, u.name) +
              "<span>" +
              esc(u.name) +
              '</span></div></td><td><div class="row-actions">' +
              '<button class="btn btn-secondary btn-sm" data-act="grades" data-id="' +
              esc(u.id) +
              '">Grades</button></div></td></tr>'
            );
          }),
          "No students found.",
        );
      }
      el.innerHTML =
        '<div class="toolbar"><input class="input" id="st-search" placeholder="Search student…" style="max-width:320px"></div><div id="st-table"></div>';
      el.querySelector("#st-search").addEventListener("input", function (e) {
        query = e.target.value.trim().toLowerCase();
        draw();
      });
      bind(el, {
        grades: function (b) {
          SMS.go("grades", "student=" + encodeURIComponent(b.dataset.id));
        },
      });
      return api("/api/users").then(function (d) {
        students = d.filter(function (u) {
          return u.role === "STUDENT";
        });
        draw();
      });
    },
  });

  // ----- subjects (admin) -----
  SMS.registerPage({
    id: "subjects",
    title: "Subjects",
    icon: "📚",
    group: "Manage",
    roles: ADMIN,
    order: 20,
    render: function (el) {
      function load() {
        return api("/api/subjects").then(function (list) {
          el.querySelector("#sub-table").innerHTML = table(
            ["Subject", "Credits", ""],
            list.map(function (s) {
              return (
                "<tr><td><strong>" +
                esc(s.name) +
                "</strong></td><td>" +
                num(s.credits) +
                '</td><td><div class="row-actions">' +
                '<button class="btn btn-secondary btn-sm" data-act="edit" data-name="' +
                esc(s.name) +
                '" data-credits="' +
                esc(s.credits) +
                '">Change credits</button></div></td></tr>'
              );
            }),
            "No subjects yet. Subjects appear when a teacher is added or a grade is entered.",
          );
        });
      }
      el.innerHTML =
        '<div class="toolbar"><p class="subtitle">Credits decide how much a subject counts in the GPA.</p><div class="spacer"></div>' +
        '<button class="btn btn-primary" data-act="add">+ Add subject</button></div><div id="sub-table"></div>';
      function form(name, credits) {
        openForm({
          title: name ? "Credits for " + name : "Add subject",
          fields: [
            {
              name: "name",
              label: "Subject name",
              value: name || "",
              required: true,
              readonly: !!name,
            },
            {
              name: "credits",
              label: "Credits",
              type: "number",
              step: "0.5",
              min: 0.5,
              max: 20,
              value: credits || 1,
              required: true,
            },
          ],
          onSubmit: function (v) {
            return api("/api/subjects", {
              method: "PUT",
              body: { name: v.name, credits: Number(v.credits) },
            }).then(function () {
              toast("Saved", "success");
              return load();
            });
          },
        });
      }
      bind(el, {
        add: function () {
          form();
        },
        edit: function (b) {
          form(b.dataset.name, b.dataset.credits);
        },
      });
      return load();
    },
  });

  // ----- grades -----
  SMS.registerPage({
    id: "grades",
    title: "Grades",
    icon: "📝",
    group: "Academics",
    roles: ALL,
    order: 20,
    render: function (el, ctx) {
      var user = ctx.user,
        canEdit = user.role !== "STUDENT";
      var sid = canEdit ? ctx.params.get("student") || "" : user.id;
      var students = [],
        classes = [],
        selectedClass = "",
        subjectNames = [];

      function classOf(s) {
        return (s && s.className) || "";
      }
      function classSort(a, b) {
        var na = (a.match(/^\d+/) || [null])[0];
        var nb = (b.match(/^\d+/) || [null])[0];
        if (na !== null && nb !== null && Number(na) !== Number(nb))
          return Number(na) - Number(nb);
        if (na !== null && nb === null) return -1;
        if (na === null && nb !== null) return 1;
        return a.localeCompare(b);
      }
      function classList() {
        var seen = {};
        var names = [];
        classes.forEach(function (c) {
          if (c && c.name && !seen[c.name]) {
            seen[c.name] = true;
            names.push(c.name);
          }
        });
        students.forEach(function (s) {
          var cn = classOf(s);
          if (cn && !seen[cn]) {
            seen[cn] = true;
            names.push(cn);
          }
        });
        names.sort(classSort);
        return names;
      }
      function studentsInClass(cls) {
        if (!cls) return students;
        if (cls === "__NONE__") {
          return students.filter(function (s) {
            return !classOf(s);
          });
        }
        return students.filter(function (s) {
          return classOf(s) === cls;
        });
      }
      function studentOptionsHtml() {
        var filtered = studentsInClass(selectedClass);
        if (!filtered.length) {
          return '<option value="">— no students in this class —</option>';
        }
        if (selectedClass) {
          return (
            '<option value="">— choose a student —</option>' +
            filtered
              .map(function (s) {
                return (
                  '<option value="' +
                  esc(s.id) +
                  '"' +
                  (s.id === sid ? " selected" : "") +
                  ">" +
                  esc(s.id + " · " + s.name) +
                  "</option>"
                );
              })
              .join("")
          );
        }
        var groups = {};
        var none = [];
        filtered.forEach(function (s) {
          var cn = classOf(s);
          if (cn) {
            (groups[cn] = groups[cn] || []).push(s);
          } else {
            none.push(s);
          }
        });
        var groupNames = Object.keys(groups).sort(classSort);
        if (!groupNames.length) {
          return (
            '<option value="">— choose a student —</option>' +
            filtered
              .map(function (s) {
                return (
                  '<option value="' +
                  esc(s.id) +
                  '"' +
                  (s.id === sid ? " selected" : "") +
                  ">" +
                  esc(s.id + " · " + s.name) +
                  "</option>"
                );
              })
              .join("")
          );
        }
        var html = '<option value="">— choose a student —</option>';
        groupNames.forEach(function (cn) {
          html +=
            '<optgroup label="Class ' +
            esc(cn) +
            '">' +
            groups[cn]
              .map(function (s) {
                return (
                  '<option value="' +
                  esc(s.id) +
                  '"' +
                  (s.id === sid ? " selected" : "") +
                  ">" +
                  esc(s.id + " · " + s.name) +
                  "</option>"
                );
              })
              .join("") +
            "</optgroup>";
        });
        if (none.length) {
          html +=
            '<optgroup label="No class">' +
            none
              .map(function (s) {
                return (
                  '<option value="' +
                  esc(s.id) +
                  '"' +
                  (s.id === sid ? " selected" : "") +
                  ">" +
                  esc(s.id + " · " + s.name) +
                  "</option>"
                );
              })
              .join("") +
            "</optgroup>";
        }
        return html;
      }
      function pickerHtml() {
        var names = classList();
        var hasUnassigned = students.some(function (s) {
          return !classOf(s);
        });
        var classSelect = "";
        if (names.length) {
          classSelect =
            '<label class="subtitle">Class</label><select class="input" id="st-class" style="max-width:200px">' +
            '<option value="">All classes</option>' +
            names
              .map(function (cn) {
                var count = students.filter(function (s) {
                  return classOf(s) === cn;
                }).length;
                return (
                  '<option value="' +
                  esc(cn) +
                  '"' +
                  (cn === selectedClass ? " selected" : "") +
                  ">" +
                  esc("Class " + cn + " (" + count + ")") +
                  "</option>"
                );
              })
              .join("") +
            (hasUnassigned
              ? '<option value="__NONE__"' +
                (selectedClass === "__NONE__" ? " selected" : "") +
                ">No class (" +
                students.filter(function (s) {
                  return !classOf(s);
                }).length +
                ")</option>"
              : "") +
            "</select>";
        }
        return (
          '<div class="toolbar">' +
          classSelect +
          '<label class="subtitle">Student</label><select class="input" id="st-pick" style="max-width:360px">' +
          studentOptionsHtml() +
          '</select><div class="spacer"></div>' +
          '<button class="btn btn-secondary" data-act="exportcsv">⬇ Export CSV</button>' +
          '</div><div id="grade-body"></div>'
        );
      }
      function loadGrades() {
        var body = el.querySelector("#grade-body");
        if (!sid) {
          body.innerHTML =
            '<div class="empty">Choose a student to see and edit grades.</div>';
          return Promise.resolve();
        }
        body.innerHTML = '<div class="empty">Loading…</div>';
        return api("/api/students/" + encodeURIComponent(sid) + "/grades").then(
          function (d) {
            var html =
              '<div class="toolbar"><div class="student-cell">' +
              avatarHtml(d.student, d.student.name, 40) +
              '<h3 style="font-size:16px">' +
              esc(d.student.name) +
              ' <span class="subtitle">' +
              esc(d.student.id) +
              "</span>" +
              (d.student.className
                ? ' <span class="badge badge-muted">Class ' +
                  esc(d.student.className) +
                  "</span>"
                : "") +
              '</h3></div><div class="spacer"></div>' +
              '<button class="btn btn-secondary" data-act="transcript">Transcript</button>' +
              '<button class="btn btn-secondary" data-act="studentcsv">⬇ Download CSV</button>' +
              (canEdit
                ? '<button class="btn btn-primary" data-act="add">+ Add grade</button>'
                : "") +
              "</div>";
            html +=
              '<div class="grid grid-3" style="margin-bottom:20px">' +
              statCard("Average", num(d.average)) +
              statCard("GPA", num(d.gpa, 2)) +
              statCard("Credits", num(d.credits)) +
              "</div>";
            if (!d.subjects.length)
              html +=
                '<div class="card"><div class="empty">No grades yet.</div></div>';
            d.subjects.forEach(function (s) {
              var comps = d.components.filter(function (c) {
                return c.subject.toLowerCase() === s.subject.toLowerCase();
              });
              html +=
                '<div class="card" style="margin-bottom:14px"><div class="toolbar" style="margin-bottom:8px"><h3>' +
                esc(s.subject) +
                "</h3>" +
                letterBadge(s.letter) +
                resultBadge(s.result) +
                '<span class="subtitle">score ' +
                num(s.score) +
                " · credits " +
                num(s.credits) +
                "</span>" +
                '<div class="spacer"></div>' +
                (canEdit
                  ? '<button class="btn btn-danger btn-sm" data-act="delsubject" data-subject="' +
                    esc(s.subject) +
                    '">Delete all</button>'
                  : "") +
                "</div>" +
                '<div class="bar-wrap" style="margin-bottom:12px"><div class="bar" style="width:' +
                Math.max(0, Math.min(100, s.score)) +
                '%"></div></div>' +
                table(
                  ["Component", "Score", "Weight", "Comment"].concat(
                    canEdit ? [""] : [],
                  ),
                  comps.map(function (c) {
                    return (
                      "<tr><td>" +
                      esc(c.componentName) +
                      "</td><td>" +
                      num(c.score) +
                      "</td><td>" +
                      num(c.weight) +
                      "</td><td>" +
                      esc(c.comment || "") +
                      "</td>" +
                      (canEdit
                        ? '<td><div class="row-actions"><button class="btn btn-secondary btn-sm" data-act="edit" data-subject="' +
                          esc(c.subject) +
                          '" data-comp="' +
                          esc(c.componentName) +
                          '" data-score="' +
                          esc(c.score) +
                          '" data-weight="' +
                          esc(c.weight) +
                          '" data-comment="' +
                          esc(c.comment || "") +
                          '">Edit</button>' +
                          '<button class="btn btn-danger btn-sm" data-act="delcomp" data-subject="' +
                          esc(c.subject) +
                          '" data-comp="' +
                          esc(c.componentName) +
                          '">Delete</button></div></td>'
                        : "") +
                      "</tr>"
                    );
                  }),
                ) +
                "</div>";
            });
            body.innerHTML = html;
          },
        );
      }
      function gradeForm(v) {
        var isEdit = !!v;
        var subjectField =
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
                value: isEdit ? v.subject : "",
                required: true,
                readonly: isEdit,
                list: subjectNames,
              };
        openForm({
          title: isEdit ? "Edit " + v.comp : "Add grade",
          subtitle: "Student " + sid,
          fields: [
            subjectField,
            {
              name: "component",
              label: "Component (Quiz 1, Midterm, Final…)",
              value: isEdit ? v.comp : "",
              required: true,
              readonly: isEdit,
            },
            {
              name: "score",
              label: "Score (0–100)",
              type: "number",
              step: "0.1",
              min: 0,
              max: 100,
              value: isEdit ? v.score : "",
              required: true,
            },
            {
              name: "weight",
              label: "Weight",
              type: "number",
              step: "0.1",
              min: 0.1,
              max: 100,
              value: isEdit ? v.weight : 1,
              required: true,
            },
            {
              name: "comment",
              label: "Comment (optional)",
              value: isEdit ? v.comment : "",
            },
          ],
          onSubmit: function (f) {
            return api("/api/grades", {
              method: isEdit ? "PUT" : "POST",
              body: {
                studentId: sid,
                subject: f.subject,
                component: f.component,
                score: Number(f.score),
                weight: Number(f.weight),
                comment: f.comment,
              },
            }).then(function () {
              toast("Grade saved", "success");
              return loadGrades();
            });
          },
        });
      }
      function delUrl(subject, comp) {
        return (
          "/api/grades?studentId=" +
          encodeURIComponent(sid) +
          "&subject=" +
          encodeURIComponent(subject) +
          (comp ? "&component=" + encodeURIComponent(comp) : "")
        );
      }
      bind(el, {
        add: function () {
          gradeForm(null);
        },
        edit: function (b) {
          gradeForm({
            subject: b.dataset.subject,
            comp: b.dataset.comp,
            score: b.dataset.score,
            weight: b.dataset.weight,
            comment: b.dataset.comment,
          });
        },
        delcomp: function (b) {
          return confirmBox(
            'Delete "' + b.dataset.comp + '" in ' + b.dataset.subject + "?",
            "Delete",
          ).then(function (ok) {
            if (ok)
              return api(delUrl(b.dataset.subject, b.dataset.comp), {
                method: "DELETE",
              }).then(function () {
                toast("Deleted", "success");
                return loadGrades();
              });
          });
        },
        delsubject: function (b) {
          return confirmBox(
            "Delete ALL grades of " + b.dataset.subject + " for " + sid + "?",
            "Delete all",
          ).then(function (ok) {
            if (ok)
              return api(delUrl(b.dataset.subject, ""), {
                method: "DELETE",
              }).then(function () {
                toast("Deleted", "success");
                return loadGrades();
              });
          });
        },
        exportcsv: function () {
          var q = selectedClass
            ? "?class=" + encodeURIComponent(selectedClass)
            : "";
          var fname = selectedClass
            ? "grades_" +
              (selectedClass === "__NONE__" ? "no_class" : selectedClass) +
              ".csv"
            : "grades.csv";
          return download("/api/export/grades.csv" + q, fname);
        },
        studentcsv: function () {
          if (!sid) return;
          return download(
            "/api/students/" + encodeURIComponent(sid) + "/grades.csv",
            "grades_" + sid + ".csv",
          );
        },
        transcript: function () {
          return api(
            "/api/students/" + encodeURIComponent(sid) + "/transcript",
          ).then(function (d) {
            var m = openModal(
              '<h2 style="margin-bottom:12px">Transcript</h2><div class="transcript">' +
                esc(d.text) +
                "</div>" +
                '<div class="modal-actions"><button class="btn btn-secondary" data-close>Close</button></div>',
            );
            m.querySelector("[data-close]").onclick = closeModal;
          });
        },
      });

      if (!canEdit) {
        el.innerHTML = '<div id="grade-body"></div>';
        return loadGrades();
      }
      return Promise.all([
        api("/api/users"),
        api("/api/subjects"),
        api("/api/classes").catch(function () {
          return [];
        }),
      ]).then(function (r) {
        students = r[0].filter(function (u) {
          return u.role === "STUDENT";
        });
        subjectNames = r[1].map(function (s) {
          return s.name;
        });
        classes = r[2] || [];
        if (sid) {
          var current = students.filter(function (s) {
            return s.id === sid;
          })[0];
          if (current) selectedClass = classOf(current) || "";
        }
        el.innerHTML = pickerHtml();
        var classSel = el.querySelector("#st-class");
        var pickSel = el.querySelector("#st-pick");
        function syncUrl() {
          history.replaceState(
            null,
            "",
            "#/grades" + (sid ? "?student=" + encodeURIComponent(sid) : ""),
          );
        }
        if (classSel) {
          classSel.addEventListener("change", function (e) {
            selectedClass = e.target.value;
            var filtered = studentsInClass(selectedClass);
            var stillThere = filtered.some(function (s) {
              return s.id === sid;
            });
            if (!stillThere) {
              sid = filtered.length ? filtered[0].id : "";
              syncUrl();
            }
            pickSel.innerHTML = studentOptionsHtml();
            pickSel.value = sid;
            loadGrades();
          });
        }
        pickSel.addEventListener("change", function (e) {
          sid = e.target.value;
          syncUrl();
          loadGrades();
        });
        return loadGrades();
      });
    },
  });

  // ----- leaderboard -----
  SMS.registerPage({
    id: "leaderboard",
    title: "Leaderboard",
    icon: "🏆",
    group: "Academics",
    roles: ALL,
    order: 30,
    render: function (el, ctx) {
      var isStudent = ctx.user.role === "STUDENT";
      return Promise.all([
        api("/api/leaderboard"),
        isStudent ? api("/api/my-rank") : Promise.resolve(null),
      ]).then(function (r) {
        var d = r[0],
          mine = r[1] && r[1].rank;
        var html = "";
        if (isStudent) {
          html +=
            '<div class="grid grid-3" style="margin-bottom:20px">' +
            statCard(
              "My rank",
              mine ? "#" + mine.rank : "—",
              mine ? "average " + num(mine.average) : "No grades yet",
            ) +
            "</div>";
        }
        html +=
          '<p class="subtitle" style="margin-bottom:12px">' +
          (d.limited
            ? "Top 5 of the class."
            : ctx.user.role === "TEACHER"
              ? "Ranked by your subject only."
              : "All students ranked by overall average.") +
          "</p>";
        html += table(
          ["Rank", "Student", "Average", "GPA", "Subjects"],
          d.entries.map(function (e) {
            return (
              "<tr><td>" +
              rankBadge(e.rank) +
              '</td><td><div class="student-cell">' +
              avatarHtml(e, e.name) +
              "<span>" +
              esc(e.name) +
              ' <span class="subtitle">' +
              esc(e.studentId) +
              "</span></span></div></td><td>" +
              num(e.average) +
              '<div class="bar-wrap"><div class="bar" style="width:' +
              Math.max(0, Math.min(100, e.average)) +
              '%"></div></div></td><td>' +
              num(e.gpa, 2) +
              "</td><td>" +
              e.subjectCount +
              "</td></tr>"
            );
          }),
          "No grades in the class yet.",
        );
        el.innerHTML = html;
      });
    },
  });

  // ----- reports (admin + teacher) -----
  SMS.registerPage({
    id: "reports",
    title: "Reports",
    icon: "📊",
    group: "Academics",
    roles: STAFF,
    order: 40,
    render: function (el, ctx) {
      var isAdmin = ctx.user.role === "ADMIN";
      return Promise.all([
        api("/api/stats"),
        api("/api/honor-roll"),
        api("/api/failing"),
        api("/api/classes").catch(function () {
          return [];
        }),
      ]).then(function (r) {
        var classes = r[3] || [];
        var html =
          '<div class="toolbar">' +
          (classes.length
            ? '<label class="subtitle">Export class</label>' +
              '<select class="input" id="rep-class" style="max-width:190px">' +
              '<option value="">All classes</option>' +
              classes
                .map(function (c) {
                  return (
                    '<option value="' +
                    esc(c.name) +
                    '">Class ' +
                    esc(c.name) +
                    "</option>"
                  );
                })
                .join("") +
              '<option value="__NONE__">No class</option>' +
              "</select>"
            : "") +
          '<div class="spacer"></div>' +
          '<button class="btn btn-secondary" data-act="csv">⬇ Export scores (CSV)</button>' +
          '<button class="btn btn-secondary" data-act="summary">⬇ Export summary (CSV)</button>' +
          (isAdmin
            ? '<button class="btn btn-secondary" data-act="backup">⬇ Backup (SQL)</button>'
            : "") +
          "</div>";
        html +=
          '<div class="card" style="margin-bottom:16px"><h3 style="margin-bottom:12px">Class statistics</h3>' +
          table(
            [
              "Subject",
              "Students",
              "Average",
              "Median",
              "Std dev",
              "Min",
              "Max",
              "Pass rate",
            ],
            r[0].map(function (s) {
              return (
                "<tr><td>" +
                esc(s.subject) +
                "</td><td>" +
                s.count +
                "</td><td>" +
                num(s.average) +
                "</td><td>" +
                num(s.median) +
                "</td><td>" +
                num(s.stdDev, 2) +
                "</td><td>" +
                num(s.min) +
                "</td><td>" +
                num(s.max) +
                "</td><td>" +
                num(s.passRate, 0) +
                "%</td></tr>"
              );
            }),
            "No grades yet.",
          ) +
          "</div>";
        html +=
          '<div class="grid grid-2"><div class="card"><h3 style="margin-bottom:12px">Honor roll</h3>' +
          table(
            ["Rank", "Student", "Average", ""],
            r[1].map(function (e) {
              return (
                "<tr><td>" +
                rankBadge(e.rank) +
                '</td><td><div class="student-cell">' +
                avatarHtml(e, e.name) +
                "<span>" +
                esc(e.name) +
                "</span></div></td><td>" +
                num(e.average) +
                "</td><td>" +
                (e.deansList
                  ? '<span class="badge badge-b">Dean\'s List</span>'
                  : "") +
                "</td></tr>"
              );
            }),
            "Nobody on the honor roll yet.",
          ) +
          "</div>" +
          '<div class="card"><h3 style="margin-bottom:12px">Failing at least one subject</h3>' +
          table(
            ["Student", "Average"],
            r[2].map(function (e) {
              return (
                '<tr><td><div class="student-cell">' +
                avatarHtml(e, e.name) +
                "<span>" +
                esc(e.name) +
                ' <span class="subtitle">' +
                esc(e.studentId) +
                "</span></span></div></td><td>" +
                num(e.average) +
                "</td></tr>"
              );
            }),
            "No failing students 🎉",
          ) +
          "</div></div>";
        el.innerHTML = html;
        bind(el, {
          csv: function () {
            var clsSel = el.querySelector("#rep-class");
            var cls = clsSel ? clsSel.value : "";
            var q = cls ? "?class=" + encodeURIComponent(cls) : "";
            var fname = cls
              ? "grades_" + (cls === "__NONE__" ? "no_class" : cls) + ".csv"
              : "grades.csv";
            return download("/api/export/grades.csv" + q, fname);
          },
          summary: function () {
            var clsSel = el.querySelector("#rep-class");
            var cls = clsSel ? clsSel.value : "";
            var q = cls ? "?class=" + encodeURIComponent(cls) : "";
            var fname = cls
              ? "scores_summary_" +
                (cls === "__NONE__" ? "no_class" : cls) +
                ".csv"
              : "scores_summary.csv";
            return download("/api/export/summary.csv" + q, fname);
          },
          backup: function () {
            return download("/api/backup", "school_backup.sql");
          },
        });
      });
    },
  });

  // ----- audit log (admin) -----
  SMS.registerPage({
    id: "audit",
    title: "Audit log",
    icon: "🕵",
    group: "Manage",
    roles: ADMIN,
    order: 30,
    render: function (el) {
      function load() {
        return api("/api/audit?limit=100").then(function (d) {
          el.querySelector("#audit-box").innerHTML = d.lines.length
            ? '<div class="transcript">' + esc(d.lines.join("\n")) + "</div>"
            : '<div class="empty">No activity yet.</div>';
        });
      }
      el.innerHTML =
        '<div class="toolbar"><p class="subtitle">Latest 100 actions</p><div class="spacer"></div><button class="btn btn-secondary" data-act="refresh">Refresh</button></div><div id="audit-box"></div>';
      bind(el, { refresh: load });
      return load();
    },
  });

  // ----- settings (everyone) -----
  SMS.registerPage({
    id: "settings",
    title: "Settings",
    icon: "⚙",
    group: "Main",
    roles: ALL,
    order: 90,
    render: function (el, ctx) {
      el.innerHTML =
        '<div class="card" style="max-width:460px"><h3 style="margin-bottom:4px">My account</h3><p class="subtitle" style="margin-bottom:16px">' +
        esc(ctx.user.name) +
        " · " +
        esc(ctx.user.id) +
        " · " +
        esc(ctx.user.role) +
        (ctx.user.subject ? " · " + esc(ctx.user.subject) : "") +
        '</p><button class="btn btn-primary" data-act="pw">Change password</button></div>';
      bind(el, {
        pw: function () {
          openForm({
            title: "Change password",
            submitText: "Change",
            fields: [
              {
                name: "oldPassword",
                label: "Current password",
                type: "password",
                required: true,
              },
              {
                name: "newPassword",
                label: "New password",
                type: "password",
                required: true,
                placeholder: "min 8 chars, letters + digits",
              },
            ],
            onSubmit: function (v) {
              return api("/api/me/password", { method: "POST", body: v }).then(
                function () {
                  toast("Password changed", "success");
                },
              );
            },
          });
        },
      });
    },
  });
})();
