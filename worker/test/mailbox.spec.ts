import { env, exports } from "cloudflare:workers";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import dist from "../dist/worker.js";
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
const env0 = env as unknown as Env;
const allow = { limit: async () => ({ success: true }) } as unknown as RateLimit;
const deny = { limit: async () => ({ success: false }) } as unknown as RateLimit;
/** What a dashboard deploy has: the KV binding and the origin, no rate-limit bindings. */
const dashboard = (): Env => ({ ...env0, RL_READ: undefined, RL_WRITE: undefined });

type Fetch = (request: Request, env?: Env) => Promise<Response>;

/**
 * Every request test runs against the TypeScript source (through the configured Worker's entry point, or `handle`
 * with another env) and against dist/worker.js, the file pasted into the dashboard.
 */
const targets: [string, Fetch][] = [
  ["src", (r, e) => (e ? handle(r, e) : exports.default.fetch(r))],
  ["dist/worker.js", (r, e) => (dist as { fetch(r: Request, e: Env): Promise<Response> }).fetch(r, e ?? env0)],
];

function randomIp(): string {
  const b = crypto.getRandomValues(new Uint8Array(3));
  return `10.${b[0]}.${b[1]}.${b[2]}`;
}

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

let spies: ReturnType<typeof vi.spyOn>[] = [];
beforeEach(() => {
  spies = (["log", "info", "warn", "error", "debug"] as const).map((m) => vi.spyOn(console, m));
});
afterEach(() => {
  // The Worker never logs: no request, id, IP or content ends up in Cloudflare's log stream.
  for (const s of spies) expect(s).not.toHaveBeenCalled();
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe.each(targets)("%s", (_, fetchWith) => {
  // Each request comes from its own address unless a test sets one, so the real rate-limit binding (which works in
  // Miniflare too) doesn't throttle the suite.
  const call = (path: string, init: RequestInit = {}, e?: Env) => {
    const request = new Request(BASE + path, init);
    if (!request.headers.has("CF-Connecting-IP")) request.headers.set("CF-Connecting-IP", randomIp());
    return fetchWith(request, e);
  };
  const put = (id: string, token: string | null, body: BodyInit, headers: Record<string, string> = {}, e?: Env) =>
    call(id, { method: "PUT", body, headers: { ...(token ? { Authorization: `Bearer ${token}` } : {}), ...headers } }, e);

  describe("ids and paths", () => {
    it("answers 404 off the API path and 400 for malformed ids", async () => {
      expect((await fetchWith(new Request("https://mailbox.example/"))).status).toBe(404);
      expect((await call("abc")).status).toBe(400);
      expect((await call("a".repeat(44))).status).toBe(400);
      expect((await call("a".repeat(42) + "!")).status).toBe(400);
    });

    it("accepts only the canonical base64url form of 32 bytes", async () => {
      const { id, token } = await mailbox();
      // 43 characters hold 258 bits: the last one has 2 unused bits, so a neighbouring letter decodes to the same
      // bytes. Only the canonical spelling is a mailbox (one KV key per id), for ids and tokens alike.
      const abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
      const alias = (s: string) => s.slice(0, 42) + abc[abc.indexOf(s[42]) + 1];
      expect(fromBase64Url(alias(id))).toEqual(fromBase64Url(id));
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

    it("says so when the KV binding is missing", async () => {
      const { id } = await mailbox();
      const r = await call(id, {}, { ...dashboard(), MAILBOXES: undefined as unknown as KVNamespace });
      expect(r.status).toBe(500);
      expect(await r.text()).toBe("KV binding MAILBOXES is missing");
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
      const r = await call(id, { method: "PUT", body: stream, headers: { Authorization: `Bearer ${token}` } }, {
        ...env0,
        RL_WRITE: allow,
      });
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

    it("never takes a deleted mailbox back (tombstone: PUT 410, GET 404)", async () => {
      const { id, token } = await mailbox();
      await put(id, token, blob());
      expect((await call(id, { method: "DELETE", headers: { Authorization: `Bearer ${token}` } })).status).toBe(204);
      // A device with an old copy of the token (a restored backup, a second phone) can't bring it back.
      expect((await put(id, token, blob())).status).toBe(410);
      expect((await call(id)).status).toBe(404);
      // The tombstone holds nothing: no content, only the flag.
      const { value, metadata } = await env0.MAILBOXES.getWithMetadata(id, { type: "arrayBuffer" });
      expect((value as ArrayBuffer).byteLength).toBe(0);
      expect(metadata).toEqual({ deleted: true });
      // Without the token nothing changes: 401/403 before the tombstone matters.
      const other = await mailbox();
      expect((await put(id, other.token, blob())).status).toBe(403);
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

    it("accepts a comma-separated list of origins", async () => {
      const { id } = await mailbox();
      const e = { ...dashboard(), ALLOWED_ORIGINS: " http://localhost:4173 , https://luwify.github.io" };
      for (const origin of ["http://localhost:4173", ORIGIN]) {
        const r = await call(id, { method: "OPTIONS", headers: { Origin: origin } }, e);
        expect(r.headers.get("Access-Control-Allow-Origin")).toBe(origin);
      }
    });
  });

  describe("rate limits", () => {
    it("uses the bindings when they are configured", async () => {
      const { id, token } = await mailbox();
      const auth = { Authorization: `Bearer ${token}` };
      const w = await call(id, { method: "PUT", body: blob(), headers: auth }, { ...env0, RL_WRITE: deny });
      expect(w.status).toBe(429);
      expect(w.headers.get("Retry-After")).toBe("60");
      expect((await call(id, {}, { ...env0, RL_READ: deny })).status).toBe(429);
      expect((await call(id, { method: "DELETE", headers: auth }, { ...env0, RL_WRITE: deny })).status).toBe(429);
    });

    describe("fallback without bindings (dashboard deploy)", () => {
      const counters = async () => (await env0.MAILBOXES.list({ prefix: "rl:" })).keys;

      it("limits authenticated writes per IP and minute", async () => {
        vi.useFakeTimers({ toFake: ["Date"] });
        vi.setSystemTime(new Date("2026-12-02T10:00:05Z"));
        const { id, token } = await mailbox();
        const write = (ip: string) =>
          put(id, token, blob(), { "CF-Connecting-IP": ip }, dashboard()).then((r) => r.status);
        const [a, b] = [randomIp(), randomIp()];
        for (let i = 0; i < FALLBACK_WRITES_PER_MINUTE; i++) expect(await write(a)).toBe(204);
        expect(await write(a)).toBe(429);
        expect(await write(b)).toBe(204);
        vi.setSystemTime(new Date("2026-12-02T10:01:05Z"));
        expect(await write(a)).toBe(204);
      });

      it("keeps no address in KV and lets counters expire", async () => {
        const { id, token } = await mailbox();
        const ip = "192.0.2.44";
        await put(id, token, blob(), { "CF-Connecting-IP": ip }, dashboard());
        const keys = await counters();
        expect(keys.length).toBeGreaterThan(0);
        for (const k of keys) {
          expect(k.name).not.toContain(ip);
          expect(k.expiration).toBeLessThanOrEqual(Math.floor(Date.now() / 1000) + 121);
        }
      });

      it("spends no KV write on reads or rejected writes", async () => {
        const { id } = await mailbox();
        const other = await mailbox();
        const ip = { "CF-Connecting-IP": "203.0.113.200" };
        const before = (await counters()).length;
        await call(id, { headers: ip }, dashboard());
        await put(id, other.token, blob(), ip, dashboard());
        await put(id, null, blob(), ip, dashboard());
        expect((await counters()).length).toBe(before);
      });
    });
  });
});

describe("helpers (src)", () => {
  it("loads the rate-limit bindings configured in wrangler.toml", () => {
    expect(typeof env0.RL_READ?.limit).toBe("function");
    expect(typeof env0.RL_WRITE?.limit).toBe("function");
  });

  it("checks ids", async () => {
    expect(validId((await mailbox()).id)).toBe(true);
    expect(validId("A".repeat(42) + "B")).toBe(false);
    expect(validId("A".repeat(43))).toBe(true);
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
