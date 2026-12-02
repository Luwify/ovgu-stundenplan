// Stundenplan MD mailbox Worker (automatic plan updates, end-to-end encrypted).
// GENERATED from worker/src by worker/scripts/build.mjs: do not edit; change src/ and run `npm run build`.
// Deploy: paste this whole file into the Cloudflare dashboard editor (worker/README.md).
// License: GPL-3.0-or-later.

// src/mailbox.ts
var MAX_BLOB = 64 * 1024;
var MIN_BLOB = 4 + 1 + 8 + 12 + 16;
var TTL_SECONDS = 180 * 24 * 60 * 60;
var TOMBSTONE_TTL_SECONDS = 2 * 365 * 24 * 60 * 60;
var FALLBACK_WRITES_PER_MINUTE = 20;
var MAGIC = [83, 80, 77, 66, 1];
var ID = /^[A-Za-z0-9_-]{43}$/;
var PATH = /^\/v1\/m\/([^/]+)$/;
async function handle(request, env) {
  const cors = corsHeaders(request, env);
  const respond = (status, body = null, headers = {}) => new Response(body, { status, headers: { ...base(), ...cors, ...headers } });
  const url = new URL(request.url);
  const match = PATH.exec(url.pathname);
  if (!match) return respond(404);
  if (!env.MAILBOXES) return respond(500, "KV binding MAILBOXES is missing", { "Content-Type": "text/plain" });
  if (request.method === "OPTIONS") {
    return cors["Access-Control-Allow-Origin"] ? respond(204, null, preflight()) : respond(403);
  }
  const id = match[1];
  if (!validId(id)) return respond(400);
  const ip = clientKey(request.headers.get("CF-Connecting-IP"));
  switch (request.method) {
    case "GET": {
      if (env.RL_READ && !(await env.RL_READ.limit({ key: ip })).success) return respond(429, null, retry());
      let found;
      try {
        found = await env.MAILBOXES.getWithMetadata(id, { type: "arrayBuffer" });
      } catch {
        return respond(503, null, retry());
      }
      if (found.value === null || found.metadata?.deleted) return respond(404);
      const etag = found.metadata?.etag ?? (await digest(new Uint8Array(found.value))).etag;
      const headers = { ETag: `"${etag}"` };
      if (url.searchParams.get("etag") === etag) return respond(304, null, headers);
      return respond(200, found.value, { ...headers, "Content-Type": "application/octet-stream" });
    }
    case "PUT":
    case "DELETE": {
      const auth = await authorize(request, id);
      if (auth !== "ok") return respond(auth, null, auth === 401 ? { "WWW-Authenticate": "Bearer" } : {});
      if (!await allowWrite(env, ip)) return respond(429, null, retry());
      let deleted;
      try {
        deleted = (await env.MAILBOXES.getWithMetadata(id, { type: "arrayBuffer" })).metadata?.deleted === true;
      } catch {
        return respond(503, null, retry());
      }
      if (request.method === "DELETE") {
        if (deleted) return respond(204);
        try {
          await env.MAILBOXES.put(id, new Uint8Array(0), { expirationTtl: TOMBSTONE_TTL_SECONDS, metadata: { deleted: true } });
        } catch {
          return respond(503, null, retry());
        }
        return respond(204);
      }
      if (deleted) return respond(410);
      const body = await readCapped(request, MAX_BLOB);
      if (body === null) return respond(413);
      if (body.length < MIN_BLOB || MAGIC.some((b, i) => body[i] !== b)) return respond(400);
      const { etag } = await digest(body);
      try {
        await env.MAILBOXES.put(id, body, { expirationTtl: TTL_SECONDS, metadata: { etag } });
      } catch {
        return respond(503, null, retry());
      }
      return respond(204, null, { ETag: `"${etag}"` });
    }
    default:
      return respond(405, null, { Allow: "GET, PUT, DELETE, OPTIONS" });
  }
}
function validId(id) {
  if (!ID.test(id)) return false;
  const bytes = fromBase64Url(id);
  return bytes !== null && bytes.length === 32 && toBase64Url(bytes) === id;
}
function base() {
  return { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" };
}
function retry() {
  return { "Retry-After": "60" };
}
function corsHeaders(request, env) {
  const origin = request.headers.get("Origin");
  const allowed = (env.ALLOWED_ORIGINS ?? "").split(",").map((o) => o.trim()).filter(Boolean);
  const headers = { Vary: "Origin" };
  if (origin && allowed.includes(origin)) {
    headers["Access-Control-Allow-Origin"] = origin;
    headers["Access-Control-Expose-Headers"] = "ETag, Retry-After";
  }
  return headers;
}
function preflight() {
  return {
    "Access-Control-Allow-Methods": "GET, PUT, DELETE",
    "Access-Control-Allow-Headers": "Authorization, Content-Type",
    "Access-Control-Max-Age": "600"
  };
}
async function authorize(request, id) {
  const header = request.headers.get("Authorization") ?? "";
  const m = /^Bearer ([A-Za-z0-9_-]{43})$/.exec(header);
  if (!m) return 401;
  const token = fromBase64Url(m[1]);
  const expected = fromBase64Url(id);
  if (!token || token.length !== 32 || toBase64Url(token) !== m[1] || !expected) return 401;
  const hash = new Uint8Array(await crypto.subtle.digest("SHA-256", token));
  return crypto.subtle.timingSafeEqual(hash, expected) ? "ok" : 403;
}
async function allowWrite(env, ip) {
  if (env.RL_WRITE) return (await env.RL_WRITE.limit({ key: ip })).success;
  const window = Math.floor(Date.now() / 6e4);
  const key = `rl:${(await digest(new TextEncoder().encode(`rl|${ip}`))).hex.slice(0, 24)}:${window}`;
  try {
    const n = Number(await env.MAILBOXES.get(key) ?? "0");
    if (n >= FALLBACK_WRITES_PER_MINUTE) return false;
    await env.MAILBOXES.put(key, String(n + 1), { expirationTtl: 120 });
    return true;
  } catch {
    return false;
  }
}
function clientKey(ip) {
  if (!ip) return "unknown";
  if (!ip.includes(":")) return ip;
  const [head, tail = ""] = ip.toLowerCase().split("::");
  const left = head ? head.split(":") : [];
  const right = tail ? tail.split(":") : [];
  const missing = ip.includes("::") ? 8 - left.length - right.length : 0;
  const groups = [...left, ...Array(Math.max(0, missing)).fill("0"), ...right];
  return groups.slice(0, 4).map((g) => g.replace(/^0+(?=.)/, "")).join(":") + "::/64";
}
async function readCapped(request, max) {
  const declared = Number(request.headers.get("Content-Length") ?? "0");
  if (declared > max) return null;
  if (!request.body) return new Uint8Array(0);
  const reader = request.body.getReader();
  const chunks = [];
  let size = 0;
  for (; ; ) {
    const { done, value } = await reader.read();
    if (done) break;
    size += value.byteLength;
    if (size > max) {
      await reader.cancel();
      return null;
    }
    chunks.push(value);
  }
  const out = new Uint8Array(size);
  let at = 0;
  for (const c of chunks) {
    out.set(c, at);
    at += c.byteLength;
  }
  return out;
}
async function digest(bytes) {
  const h = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
  return { etag: toBase64Url(h.subarray(0, 16)), hex: [...h].map((b) => b.toString(16).padStart(2, "0")).join("") };
}
function toBase64Url(bytes) {
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}
function fromBase64Url(text) {
  try {
    const s = atob(text.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - text.length % 4) % 4));
    return Uint8Array.from(s, (c) => c.charCodeAt(0));
  } catch {
    return null;
  }
}

// src/index.ts
var index_default = {
  fetch(request, env) {
    return handle(request, env);
  }
};
export {
  index_default as default
};
