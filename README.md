# Student Management System

A Java 17 web application for student records, grades, attendance, assignments,
announcements, student profiles, and record-correction requests. The Java API
uses MySQL; the browser client is served by the same API locally.

## Run locally on Windows

1. Install Java 17 or newer and MySQL.
2. Put the project MySQL Connector/J driver in `lib/`.
3. Run `run-browser.bat`.
4. Enter the MySQL password when prompted. The default connection is
   `127.0.0.1:3306`, database `student_db`, user `root`.
5. The script opens the website after the API health check succeeds.

When `run-browser.bat` starts, it automatically copies `index.html`, `styles.css`,
`config.js`, `app.js`, and `features.js` into `public/`, which is the folder the
Java server serves. Edit the source files in the project root; the served copies
will be refreshed on the next run.

For a manual MySQL setup or reset, select the `student_db` database and run:

```bat
mysql -u root -p student_db < setup_all.sql
```

The password is not saved. Set `SMS_DB_*` or `MYSQL*` environment variables
before running if your MySQL connection settings differ from the defaults.

## Deploy

Vercel hosts the static frontend and its `/api/*` proxy; it does not run the
Java server or MySQL. Deploy the Dockerfile as a separate Java backend, set its
MySQL environment variables, then set Vercel's `SMS_BACKEND_URL` to the backend
HTTPS origin. See [DEPLOYMENT.md](./DEPLOYMENT.md) for the full setup.

Do not commit database files, exported records, passwords, or deployment
secrets. The repository `.gitignore` excludes local data and build artifacts.
