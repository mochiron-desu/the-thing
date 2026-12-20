import { DurableObject } from "cloudflare:workers";

function jsonResponse(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
      ...extraHeaders,
    },
  });
}

function withHeaders(response, extraHeaders) {
  const headers = new Headers(response.headers);
  for (const [key, value] of Object.entries(extraHeaders)) {
    headers.set(key, value);
  }
  return new Response(response.body, {
    status: response.status,
    headers,
  });
}

function corsHeaders(origin, env) {
  const headers = { Vary: "Origin" };
  if (origin && origin === env.ALLOWED_ORIGIN) {
    headers["Access-Control-Allow-Origin"] = origin;
    headers["Access-Control-Allow-Methods"] = "GET, POST, OPTIONS";
    headers["Access-Control-Allow-Headers"] = "Content-Type, X-Thing-Passcode";
    headers["Access-Control-Max-Age"] = "86400";
  }
  return headers;
}

function timingSafeEqualStr(a, b) {
  const enc = new TextEncoder();
  const ab = enc.encode(a);
  const bb = enc.encode(b);
  if (ab.byteLength !== bb.byteLength) return false;
  let diff = 0;
  for (let i = 0; i < ab.byteLength; i++) {
    diff |= ab[i] ^ bb[i];
  }
  return diff === 0;
}

function resolvePasscodeAlias(passcode, env) {
  if (typeof passcode !== "string" || !passcode || !env.PASSCODES_JSON) {
    return null;
  }
  let map;
  try {
    map = JSON.parse(env.PASSCODES_JSON);
  } catch {
    return null;
  }
  if (!map || typeof map !== "object") return null;
  let matchedAlias = null;
  for (const [code, alias] of Object.entries(map)) {
    if (timingSafeEqualStr(passcode, String(code))) {
      matchedAlias = String(alias || "");
    }
  }
  return matchedAlias;
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const origin = request.headers.get("Origin");
    const isPublicApi =
      url.pathname === "/health" ||
      url.pathname === "/api/v1/alert" ||
      url.pathname === "/api/v1/verify" ||
      url.pathname === "/api/v1/status";
    const cors = corsHeaders(origin, env);

    // Restrict browser access to your GitHub Pages origin.
    if (isPublicApi && origin && origin !== env.ALLOWED_ORIGIN) {
      return jsonResponse({ error: "origin_not_allowed" }, 403);
    }

    // Browser CORS preflight.
    if (request.method === "OPTIONS") {
      if (!isPublicApi || origin !== env.ALLOWED_ORIGIN) {
        return new Response(null, { status: 403 });
      }
      return new Response(null, { status: 204, headers: cors });
    }

    const relay = env.ALERT_RELAY.getByName("main");

    if (url.pathname === "/health" && request.method === "GET") {
      const response = await relay.fetch("https://relay/health");
      return withHeaders(response, cors);
    }

    if (url.pathname === "/api/v1/verify" && request.method === "POST") {
      const alias = resolvePasscodeAlias(request.headers.get("X-Thing-Passcode") || "", env);
      if (!alias) {
        return withHeaders(jsonResponse({ error: "invalid_passcode" }, 401), cors);
      }
      return withHeaders(jsonResponse({ ok: true, alias }, 200), cors);
    }

    if (url.pathname === "/api/v1/status" && request.method === "GET") {
      const alias = resolvePasscodeAlias(request.headers.get("X-Thing-Passcode") || "", env);
      if (!alias) {
        return withHeaders(jsonResponse({ error: "invalid_passcode" }, 401), cors);
      }
      const response = await relay.fetch(
        `https://relay/status?alias=${encodeURIComponent(alias)}`
      );
      return withHeaders(response, cors);
    }

    if (url.pathname === "/api/v1/alert" && request.method === "POST") {
      const alias = resolvePasscodeAlias(request.headers.get("X-Thing-Passcode") || "", env);
      if (!alias) {
        return withHeaders(jsonResponse({ error: "invalid_passcode" }, 401), cors);
      }
      const contentType = (request.headers.get("Content-Type") || "")
        .split(";")[0]
        .trim()
        .toLowerCase();

      if (contentType !== "application/json") {
        return withHeaders(jsonResponse({ error: "application_json_required" }, 415), cors);
      }

      const rawBody = await request.text();
      if (new TextEncoder().encode(rawBody).byteLength > 1024) {
        return withHeaders(jsonResponse({ error: "payload_too_large" }, 413), cors);
      }

      let payload;
      try {
        payload = JSON.parse(rawBody);
      } catch {
        return withHeaders(jsonResponse({ error: "invalid_json" }, 400), cors);
      }

      if (payload === null || typeof payload !== "object" || Array.isArray(payload)) {
        return withHeaders(jsonResponse({ error: "json_object_required" }, 400), cors);
      }

      payload.alias = alias;

      const clientIp = request.headers.get("CF-Connecting-IP");
      if (!clientIp) {
        return withHeaders(jsonResponse({ error: "client_ip_unavailable" }, 503), cors);
      }

      const response = await relay.fetch(
        new Request("https://relay/alert", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ clientIp, payload }),
        })
      );
      return withHeaders(response, cors);
    }

    if (url.pathname === "/connect") {
      if (
        request.method !== "GET" ||
        request.headers.get("Upgrade")?.toLowerCase() !== "websocket"
      ) {
        return new Response("WebSocket upgrade required", { status: 426 });
      }

      const authorization = request.headers.get("Authorization");
      if (!env.RELAY_TOKEN || authorization !== `Bearer ${env.RELAY_TOKEN}`) {
        return new Response("Unauthorized", { status: 401 });
      }

      return relay.fetch(request);
    }

    return withHeaders(jsonResponse({ error: "not_found" }, 404), cors);
  },
};

