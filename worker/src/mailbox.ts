// Stundenplan MD mailbox (the logic; src/index.ts is the entry point): stores one end-to-end encrypted blob per mailbox for automatic plan updates.
//
// The server never sees a key: blobs are sealed on the device (AES-256-GCM) with a key that travels only in the
// QR/file share. A mailbox id is the SHA-256 of a random 32-byte write token that only the owner's device holds, so
// whoever writes or deletes must present a token whose hash is the id ("first write claims" without a claim step,
// and an expired id can't be taken over by someone who only knows the id). Nothing about the token is stored.
//
// No logging, no analytics: this file never calls console.*, and observability is off in wrangler.toml.

/** Bindings and vars (declared in env.d.ts, configured in wrangler.toml). */
export type Env = Cloudflare.Env;

export const MAX_BLOB = 64 * 1024;
/** Envelope header + GCM tag: magic "SPMB", version 1, seq (8), nonce (12), tag (16). */
export const MIN_BLOB = 4 + 1 + 8 + 12 + 16;
export const TTL_SECONDS = 180 * 24 * 60 * 60;
/**
 * A deleted mailbox leaves a tombstone this long: a PUT with its token then gets 410, so a device with an old copy of
 * the token (a restored backup, a second phone) can't bring back a mailbox its owner turned off or replaced.
 */
export const TOMBSTONE_TTL_SECONDS = 2 * 365 * 24 * 60 * 60;
/** Fallback limit (no rate-limit binding): authenticated writes per IP and minute. */
export const FALLBACK_WRITES_PER_MINUTE = 20;

const MAGIC = [0x53, 0x50, 0x4d, 0x42, 0x01]; // "SPMB" + envelope version 1
const ID = /^[A-Za-z0-9_-]{43}$/; // 32 bytes, base64url without padding
const PATH = /^\/v1\/m\/([^/]+)$/;

export async function handle(request: Request, env: Env): Promise<Response> {
  const cors = corsHeaders(request, env);
  const respond = (status: number, body: BodyInit | null = null, headers: Record<string, string> = {}) =>
    new Response(body, { status, headers: { ...base(), ...cors, ...headers } });

  const url = new URL(request.url);
  const match = PATH.exec(url.pathname);
  if (!match) return respond(404);
  // A dashboard deploy without the KV binding: say so instead of failing on every request.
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
      let found: KVNamespaceGetWithMetadataResult<ArrayBuffer, Meta>;
      try {
        found = await env.MAILBOXES.getWithMetadata<Meta>(id, { type: "arrayBuffer" });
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
      // Only authenticated writes reach the limiter, so the KV fallback never spends a write on a rejected request.
      if (!(await allowWrite(env, ip))) return respond(429, null, retry());
      let deleted: boolean;
      try {
        deleted = (await env.MAILBOXES.getWithMetadata<Meta>(id, { type: "arrayBuffer" })).metadata?.deleted === true;
      } catch {
        return respond(503, null, retry());
      }
      if (request.method === "DELETE") {
        if (deleted) return respond(204);
        try {
          // The blob is replaced by an empty tombstone (no content, nothing about the owner).
          await env.MAILBOXES.put(id, new Uint8Array(0), { expirationTtl: TOMBSTONE_TTL_SECONDS, metadata: { deleted: true } });
        } catch {
          return respond(503, null, retry());
        }
        return respond(204);
      }
      // Deleted by its owner: never written again (the device turns sending off and can make a new mailbox).
      if (deleted) return respond(410);
      const body = await readCapped(request, MAX_BLOB);
      if (body === null) return respond(413);
      if (body.length < MIN_BLOB || MAGIC.some((b, i) => body[i] !== b)) return respond(400);
      const { etag } = await digest(body);
      try {
        await env.MAILBOXES.put(id, body, { expirationTtl: TTL_SECONDS, metadata: { etag } });
      } catch {
        // KV allows one write per second per key, and the free plan's daily write quota can run out.
        return respond(503, null, retry());
      }
      return respond(204, null, { ETag: `"${etag}"` });
    }
    default:
      return respond(405, null, { Allow: "GET, PUT, DELETE, OPTIONS" });
  }
}

/** KV metadata: the blob's ETag, or a tombstone ([TOMBSTONE_TTL_SECONDS]). */
type Meta = { etag?: string; deleted?: boolean };

