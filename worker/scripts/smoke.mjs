// Checks a deployed mailbox Worker with plain Node (no npm, no packages):
//   node worker/scripts/smoke.mjs https://<name>.<subdomain>.workers.dev [web app origin]
// Uses one fresh random mailbox (1 KV write, a few reads, 1 delete) and deletes it again.
import { webcrypto as crypto } from 'node:crypto'

const base = (process.argv[2] ?? '').replace(/\/+$/, '')
const local = process.env.SMOKE_ALLOW_HTTP === '1' && /^http:\/\/(127\.0\.0\.1|localhost):\d+$/.test(base)
if (!/^https:\/\/[^/]+$/.test(base) && !local) {
  console.error('usage: node scripts/smoke.mjs https://<worker host>')
  process.exit(2)
}
const origin = process.argv[3] ?? 'https://luwify.github.io'
const b64url = (b) => Buffer.from(b).toString('base64url')
const token = crypto.getRandomValues(new Uint8Array(32))
const id = b64url(new Uint8Array(await crypto.subtle.digest('SHA-256', token)))
const url = `${base}/v1/m/${id}`
const auth = { Authorization: `Bearer ${b64url(token)}` }
const blob = crypto.getRandomValues(new Uint8Array(1065))
blob.set([0x53, 0x50, 0x4d, 0x42, 0x01])

let failed = 0
const check = (name, ok, detail = '') => {
  console.log(`${ok ? 'ok  ' : 'FAIL'} ${name}${detail ? ` (${detail})` : ''}`)
  if (!ok) failed++
}

let r = await fetch(url)
check('unknown mailbox: 404', r.status === 404, r.status)
r = await fetch(url, { method: 'PUT', body: blob })
check('write without token: 401', r.status === 401, r.status)
r = await fetch(url, { method: 'PUT', body: blob, headers: auth })
check('write: 204', r.status === 204, r.status)
const etag = (r.headers.get('ETag') ?? '').replace(/"/g, '')
// KV may take up to a minute to show a new key everywhere; this request usually hits the same location.
r = await fetch(url, { headers: { Origin: origin } })
const body = new Uint8Array(await r.arrayBuffer())
check('read: 200, same bytes', r.status === 200 && Buffer.compare(body, blob) === 0, r.status)
check('read: CORS for the web app', r.headers.get('Access-Control-Allow-Origin') === origin)
check('read: no-store', r.headers.get('Cache-Control') === 'no-store')
r = await fetch(`${url}?etag=${etag}`)
check('read with current ETag: 304', r.status === 304, r.status)
r = await fetch(url, { method: 'OPTIONS', headers: { Origin: origin, 'Access-Control-Request-Method': 'PUT' } })
check('preflight: 204', r.status === 204 && r.headers.get('Access-Control-Allow-Methods') === 'GET, PUT, DELETE', r.status)
r = await fetch(url, { method: 'OPTIONS', headers: { Origin: 'https://example.org' } })
check('preflight from another origin: refused', r.status === 403, r.status)
r = await fetch(url, { method: 'DELETE', headers: auth })
check('delete: 204', r.status === 204, r.status)
console.log(failed ? `${failed} check(s) failed` : 'all checks passed')
process.exit(failed ? 1 : 0)
