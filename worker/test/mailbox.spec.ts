import { env, exports } from "cloudflare:workers";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  clientKey,
  FALLBACK_WRITES_PER_MINUTE,
  fromBase64Url,
  handle,
  MAX_BLOB,
  MIN_BLOB,
  toBase64Url,
  TTL_SECONDS,
  validId,
  type Env,
} from "../src/mailbox";

const BASE = "https://mailbox.example/v1/m/";
const ORIGIN = "https://luwify.github.io";

async function mailbox(): Promise<{ id: string; token: string }> {
  const token = crypto.getRandomValues(new Uint8Array(32));
  const id = new Uint8Array(await crypto.subtle.digest("SHA-256", token));
  return { id: toBase64Url(id), token: toBase64Url(token) };
}

function blob(size = 2048): Uint8Array {
  const b = new Uint8Array(size);
  for (let i = 0; i < size; i += 65536) crypto.getRandomValues(b.subarray(i, Math.min(size, i + 65536)));
  b.set([0x53, 0x50, 0x4d, 0x42, 0x01]);
  return b;
}

function call(path: string, init: RequestInit = {}): Promise<Response> {
  return exports.default.fetch(new Request(BASE + path, init));
}

function put(id: string, token: string | null, body: BodyInit, headers: Record<string, string> = {}) {
  return call(id, {
    method: "PUT",
    body,
    headers: { ...(token ? { Authorization: `Bearer ${token}` } : {}), ...headers },
  });
}

const env0 = env as unknown as Env;
const allow = { limit: async () => ({ success: true }) } as unknown as RateLimit;
const deny = { limit: async () => ({ success: false }) } as unknown as RateLimit;

let spies: ReturnType<typeof vi.spyOn>[] = [];
beforeEach(() => {
  spies = (["log", "info", "warn", "error", "debug"] as const).map((m) => vi.spyOn(console, m));
});
afterEach(() => {
  // The Worker never logs: no request, id, IP or content ends up in Cloudflare's log stream.
  for (const s of spies) expect(s).not.toHaveBeenCalled();
  vi.restoreAllMocks();
});

describe("ids and paths", () => {
  it("answers 404 off the API path and 400 for malformed ids", async () => {
    expect((await exports.default.fetch(new Request("https://mailbox.example/"))).status).toBe(404);
    expect((await call("abc")).status).toBe(400);
    expect((await call("a".repeat(44))).status).toBe(400);
    expect((await call("a".repeat(42) + "!")).status).toBe(400);
  });

  it("accepts only the canonical base64url form of 32 bytes", async () => {
    const { id, token } = await mailbox();
    expect(validId(id)).toBe(true);
    // 43 characters hold 258 bits: the last one has 2 unused bits, so a neighbouring letter decodes to the same
    // bytes. Only the canonical spelling is a mailbox (one KV key per id), for ids and tokens alike.
    const abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    const alias = (s: string) => s.slice(0, 42) + abc[abc.indexOf(s[42]) + 1];
    expect(fromBase64Url(alias(id))).toEqual(fromBase64Url(id));
    expect(validId(alias(id))).toBe(false);
    expect((await put(alias(id), token, blob())).status).toBe(400);
    expect((await put(id, alias(token), blob())).status).toBe(401);
    expect((await put(id, token, blob())).status).toBe(204);
  });

  it("answers 404 for a mailbox that doesn't exist", async () => {
    const { id } = await mailbox();
    expect((await call(id)).status).toBe(404);
  });

  it("refuses other methods", async () => {
    const { id } = await mailbox();
    const r = await call(id, { method: "POST", body: "x" });
    expect(r.status).toBe(405);
    expect(r.headers.get("Allow")).toBe("GET, PUT, DELETE, OPTIONS");
  });
});

