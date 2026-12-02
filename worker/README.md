# Mailbox Worker (automatic plan updates)

A Cloudflare Worker + KV that stores one end-to-end encrypted blob per mailbox, so friends' apps can fetch a plan
update without a new QR code. The apps encrypt before uploading (AES-256-GCM); the key travels only in the QR/file
share and never reaches this server. The Worker sees encrypted bytes, their size, when they change and IP addresses.

## API
`/v1/m/{id}`, `id` = base64url (43 characters, canonical) of SHA-256(write token).

| Request | Answer |
|---|---|
| `GET` (optional `?etag=<etag>`) | 200 blob + `ETag`, 304 if `etag` is current, 404 |
| `PUT` + `Authorization: Bearer <token>` (32 bytes, base64url), body ≤ 64 KiB starting with `SPMB` 0x01 | 204 + `ETag`; 401 no/unusable token, 403 token doesn't hash to the id, 400 not an envelope, 413 too large, 410 the mailbox was deleted (never written again) |
| `DELETE` + the same header | 204 (also when nothing was there); leaves a tombstone for 2 years (GET 404, PUT 410) |
| `OPTIONS` | CORS preflight for `ALLOWED_ORIGINS` only |

Every write sets the expiry to 180 days. 429 (rate limit) and 503 (KV error, e.g. the free plan's daily write quota)
carry `Retry-After: 60`. All answers are `Cache-Control: no-store`. The Worker never logs.

Rate limits per IP (IPv6: per /64), per Cloudflare location: 120 reads and 20 writes a minute with the rate-limit
bindings. Without them, authenticated writes are counted in KV (key = part of a SHA-256 of the address, expires after
2 minutes; 1 read + 1 write per allowed write), reads aren't limited.

## Files
- `src/` (TypeScript) is the source of truth; `test/` runs every request test against `src/` and against
  `dist/worker.js`.
- `dist/worker.js` is generated (`npm run build`): one plain ES module, no imports, only `export default { fetch }`.
  It is what gets pasted into the dashboard. `npm test` fails when it doesn't match a fresh build of `src/`.
- `wrangler.toml` is for local development and the tests (it declares the rate-limit bindings, which a dashboard
  deploy doesn't have: there the Worker uses the KV counter).

## Development
Node: the one Kotlin/JS downloads (`export PATH=$(ls -d ~/.gradle/nodejs/node-*/ | head -1)bin:$PATH`).

```sh
npm ci
npm run build       # src/ -> dist/worker.js
npm test            # dist check + vitest inside the Workers runtime (Miniflare)
npm run check       # tsc
npx wrangler dev    # local server on http://localhost:8787
```

## Deploy in the Cloudflare dashboard (free plan, no npm)
Menu names as of 2026-12; Cloudflare moves them now and then.

1. Account: sign up / log in at dash.cloudflare.com. No domain is needed.
2. KV namespace: **Storage & databases → Workers KV → Create** (namespace / instance), name it e.g.
   `stundenplan-mailboxes`.
3. Worker: **Compute → Workers & Pages → Create → Worker → Start with Hello World**, name it (the name is part of
   the URL `https://<name>.<account subdomain>.workers.dev`, which ends up in the apps: pick a neutral one), **Deploy**.
   If the account has no workers.dev subdomain yet, the dashboard asks for one: also neutral.
4. Code: on the Worker, **Edit code**, select everything in `worker.js`, paste the whole of `worker/dist/worker.js`,
   **Deploy**.
5. KV binding: Worker → **Bindings → Add binding → KV namespace**: variable name `MAILBOXES` (exactly), namespace =
   the one from step 2 → **Add binding** / **Deploy**.
6. CORS origin: Worker → **Settings → Variables and Secrets → Add**: type **Text**, name `ALLOWED_ORIGINS`, value
   `https://luwify.github.io` (several origins: comma-separated) → **Deploy**.
7. No logs: Worker → **Settings → Observability**: Workers Logs **disabled**, Traces **disabled**, Logpush off; no
   Tail Workers. **Settings → Domains & Routes**: workers.dev **enabled**, Preview URLs **disabled**.
8. Check it (a throwaway mailbox, deleted again), with either
   - curl: `worker/scripts/smoke.sh https://<name>.<subdomain>.workers.dev` (needs curl, openssl, coreutils), or
   - Node, no packages: `node worker/scripts/smoke.mjs https://<name>.<subdomain>.workers.dev`
     (Node from `~/.gradle/nodejs/node-*/bin/` works).

   Both end with `all checks passed`. `KV binding MAILBOXES is missing` = step 5 isn't done or not deployed.

Updating: paste the new `dist/worker.js` (step 4). Removing everything: delete the Worker (Settings → Delete) and the
KV namespace.

## Deploy with Wrangler (alternative)
`npx wrangler login`, `npx wrangler kv namespace create MAILBOXES` (put the id into `wrangler.toml`),
`npx wrangler deploy` (with the rate-limit bindings; if the plan refuses them, delete both `[[ratelimits]]` blocks),
then the smoke check above.
