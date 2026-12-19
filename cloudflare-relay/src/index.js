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
    headers["Access-Control-Allow-Headers"] = "Content-Type";
    headers["Access-Control-Max-Age"] = "86400";
  }
  return headers;
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const origin = request.headers.get("Origin");
    const isPublicApi = url.pathname === "/health" || url.pathname === "/api/v1/alert";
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

    if (url.pathname === "/api/v1/alert" && request.method === "POST") {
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
        acked_at INTEGER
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

      // Two requests per 30-second fixed window per IP.
      const existing = this.sql
        .exec(
          `SELECT window_started_at, request_count
           FROM rate_limits WHERE client_ip = ?`,
          clientIp
        )
        .toArray()[0];

      if (existing && now - existing.window_started_at < 30000) {
        if (existing.request_count >= 2) {
          const retryAfter = Math.max(
            1,
            Math.ceil((30000 - (now - existing.window_started_at)) / 1000)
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
    }
  }
}
