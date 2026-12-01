# Student Management System

This project has two deployed parts:

1. **Java/MySQL backend** — deploy the `Dockerfile` to Railway, Render, or Fly.io.
2. **Vercel frontend and API proxy** — deploy the repository root to Vercel.

## Vercel setup

1. Import this repository in Vercel.
2. Set **Framework Preset** to `Other`.
3. Leave the build command empty.
4. Set `SMS_BACKEND_URL` to the Java backend HTTPS origin, for example:

```text
https://your-backend.example.com
```

Do not include `/api`, database credentials, or a trailing slash.

Redeploy the Vercel project after adding or changing `SMS_BACKEND_URL`.

## Verify

Open:

```text
https://your-vercel-domain/api/health
```

A working backend should return a JSON response containing:

```json
{"status":"ok","db":true}
```

The frontend uses `window.SMS_API_BASE = ""` and therefore calls the same-origin `/api/*` endpoints through `api/[...path].js`.

## Run locally on Windows

Start MySQL, then run `run-browser.bat`. Keep the terminal open while using the site.

```text
http://localhost:8080
```
