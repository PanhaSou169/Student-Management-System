/* =====================================================================
   features.js  -  extra pages built on top of app.js
     • Attendance     (teacher/admin take it, student views own)
     • Assignments    (teacher creates + grades, student submits)
     • Announcements  (admin/teacher post, everyone reads)
     • Dashboard widgets
   To add another feature: copy one block below, change the id/title/api paths.
   ===================================================================== */
(function () {
  'use strict';
  var S = window.SMS;
  if (!S) { console.error('features.js: app.js did not load'); return; }
  var esc = S.esc, api = S.api, num = S.num, table = S.table, bind = S.bind, toast = S.toast;
  var ALL = ['ADMIN', 'TEACHER', 'STUDENT'], STAFF = ['ADMIN', 'TEACHER'];

  function statusBadge(st) {
    var cls = { PRESENT: 'pass', LATE: 'c', EXCUSED: 'b', ABSENT: 'fail' }[st] || 'muted';
    return '<span class="badge badge-' + cls + '">' + esc(st || '—') + '</span>';
  }
  function fmtDay(s) { return s ? esc(s) : 'no deadline'; }

  // =====================================================================
  //  ATTENDANCE
  // =====================================================================
  S.registerPage({
    id: 'attendance', title: 'Attendance', icon: '🗓', group: 'Academics', roles: ALL, order: 50,
    render: function (el, ctx) {
      var user = ctx.user;
      if (user.role === 'STUDENT') return renderStudent(el, user);
      return renderStaff(el, user);
    }
  });

  function renderStudent(el, user) {
    return api('/api/students/' + encodeURIComponent(user.id) + '/attendance').then(function (d) {
      var html = '<div class="grid grid-3" style="margin-bottom:20px">' +
        S.statCard('Overall attendance', d.overallRate === null ? '—' : num(d.overallRate, 0) + '%', 'present + late, excused days not counted') + '</div>';
      html += '<div class="card" style="margin-bottom:16px"><h3 style="margin-bottom:12px">By subject</h3>' +
        table(['Subject', 'Present', 'Late', 'Absent', 'Excused', 'Rate'], d.summary.map(function (s) {
          return '<tr><td>' + esc(s.subject) + '</td><td>' + s.present + '</td><td>' + s.late + '</td><td>' + s.absent + '</td><td>' + s.excused +
            '</td><td>' + (s.rate === null ? '—' : num(s.rate, 0) + '%') + '</td></tr>';
        }), 'No attendance recorded yet.') + '</div>';
      html += '<div class="card"><h3 style="margin-bottom:12px">Recent days</h3>' +
        table(['Date', 'Subject', 'Status', 'Note'], d.records.map(function (r) {
          return '<tr><td>' + esc(r.date) + '</td><td>' + esc(r.subject) + '</td><td>' + statusBadge(r.status) + '</td><td>' + esc(r.note || '') + '</td></tr>';
        }), 'Nothing yet.') + '</div>';
      el.innerHTML = html;
    });
  }

  function renderStaff(el, user) {
    var isTeacher = user.role === 'TEACHER';
    return (isTeacher ? Promise.resolve([{ name: user.subject }]) : api('/api/subjects')).then(function (subjects) {
      if (!subjects.length) { el.innerHTML = '<div class="empty">Add a subject first (Subjects page, or add a teacher with a subject).</div>'; return; }
      el.innerHTML = '<div class="toolbar"><label class="subtitle">Subject</label>' +
        (isTeacher ? '<strong>' + esc(user.subject) + '</strong>' :
          '<select class="input" id="att-subject" style="max-width:220px">' + subjects.map(function (s) { return '<option>' + esc(s.name) + '</option>'; }).join('') + '</select>') +
        '<label class="subtitle">Date</label><input class="input" id="att-date" type="date" value="' + S.todayStr() + '" style="max-width:180px">' +
        '<div class="spacer"></div><button class="btn btn-secondary" data-act="allpresent">Mark all present</button>' +
        '<button class="btn btn-primary" data-act="save">Save attendance</button></div><div id="att-body"></div>';

      var subj = function () { return isTeacher ? user.subject : el.querySelector('#att-subject').value; };
      var date = function () { return el.querySelector('#att-date').value; };

      function load() {
        var body = el.querySelector('#att-body');
        if (!date()) { body.innerHTML = '<div class="empty">Pick a date.</div>'; return Promise.resolve(); }
        return api('/api/attendance?subject=' + encodeURIComponent(subj()) + '&date=' + encodeURIComponent(date())).then(function (rows) {
          body.innerHTML = table(['Student', 'Status', 'Note'], rows.map(function (r) {
            return '<tr data-sid="' + esc(r.studentId) + '"><td><strong>' + esc(r.studentId) + '</strong> ' + esc(r.name) + '</td><td>' +
              '<select class="input att-status" style="max-width:150px"><option value="">— not marked —</option>' +
              ['PRESENT', 'LATE', 'ABSENT', 'EXCUSED'].map(function (st) { return '<option' + (r.status === st ? ' selected' : '') + '>' + st + '</option>'; }).join('') +
              '</select></td><td><input class="input att-note" maxlength="200" value="' + esc(r.note || '') + '" placeholder="optional"></td></tr>';
          }), 'No students registered yet.');
        });
      }
      el.querySelector('#att-date').addEventListener('change', load);
      var sel = el.querySelector('#att-subject');
      if (sel) sel.addEventListener('change', load);

      bind(el, {
        allpresent: function () { el.querySelectorAll('.att-status').forEach(function (s) { s.value = 'PRESENT'; }); },
        save: function () {
          var records = Array.prototype.map.call(el.querySelectorAll('#att-body tbody tr'), function (tr) {
            return { studentId: tr.dataset.sid, status: tr.querySelector('.att-status').value, note: tr.querySelector('.att-note').value };
          });
          return api('/api/attendance', { method: 'POST', body: { subject: subj(), date: date(), records: records } }).then(function (r) {
            toast('Attendance saved (' + r.saved + ' students)', 'success');
          });
        }
      });
      return load();
    });
  }

  // =====================================================================
  //  ASSIGNMENTS
  // =====================================================================
  S.registerPage({
    id: 'assignments', title: 'Assignments', icon: '📋', group: 'Academics', roles: ALL, order: 60,
    render: function (el, ctx) {
      var user = ctx.user, isStaff = user.role !== 'STUDENT', list = [], subjectNames = [];

      function card(a) {
        var h = '<div class="card post" style="margin-bottom:14px"><div class="toolbar" style="margin-bottom:0"><h3>' + esc(a.title) + '</h3>' +
          '<span class="badge badge-muted">' + esc(a.subject) + '</span><div class="spacer"></div>';
        if (isStaff) {
          h += '<span class="subtitle">' + a.submissionCount + ' submitted · ' + a.ungradedCount + ' to grade</span>' +
            '<button class="btn btn-secondary btn-sm" data-act="subs" data-id="' + a.id + '">Submissions</button>' +
            '<button class="btn btn-secondary btn-sm" data-act="edit" data-id="' + a.id + '">Edit</button>' +
            '<button class="btn btn-danger btn-sm" data-act="del" data-id="' + a.id + '">Delete</button>';
        } else {
          var m = a.mySubmission;
          if (m && m.score !== null) h += '<span class="badge badge-pass">Graded ' + num(m.score) + ' / ' + num(a.maxScore, 0) + '</span>';
          else if (m) h += '<span class="badge badge-b">Submitted' + (m.late ? ' (late)' : '') + '</span>' +
            '<button class="btn btn-secondary btn-sm" data-act="submit" data-id="' + a.id + '">Edit answer</button>';
          else h += (a.overdue ? '<span class="badge badge-fail">Overdue</span>' : '<span class="badge badge-c">To do</span>') +
            '<button class="btn btn-primary btn-sm" data-act="submit" data-id="' + a.id + '">Submit</button>';
        }
        h += '</div><p class="subtitle" style="margin-top:4px">Due: ' + fmtDay(a.dueDate) + ' · max ' + num(a.maxScore, 0) + ' points</p>';
        if (a.description) h += '<p>' + esc(a.description) + '</p>';
        if (!isStaff && a.mySubmission && a.mySubmission.feedback) h += '<p class="subtitle" style="margin-top:8px">Teacher feedback: ' + esc(a.mySubmission.feedback) + '</p>';
        return h + '</div>';
      }
      function draw() {
        el.querySelector('#asg-list').innerHTML = list.length ? list.map(card).join('') : '<div class="empty">No assignments yet.</div>';
      }
      function load() { return api('/api/assignments').then(function (d) { list = d; draw(); }); }
      function find(id) { return list.filter(function (a) { return String(a.id) === String(id); })[0]; }

      function assignmentForm(a) {
        var fields = [];
        if (!a) {
          fields.push(user.role === 'TEACHER'
            ? { name: 'subject', label: 'Subject', value: user.subject, readonly: true }
            : { name: 'subject', label: 'Subject', required: true, list: subjectNames });
        }
        fields.push({ name: 'title', label: 'Title', value: a ? a.title : '', required: true },
          { name: 'description', label: 'Instructions', type: 'textarea', value: a ? a.description : '' },
          { name: 'dueDate', label: 'Due date', type: 'date', value: a ? a.dueDate : '' },
          { name: 'maxScore', label: 'Max score', type: 'number', min: 1, max: 1000, step: '0.5', value: a ? a.maxScore : 100, required: true });
        S.openForm({
          title: a ? 'Edit assignment' : 'New assignment', fields: fields,
          onSubmit: function (v) {
            v.maxScore = Number(v.maxScore);
            return api(a ? '/api/assignments/' + a.id : '/api/assignments', { method: a ? 'PUT' : 'POST', body: v })
              .then(function () { toast('Saved', 'success'); return load(); });
          }
        });
      }

      function showSubmissions(id) {
        return api('/api/assignments/' + id + '/submissions').then(function (d) {
          var a = d.assignment;
          var m = S.openModal('<h2>' + esc(a.title) + '</h2><p class="subtitle">' + esc(a.subject) + ' · max ' + num(a.maxScore, 0) + ' · due ' + fmtDay(a.dueDate) + '</p>' +
            table(['Student', 'Status', 'Score', 'Answer', ''], d.submissions.map(function (s) {
              return '<tr><td><strong>' + esc(s.studentId) + '</strong> ' + esc(s.name) + '</td><td>' +
                (s.submitted ? '<span class="badge badge-b">Submitted</span>' + (s.late ? ' <span class="badge badge-fail">late</span>' : '') : '<span class="badge badge-muted">Missing</span>') +
                '</td><td>' + (s.score === null ? '—' : num(s.score)) + '</td><td>' +
                (s.submitted ? '<details><summary>Read</summary><pre>' + esc(s.content) + '</pre>' + (s.feedback ? '<pre>Feedback: ' + esc(s.feedback) + '</pre>' : '') + '</details>' : '') +
                '</td><td>' + (s.submitted ? '<button class="btn btn-primary btn-sm" data-sid="' + esc(s.studentId) + '" data-score="' + (s.score === null ? '' : s.score) +
                  '" data-fb="' + esc(s.feedback || '') + '">Grade</button>' : '') + '</td></tr>';
            }), 'No students registered yet.') +
            '<div class="modal-actions"><button class="btn btn-secondary" data-close>Close</button></div>', { wide: true });
          m.querySelector('[data-close]').onclick = S.closeModal;
          m.querySelectorAll('button[data-sid]').forEach(function (b) {
            b.onclick = function () {
              S.openForm({
                title: 'Grade ' + b.dataset.sid, subtitle: 'Out of ' + num(a.maxScore, 0),
                fields: [{ name: 'score', label: 'Score', type: 'number', step: '0.5', min: 0, max: a.maxScore, value: b.dataset.score, required: true },
                  { name: 'feedback', label: 'Feedback (optional)', type: 'textarea', value: b.dataset.fb }],
                onSubmit: function (v) {
                  return api('/api/assignments/' + id + '/grade', { method: 'POST', body: { studentId: b.dataset.sid, score: Number(v.score), feedback: v.feedback } })
                    .then(function () { toast('Graded', 'success'); load(); setTimeout(function () { showSubmissions(id); }, 0); });
                }
              });
            };
          });
        });
      }

      el.innerHTML = '<div class="toolbar"><p class="subtitle">' + (isStaff ? 'Create work for students and grade what they hand in.' : 'Your homework and deadlines.') +
        '</p><div class="spacer"></div>' + (isStaff ? '<button class="btn btn-primary" data-act="add">+ New assignment</button>' : '') + '</div><div id="asg-list"></div>';
      bind(el, {
        add: function () { assignmentForm(null); },
        edit: function (b) { assignmentForm(find(b.dataset.id)); },
        del: function (b) {
          return S.confirmBox('Delete this assignment and all submissions?', 'Delete').then(function (ok) {
            if (ok) return api('/api/assignments/' + b.dataset.id, { method: 'DELETE' }).then(function () { toast('Deleted', 'success'); return load(); });
          });
        },
        subs: function (b) { return showSubmissions(b.dataset.id); },
        submit: function (b) {
          var a = find(b.dataset.id);
          S.openForm({
            title: a.title, subtitle: a.subject + ' · due ' + fmtDay(a.dueDate), submitText: 'Hand in',
            fields: [{ name: 'content', label: 'Your answer', type: 'textarea', value: a.mySubmission ? a.mySubmission.content : '', required: true }],
            onSubmit: function (v) {
              return api('/api/assignments/' + a.id + '/submit', { method: 'POST', body: v }).then(function (r) {
                toast(r.late ? 'Submitted (marked late)' : 'Submitted', r.late ? 'info' : 'success'); return load();
              });
            }
          });
        }
      });
      return (isStaff && user.role === 'ADMIN' ? api('/api/subjects') : Promise.resolve([])).then(function (s) {
        subjectNames = s.map(function (x) { return x.name; });
        return load();
      });
    }
  });

  // =====================================================================
  //  ANNOUNCEMENTS
  // =====================================================================
  S.registerPage({
    id: 'announcements', title: 'Announcements', icon: '📣', group: 'Main', roles: ALL, order: 5,
    render: function (el, ctx) {
      var user = ctx.user, isStaff = user.role !== 'STUDENT';
      function load() {
        return api('/api/announcements').then(function (list) {
          el.querySelector('#ann-list').innerHTML = list.length ? list.map(function (a) {
            var mine = user.role === 'ADMIN' || a.authorId === user.id;
            return '<div class="card post"><div class="toolbar" style="margin-bottom:0"><h3>' + esc(a.title) + '</h3><span class="badge badge-muted">' + esc(a.audience) + '</span><div class="spacer"></div>' +
              (mine ? '<button class="btn btn-danger btn-sm" data-act="del" data-id="' + a.id + '">Delete</button>' : '') + '</div>' +
              '<p class="subtitle" style="margin-top:2px">' + esc(a.authorName || a.authorId) + ' · ' + S.fmtTime(a.createdAt) + '</p><p>' + esc(a.body) + '</p></div>';
          }).join('') : '<div class="empty">No announcements yet.</div>';
        });
      }
      el.innerHTML = '<div class="toolbar"><div class="spacer"></div>' + (isStaff ? '<button class="btn btn-primary" data-act="add">+ New announcement</button>' : '') + '</div><div id="ann-list"></div>';
      bind(el, {
        add: function () {
          var fields = [{ name: 'title', label: 'Title', required: true }, { name: 'body', label: 'Message', type: 'textarea', required: true }];
          if (user.role === 'ADMIN') fields.push({ name: 'audience', label: 'Send to', type: 'select', options: [{ value: 'ALL', label: 'Everyone' }, { value: 'STUDENT', label: 'Students' }, { value: 'TEACHER', label: 'Teachers' }], value: 'ALL' });
          S.openForm({
            title: 'New announcement', submitText: 'Post', fields: fields,
            onSubmit: function (v) {
              if (user.role === 'TEACHER') v.audience = 'STUDENT';
              return api('/api/announcements', { method: 'POST', body: v }).then(function () { toast('Posted', 'success'); return load(); });
            }
          });
        },
        del: function (b) {
          return S.confirmBox('Delete this announcement?', 'Delete').then(function (ok) {
            if (ok) return api('/api/announcements/' + b.dataset.id, { method: 'DELETE' }).then(function () { toast('Deleted', 'success'); return load(); });
          });
        }
      });
      return load();
    }
  });

  // =====================================================================
  //  DASHBOARD WIDGETS
  // =====================================================================
  S.registerDashboardWidget({
    order: 10,
    render: function () {
      return api('/api/announcements?limit=3').then(function (list) {
        return '<h3 style="margin-bottom:12px">Latest announcements</h3>' + (list.length ? list.map(function (a) {
          return '<div class="post card" style="margin-bottom:10px;padding:12px 16px"><strong>' + esc(a.title) + '</strong><p class="subtitle" style="margin-top:2px">' +
            esc(a.authorName || '') + ' · ' + S.fmtTime(a.createdAt) + '</p><p style="margin-top:6px">' + esc(a.body.length > 140 ? a.body.slice(0, 140) + '…' : a.body) + '</p></div>';
        }).join('') : '<div class="empty">Nothing yet.</div>');
      });
    }
  });
  S.registerDashboardWidget({
    order: 20,
    render: function (user) {
      if (user.role !== 'STUDENT') return '';
      return api('/api/assignments').then(function (list) {
        var todo = list.filter(function (a) { return !a.mySubmission; }).slice(0, 5);
        return '<h3 style="margin-bottom:12px">Assignments to do</h3>' + table(['Title', 'Subject', 'Due'], todo.map(function (a) {
          return '<tr><td>' + esc(a.title) + (a.overdue ? ' <span class="badge badge-fail">overdue</span>' : '') + '</td><td>' + esc(a.subject) + '</td><td>' + fmtDay(a.dueDate) + '</td></tr>';
        }), 'All caught up 🎉');
      });
    }
  });
})();