describe("write access", () => {
  it("needs a bearer token", async () => {
    const { id } = await mailbox();
    const r = await put(id, null, blob());
    expect(r.status).toBe(401);
    expect(r.headers.get("WWW-Authenticate")).toBe("Bearer");
    expect((await put(id, "short", blob())).status).toBe(401);
  });

  it("refuses a token whose hash is not the id", async () => {
    const a = await mailbox();
    const b = await mailbox();
    expect((await put(a.id, b.token, blob())).status).toBe(403);
    expect((await call(a.id)).status).toBe(404);
    expect((await call(a.id, { method: "DELETE", headers: { Authorization: `Bearer ${b.token}` } })).status).toBe(403);
  });

  it("refuses the id itself as the token", async () => {
    const { id } = await mailbox();
    expect((await put(id, id, blob())).status).toBe(403);
  });

  it("stores a blob and serves it to anyone with the id", async () => {
    const { id, token } = await mailbox();
    const data = blob(3000);
    const w = await put(id, token, data);
    expect(w.status).toBe(204);
    const r = await call(id);
    expect(r.status).toBe(200);
    expect(r.headers.get("Content-Type")).toBe("application/octet-stream");
    expect(r.headers.get("Cache-Control")).toBe("no-store");
    expect(r.headers.get("ETag")).toBe(w.headers.get("ETag"));
    expect(new Uint8Array(await r.arrayBuffer())).toEqual(data);
  });

  it("replaces the blob and its ETag on the next write", async () => {
    const { id, token } = await mailbox();
    await put(id, token, blob());
    const first = (await call(id)).headers.get("ETag");
    const next = blob(1500);
    expect((await put(id, token, next)).status).toBe(204);
    const r = await call(id);
    expect(r.headers.get("ETag")).not.toBe(first);
    expect(new Uint8Array(await r.arrayBuffer())).toEqual(next);
  });

  it("answers 304 without a body when the caller has the current ETag", async () => {
    const { id, token } = await mailbox();
    await put(id, token, blob());
    const etag = (await call(id)).headers.get("ETag")!.replace(/"/g, "");
    const r = await call(`${id}?etag=${etag}`);
    expect(r.status).toBe(304);
    expect(await r.text()).toBe("");
    expect((await call(`${id}?etag=stale`)).status).toBe(200);
  });

  it("expires a mailbox 180 days after its last write", async () => {
    const { id, token } = await mailbox();
    const before = Math.floor(Date.now() / 1000);
    await put(id, token, blob());
    const listed = (await env0.MAILBOXES.list({ prefix: id })).keys;
    expect(listed).toHaveLength(1);
    expect(listed[0].expiration).toBeGreaterThanOrEqual(before + TTL_SECONDS - 5);
    expect(listed[0].expiration).toBeLessThanOrEqual(before + TTL_SECONDS + 60);
  });

  it("refuses blobs over 64 KiB, by header and by actual size", async () => {
    const { id, token } = await mailbox();
    expect((await put(id, token, blob(MAX_BLOB))).status).toBe(204);
    expect((await put(id, token, blob(MAX_BLOB + 1))).status).toBe(413);
    // A stream without Content-Length is cut off once it passes the limit.
    const big = blob(MAX_BLOB + 10);
    const stream = new ReadableStream<Uint8Array>({
      start(c) {
        for (let i = 0; i < big.length; i += 4096) c.enqueue(big.subarray(i, i + 4096));
        c.close();
      },
    });
    const r = await handle(
      new Request(BASE + id, { method: "PUT", body: stream, headers: { Authorization: `Bearer ${token}` } }),
      { ...env0, RL_WRITE: allow },
    );
    expect(r.status).toBe(413);
  });

  it("refuses data that isn't an envelope", async () => {
    const { id, token } = await mailbox();
    expect((await put(id, token, new Uint8Array(2048))).status).toBe(400);
    expect((await put(id, token, blob(MIN_BLOB - 1))).status).toBe(400);
    expect((await put(id, token, blob(MIN_BLOB))).status).toBe(204);
  });

  it("deletes with the token, idempotently", async () => {
    const { id, token } = await mailbox();
    await put(id, token, blob());
    const del = () => call(id, { method: "DELETE", headers: { Authorization: `Bearer ${token}` } });
    expect((await call(id, { method: "DELETE" })).status).toBe(401);
    expect((await del()).status).toBe(204);
    expect((await call(id)).status).toBe(404);
    expect((await del()).status).toBe(204);
  });

  it("stores nothing but the blob under the id (no token, no IP, no time)", async () => {
    const { id, token } = await mailbox();
    await put(id, token, blob(), { "CF-Connecting-IP": "203.0.113.9" });
    const { value, metadata } = await env0.MAILBOXES.getWithMetadata(id);
    expect(value).not.toBeNull();
    expect(Object.keys(metadata as object)).toEqual(["etag"]);
  });
});

describe("CORS", () => {
  it("answers the web app's preflight", async () => {
    const { id } = await mailbox();
    const r = await call(id, {
      method: "OPTIONS",
      headers: { Origin: ORIGIN, "Access-Control-Request-Method": "PUT", "Access-Control-Request-Headers": "authorization" },
    });
    expect(r.status).toBe(204);
    expect(r.headers.get("Access-Control-Allow-Origin")).toBe(ORIGIN);
    expect(r.headers.get("Access-Control-Allow-Methods")).toBe("GET, PUT, DELETE");
    expect(r.headers.get("Access-Control-Allow-Headers")).toBe("Authorization, Content-Type");
    expect(r.headers.get("Access-Control-Max-Age")).toBe("600");
  });

  it("gives other origins no CORS headers", async () => {
    const { id, token } = await mailbox();
    const pre = await call(id, { method: "OPTIONS", headers: { Origin: "https://evil.example" } });
    expect(pre.status).toBe(403);
    expect(pre.headers.get("Access-Control-Allow-Origin")).toBeNull();
    await put(id, token, blob());
    const r = await call(id, { headers: { Origin: "https://evil.example" } });
    expect(r.headers.get("Access-Control-Allow-Origin")).toBeNull();
    expect(r.headers.get("Vary")).toBe("Origin");
  });

  it("lets the web app read the blob and its ETag", async () => {
    const { id, token } = await mailbox();
    await put(id, token, blob());
    const r = await call(id, { headers: { Origin: ORIGIN } });
    expect(r.headers.get("Access-Control-Allow-Origin")).toBe(ORIGIN);
    expect(r.headers.get("Access-Control-Expose-Headers")).toBe("ETag, Retry-After");
    expect((await call("x", { headers: { Origin: ORIGIN } })).headers.get("Access-Control-Allow-Origin")).toBe(ORIGIN);
  });
});

describe("rate limits", () => {
  it("uses the bindings when they are configured", async () => {
    const { id, token } = await mailbox();
    const auth = { Authorization: `Bearer ${token}` };
    const w = await handle(new Request(BASE + id, { method: "PUT", body: blob(), headers: auth }), { ...env0, RL_WRITE: deny });
    expect(w.status).toBe(429);
    expect(w.headers.get("Retry-After")).toBe("60");
    const r = await handle(new Request(BASE + id), { ...env0, RL_READ: deny });
    expect(r.status).toBe(429);
    const d = await handle(new Request(BASE + id, { method: "DELETE", headers: auth }), { ...env0, RL_WRITE: deny });
    expect(d.status).toBe(429);
  });

  it("loads the configured bindings", () => {
    expect(typeof env0.RL_READ?.limit).toBe("function");
    expect(typeof env0.RL_WRITE?.limit).toBe("function");
  });

  describe("fallback without bindings", () => {
    const fallback = (): Env => ({ ...env0, RL_READ: undefined, RL_WRITE: undefined });
    const counters = async () => (await env0.MAILBOXES.list({ prefix: "rl:" })).keys;

    it("limits authenticated writes per IP and minute", async () => {
      vi.useFakeTimers({ toFake: ["Date"] });
      vi.setSystemTime(new Date("2026-12-02T10:00:05Z"));
      const { id, token } = await mailbox();
      const req = (ip: string) =>
        new Request(BASE + id, { method: "PUT", body: blob(), headers: { Authorization: `Bearer ${token}`, "CF-Connecting-IP": ip } });
      for (let i = 0; i < FALLBACK_WRITES_PER_MINUTE; i++) expect((await handle(req("198.51.100.7"), fallback())).status).toBe(204);
      expect((await handle(req("198.51.100.7"), fallback())).status).toBe(429);
      expect((await handle(req("198.51.100.8"), fallback())).status).toBe(204);
      vi.setSystemTime(new Date("2026-12-02T10:01:05Z"));
      expect((await handle(req("198.51.100.7"), fallback())).status).toBe(204);
      vi.useRealTimers();
    });

    it("keeps no address in KV and lets counters expire", async () => {
      const { id, token } = await mailbox();
      const ip = "192.0.2.44";
      await handle(
        new Request(BASE + id, { method: "PUT", body: blob(), headers: { Authorization: `Bearer ${token}`, "CF-Connecting-IP": ip } }),
        fallback(),
      );
      const keys = await counters();
      expect(keys.length).toBeGreaterThan(0);
      for (const k of keys) {
        expect(k.name).not.toContain(ip);
        expect(k.expiration).toBeLessThanOrEqual(Math.floor(Date.now() / 1000) + 121);
      }
    });

    it("spends no KV write on reads or rejected writes", async () => {
      const { id, token } = await mailbox();
      const other = await mailbox();
      const ip = { "CF-Connecting-IP": "203.0.113.200" };
      const before = (await counters()).length;
      await handle(new Request(BASE + id, { headers: ip }), fallback());
      await handle(new Request(BASE + id, { method: "PUT", body: blob(), headers: { ...ip, Authorization: `Bearer ${other.token}` } }), fallback());
      await handle(new Request(BASE + id, { method: "PUT", body: blob(), headers: ip }), fallback());
      expect((await counters()).length).toBe(before);
      expect(token).toBeTruthy();
    });
  });

  it("keys IPv6 clients by their /64", () => {
    expect(clientKey("2001:db8:1:2:aaaa:bbbb:cccc:dddd")).toBe("2001:db8:1:2::/64");
    expect(clientKey("2001:0db8:0001:0002::1")).toBe("2001:db8:1:2::/64");
    expect(clientKey("2001:db8::1")).toBe("2001:db8:0:0::/64");
    expect(clientKey("::1")).toBe("0:0:0:0::/64");
    expect(clientKey("203.0.113.5")).toBe("203.0.113.5");
    expect(clientKey(null)).toBe("unknown");
  });
});