/** 43 base64url characters that decode to 32 bytes and are their canonical encoding (one key per id). */
export function validId(id: string): boolean {
  if (!ID.test(id)) return false;
  const bytes = fromBase64Url(id);
  return bytes !== null && bytes.length === 32 && toBase64Url(bytes) === id;
}

function base(): Record<string, string> {
  return { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" };
}

function retry(): Record<string, string> {
  return { "Retry-After": "60" };
}

function corsHeaders(request: Request, env: Env): Record<string, string> {
  const origin = request.headers.get("Origin");
  const allowed = (env.ALLOWED_ORIGINS ?? "").split(",").map((o) => o.trim()).filter(Boolean);
  const headers: Record<string, string> = { Vary: "Origin" };
  if (origin && allowed.includes(origin)) {
    headers["Access-Control-Allow-Origin"] = origin;
    headers["Access-Control-Expose-Headers"] = "ETag, Retry-After";
  }
  return headers;
}

function preflight(): Record<string, string> {
  return {
    "Access-Control-Allow-Methods": "GET, PUT, DELETE",
    "Access-Control-Allow-Headers": "Authorization, Content-Type",
    "Access-Control-Max-Age": "600",
  };
}

/** "ok", 401 (no usable token) or 403 (a token whose SHA-256 is not the mailbox id). */
async function authorize(request: Request, id: string): Promise<"ok" | 401 | 403> {
  const header = request.headers.get("Authorization") ?? "";
  const m = /^Bearer ([A-Za-z0-9_-]{43})$/.exec(header);
  if (!m) return 401;
  const token = fromBase64Url(m[1]);
  const expected = fromBase64Url(id);
  if (!token || token.length !== 32 || toBase64Url(token) !== m[1] || !expected) return 401;
  const hash = new Uint8Array(await crypto.subtle.digest("SHA-256", token));
  return crypto.subtle.timingSafeEqual(hash, expected) ? "ok" : 403;
}

async function allowWrite(env: Env, ip: string): Promise<boolean> {
  if (env.RL_WRITE) return (await env.RL_WRITE.limit({ key: ip })).success;
  // Fallback without the binding: a per-IP counter per minute in KV (1 read + 1 write per allowed write, nothing
  // once the limit is reached; the key holds a hash, never the address, and expires after two minutes).
  const window = Math.floor(Date.now() / 60_000);
  const key = `rl:${(await digest(new TextEncoder().encode(`rl|${ip}`))).hex.slice(0, 24)}:${window}`;
  try {
    const n = Number((await env.MAILBOXES.get(key)) ?? "0");
    if (n >= FALLBACK_WRITES_PER_MINUTE) return false;
    await env.MAILBOXES.put(key, String(n + 1), { expirationTtl: 120 });
    return true;
  } catch {
    return false;
  }
}

/** Rate-limit key: an IPv4 address as is, an IPv6 address as its /64 (one host usually owns the whole prefix). */
export function clientKey(ip: string | null): string {
  if (!ip) return "unknown";
  if (!ip.includes(":")) return ip;
  const [head, tail = ""] = ip.toLowerCase().split("::");
  const left = head ? head.split(":") : [];
  const right = tail ? tail.split(":") : [];
  const missing = ip.includes("::") ? 8 - left.length - right.length : 0;
  const groups = [...left, ...Array(Math.max(0, missing)).fill("0"), ...right];
  return groups.slice(0, 4).map((g) => g.replace(/^0+(?=.)/, "")).join(":") + "::/64";
}

/** The request body, or null when it is larger than [max] (stops reading there, whatever Content-Length says). */
async function readCapped(request: Request, max: number): Promise<Uint8Array | null> {
  const declared = Number(request.headers.get("Content-Length") ?? "0");
  if (declared > max) return null;
  if (!request.body) return new Uint8Array(0);
  const reader = request.body.getReader();
  const chunks: Uint8Array[] = [];
  let size = 0;
  for (;;) {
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

async function digest(bytes: Uint8Array): Promise<{ etag: string; hex: string }> {
  const h = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
  return { etag: toBase64Url(h.subarray(0, 16)), hex: [...h].map((b) => b.toString(16).padStart(2, "0")).join("") };
}

export function toBase64Url(bytes: Uint8Array): string {
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export function fromBase64Url(text: string): Uint8Array | null {
  try {
    const s = atob(text.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - (text.length % 4)) % 4));
    return Uint8Array.from(s, (c) => c.charCodeAt(0));
  } catch {
    return null;
  }
}