export class AlertRelay extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;

    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS rate_limits (
        client_ip TEXT PRIMARY KEY,
        window_started_at INTEGER NOT NULL,
        request_count INTEGER NOT NULL
      )
    `);

    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS alerts (
        id TEXT PRIMARY KEY,
        client_ip TEXT NOT NULL,
        payload TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        acked_at INTEGER,
        dismissed_at INTEGER
      )
    `);

    try {
      this.sql.exec("ALTER TABLE alerts ADD COLUMN dismissed_at INTEGER");
    } catch {
      // Column already exists on upgraded DO instances.
    }

    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS daemon_state (
        key TEXT PRIMARY KEY,
        value TEXT NOT NULL,
        updated_at INTEGER NOT NULL
      )
    `);
  }

  async fetch(request) {
    const url = new URL(request.url);

    if (url.pathname === "/health") {
      const pending = this.sql
        .exec("SELECT COUNT(*) AS n FROM alerts WHERE acked_at IS NULL")
        .one().n;

      return jsonResponse({
        ok: true,
        daemonConnected: this.ctx.getWebSockets().length > 0,
        pendingAlerts: Number(pending),
      });
    }

    if (url.pathname === "/status" && request.method === "GET") {
      const alias = url.searchParams.get("alias") || "";
      const stateRow = this.sql
        .exec("SELECT value, updated_at FROM daemon_state WHERE key = 'status'")
        .toArray()[0];

      const lastAlertRow = alias
        ? this.sql
            .exec(
              `SELECT id, created_at, acked_at, dismissed_at
               FROM alerts
               WHERE json_extract(payload, '$.alias') = ?
               ORDER BY created_at DESC
               LIMIT 1`,
              alias
            )
            .toArray()[0]
        : null;

      return jsonResponse({
        ok: true,
        daemonConnected: this.ctx.getWebSockets().length > 0,
        status: stateRow ? stateRow.value : null,
        statusUpdatedAt: stateRow ? Number(stateRow.updated_at) : null,
        lastAlert: lastAlertRow
          ? {
              id: lastAlertRow.id,
              createdAt: Number(lastAlertRow.created_at),
              ackedAt: lastAlertRow.acked_at ? Number(lastAlertRow.acked_at) : null,
              dismissedAt: lastAlertRow.dismissed_at ? Number(lastAlertRow.dismissed_at) : null,
            }
          : null,
      });
    }

    if (url.pathname === "/alert" && request.method === "POST") {
      const { clientIp, payload } = await request.json();

      if (typeof clientIp !== "string" || !clientIp || clientIp.length > 64) {
        return jsonResponse({ error: "invalid_client_ip" }, 400);
      }

      const now = Date.now();

      this.sql.exec(
        `DELETE FROM alerts
         WHERE (acked_at IS NOT NULL AND acked_at < ?)
            OR created_at < ?`,
        now - 86400000,
        now - 7 * 86400000
      );

      this.sql.exec(
        "DELETE FROM rate_limits WHERE window_started_at < ?",
        now - 86400000
      );

      // One request per 60-second fixed window per IP.
      const existing = this.sql
        .exec(
          `SELECT window_started_at, request_count
           FROM rate_limits WHERE client_ip = ?`,
          clientIp
        )
        .toArray()[0];

      if (existing && now - existing.window_started_at < 60000) {
        if (existing.request_count >= 1) {
          const retryAfter = Math.max(
            1,
            Math.ceil((60000 - (now - existing.window_started_at)) / 1000)
          );
          return jsonResponse(
            { error: "rate_limited", retryAfterSeconds: retryAfter },
            429,
            { "Retry-After": String(retryAfter) }
          );
        }

        this.sql.exec(
          `UPDATE rate_limits SET request_count = ? WHERE client_ip = ?`,
          existing.request_count + 1,
          clientIp
        );
      } else {
        this.sql.exec(
          `INSERT INTO rate_limits (client_ip, window_started_at, request_count)
           VALUES (?, ?, 1)
           ON CONFLICT(client_ip) DO UPDATE SET
             window_started_at = excluded.window_started_at,
             request_count = 1`,
          clientIp,
          now
        );
      }

      const id = crypto.randomUUID();
      this.sql.exec(
        `INSERT INTO alerts (id, client_ip, payload, created_at, acked_at)
         VALUES (?, ?, ?, ?, NULL)`,
        id,
        clientIp,
        JSON.stringify(payload),
        now
      );

      const message = JSON.stringify({
        type: "alert",
        id,
        clientIp,
        payload,
        createdAt: now,
      });

      for (const ws of this.ctx.getWebSockets()) {
        try {
          ws.send(message);
        } catch (error) {
          console.error("WebSocket delivery failed", error);
        }
      }

      return jsonResponse({ ok: true, id, queued: true }, 202);
    }

    if (url.pathname === "/connect") {
      if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
        return new Response("Expected WebSocket", { status: 426 });
      }

      for (const old of this.ctx.getWebSockets()) {
        try {
          old.close(1012, "Replacing existing daemon connection");
        } catch {
          // Ignore already closed connections.
        }
      }

      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);

      this.ctx.acceptWebSocket(server);
      server.serializeAttachment({ role: "daemon" });

      const pending = this.sql
        .exec(
          `SELECT id, client_ip, payload, created_at
           FROM alerts
           WHERE acked_at IS NULL
           ORDER BY created_at ASC`
        )
        .toArray();

      for (const row of pending) {
        server.send(
          JSON.stringify({
            type: "alert",
            id: row.id,
            clientIp: row.client_ip,
            payload: JSON.parse(row.payload),
            createdAt: row.created_at,
          })
        );
      }

      return new Response(null, { status: 101, webSocket: client });
    }

    return new Response("Not found", { status: 404 });
  }

  webSocketMessage(ws, message) {
    if (typeof message !== "string") return;
    let data;
    try {
      data = JSON.parse(message);
    } catch {
      return;
    }
    if (data.type === "ack" && typeof data.id === "string") {
      this.sql.exec(
        `UPDATE alerts SET acked_at = ? WHERE id = ? AND acked_at IS NULL`,
        Date.now(),
        data.id
      );
    } else if (data.type === "dismiss" && typeof data.id === "string") {
      const now = Date.now();
      const target = this.sql
        .exec(
          `SELECT created_at, json_extract(payload, '$.alias') AS alias
           FROM alerts WHERE id = ?`,
          data.id
        )
        .toArray()[0];
      if (target && target.alias) {
        this.sql.exec(
          `UPDATE alerts
           SET dismissed_at = ?
           WHERE dismissed_at IS NULL
             AND json_extract(payload, '$.alias') = ?
             AND created_at <= ?`,
          now,
          target.alias,
          target.created_at
        );
      } else {
        this.sql.exec(
          `UPDATE alerts SET dismissed_at = ? WHERE id = ? AND dismissed_at IS NULL`,
          now,
          data.id
        );
      }
    } else if (data.type === "status" && typeof data.status === "string") {
      const allowed = new Set(["at_desk", "in_call", "away", "locked"]);
      if (allowed.has(data.status)) {
        this.sql.exec(
          `INSERT INTO daemon_state (key, value, updated_at)
           VALUES ('status', ?, ?)
           ON CONFLICT(key) DO UPDATE SET
             value = excluded.value,
             updated_at = excluded.updated_at`,
          data.status,
          Date.now()
        );
      }
    }
  }

  webSocketClose(ws, code) {
    try {
      ws.close(code, "Closing");
    } catch {
      // Ignore already closed socket.
    }
  }

  webSocketError(ws, error) {
    console.error("Daemon WebSocket error", error);
    try {
      ws.close(1011, "WebSocket error");
    } catch {
      // Ignore already closed socket.
    }
  }
}
