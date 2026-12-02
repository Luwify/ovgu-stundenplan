# Mailbox Worker (worker/)

Server side of the automatic plan updates: Cloudflare Worker + KV (free plan), TypeScript, no runtime dependencies.
API, limits and deploy steps: `README.md`. The maintainer deploys; never run `wrangler deploy`, `login`, `kv` commands
against the real account or `delete` yourself.

- `src/index.ts` = entry point, only `export default { fetch }` (workerd rejects any other export of the main module).
  `src/mailbox.ts` = everything else (`handle(request, env)`, exported helpers for the tests). `src/env.d.ts` = the
  bindings (`Cloudflare.Env`).
- The server knows no keys and stores no token: id = SHA-256(token), checked with `crypto.subtle.timingSafeEqual`;
  only canonical base64url ids and tokens (one KV key per id). KV value = the blob, metadata = `{ etag }` only, TTL 180
  days per write. No `console.*` anywhere (a test fails on any console call), `observability.enabled = false`.
- Rate limits: bindings `RL_READ`/`RL_WRITE` when configured; otherwise a per-IP KV counter for authenticated writes only
  (rejected requests and reads never cost a KV write; the free plan has 1,000 writes/day).
- Tests: `npm test` (`@cloudflare/vitest-plugin`, Miniflare; the configured bindings load locally), `npm run check`.
  `scripts/smoke.mjs <url>` checks a deployed or `wrangler dev` instance. `npx wrangler deploy --dry-run --outdir
  <scratch dir>` validates the config without an account.
