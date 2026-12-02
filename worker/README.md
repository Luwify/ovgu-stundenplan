# Mailbox Worker (automatic plan updates)

A Cloudflare Worker + KV that stores one end-to-end encrypted blob per mailbox, so friends' apps can fetch a plan
update without a new QR code. The apps encrypt before uploading (AES-256-GCM); the key travels only in the QR/file
share and never reaches this server. The Worker sees encrypted bytes, their size, when they change and IP addresses.

## API
`/v1/m/{id}`, `id` = base64url (43 characters, canonical) of SHA-256(write token).

| Request | Answer |
|---|---|
| `GET` (optional `?etag=<etag>`) | 200 blob + `ETag`, 304 if `etag` is current, 404 |
| `PUT` + `Authorization: Bearer <token>` (32 bytes, base64url), body ≤ 64 KiB starting with `SPMB` 0x01 | 204 + `ETag`; 401 no/unusable token, 403 token doesn't hash to the id, 400 not an envelope, 413 too large |
| `DELETE` + the same header | 204 (also when nothing was there) |
| `OPTIONS` | CORS preflight for `ALLOWED_ORIGINS` only |

Every write sets the expiry to 180 days. 429 (rate limit) and 503 (KV error, e.g. the free plan's daily write quota)
carry `Retry-After: 60`. All answers are `Cache-Control: no-store`. The Worker never logs.

Rate limits per IP (IPv6: per /64), per Cloudflare location: 120 reads and 20 writes a minute with the rate-limit
bindings. Without them, authenticated writes are counted in KV (key = part of a SHA-256 of the address, expires after
2 minutes; 1 read + 1 write per allowed write), reads aren't limited.

## Development
Node: the one Kotlin/JS downloads (`export PATH=$(ls -d ~/.gradle/nodejs/node-*/ | head -1)bin:$PATH`).

```sh
npm ci
npm test            # vitest inside the Workers runtime (Miniflare)
npm run check       # tsc
npx wrangler dev    # local server on http://localhost:8787
node scripts/smoke.mjs https://<worker host>   # checks a deployed Worker (one throwaway mailbox)
```

## Deploy (Cloudflare free plan)
1. Create a free Cloudflare account. No domain is needed (the Worker runs on `*.workers.dev`).
2. In `worker/`: `npm ci`, then `npx wrangler login` (opens the browser to authorize Wrangler).
3. `npx wrangler kv namespace create MAILBOXES` and put the printed `id` into `wrangler.toml`
   (`[[kv_namespaces]]`, replacing `REPLACE_WITH_KV_NAMESPACE_ID`). The id is not a secret.
4. Optional: change `name` in `wrangler.toml`. The URL is `https://<name>.<account subdomain>.workers.dev`, and both
   parts end up in the apps, so pick neutral names. Wrangler asks for the account subdomain on the first deploy if
   the account has none yet.
5. `npx wrangler deploy`. If it refuses the `[[ratelimits]]` blocks (not available on the plan), delete both blocks
   and deploy again: the Worker then uses the KV fallback.
6. `node scripts/smoke.mjs https://<name>.<subdomain>.workers.dev` must print `all checks passed`.
7. In the dashboard (Workers & Pages → the Worker → Settings → Observability): Workers Logs and Traces off, no
   Logpush, no tail Workers.

Updating: `npx wrangler deploy` again. Removing everything: `npx wrangler delete` and
`npx wrangler kv namespace delete --binding MAILBOXES`.
