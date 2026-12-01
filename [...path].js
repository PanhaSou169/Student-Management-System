// Compatibility proxy for deployments that expose this file at the repository root.
module.exports = async function handler(req, res) {
  res.setHeader("Cache-Control", "no-store");
  const backend = (process.env.SMS_BACKEND_URL || "").trim().replace(/\/+$/, "");

  if (!backend) {
    const detail = "The API backend is not configured. Set SMS_BACKEND_URL in Vercel, then redeploy.";
    res.status(503).json({ error: detail, message: detail });
    return;
  }

  let base;
  try {
    base = new URL(backend);
    if (!["http:", "https:"].includes(base.protocol) || base.username || base.password || base.pathname !== "/" || base.search || base.hash) {
      throw new Error("SMS_BACKEND_URL must be an HTTP(S) origin without a path.");
    }
  } catch (error) {
    const detail = "Invalid SMS_BACKEND_URL. Use the backend HTTPS origin only.";
    res.status(500).json({ error: detail, message: detail });
    return;
  }

  if (!["GET", "HEAD", "POST", "PUT", "DELETE", "OPTIONS"].includes(req.method)) {
    res.status(405).json({ error: "Method not allowed.", message: "Method not allowed." });
    return;
  }

  if (req.method === "OPTIONS") {
    res.setHeader("Access-Control-Allow-Headers", "Content-Type, Authorization");
    res.setHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
    res.status(204).end();
    return;
  }

  const headers = { accept: req.headers.accept || "application/json" };
  if (req.headers.authorization) headers.authorization = req.headers.authorization;
  if (req.headers["content-type"]) headers["content-type"] = req.headers["content-type"];

  let body;
  if (!["GET", "HEAD"].includes(req.method) && req.body !== undefined) {
    body = typeof req.body === "string" || Buffer.isBuffer(req.body) ? req.body : JSON.stringify(req.body);
  }

  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 15000);

  try {
    const requestUrl = new URL(req.url, "https://vercel.local");
    const target = new URL(requestUrl.pathname + requestUrl.search, base);
    const response = await fetch(target, {
      method: req.method,
      headers,
      body,
      redirect: "manual",
      signal: controller.signal,
    });

    res.status(response.status);
    res.setHeader("Content-Type", response.headers.get("content-type") || "application/json; charset=utf-8");
    const disposition = response.headers.get("content-disposition");
    if (disposition) res.setHeader("Content-Disposition", disposition);

    if (req.method === "HEAD" || response.status === 204) {
      res.end();
      return;
    }
    res.end(Buffer.from(await response.arrayBuffer()));
  } catch (error) {
    const timedOut = error.name === "AbortError";
    const detail = timedOut
      ? "The API backend did not respond in time. Check that the backend is running."
      : "Cannot reach the API backend. Check SMS_BACKEND_URL and the backend service.";
    res.status(timedOut ? 504 : 502).json({ error: detail, message: detail });
  } finally {
    clearTimeout(timeout);
  }
};
