// Automatic plan updates in the browser (the Android app's data/sync/AutoSync): the rules are :core's AutoUpdate via
// WebCore, the encryption WebCrypto (WebMailboxCrypto, checked against the JVM in the compat tests); this file makes
// the requests and decides when. Nothing is requested while both switches are off.
import type { DueCheck, Upload, UploadAnswer } from './core'
import type { Model } from './model'
import { save } from './store'

/** The mailbox server of this build (vite.config.ts: MAILBOX_URL, also in the CSP's connect-src). */
export const MAILBOX_ORIGIN: string = __MAILBOX_ORIGIN__

/** Upload this long after the last change (AutoUpdate.DEBOUNCE_MS). */
const DEBOUNCE_MS = 10_000
const MAX_BLOB = 64 * 1024
const ID = /^[A-Za-z0-9_-]{43}$/
const ETAG = /^[A-Za-z0-9_-]{1,64}$/

type Fetched =
  | { kind: 'blob'; bytes: Uint8Array; etag: string | null }
  | { kind: 'notModified' }
  | { kind: 'missing' }
  | { kind: 'failed'; busy: boolean }

export class AutoSync {
  /** A check of friends' mailboxes runs ("Jetzt prüfen"). */
  checking = false
  private timer: ReturnType<typeof setTimeout> | null = null
  private sending: Promise<void> = Promise.resolve()
  private fetching: Promise<void> | null = null

  constructor(private readonly model: Model, private readonly origin = MAILBOX_ORIGIN) {}

  /** After the model exists: watches commits and the page's visibility, and does what is due now. */
  start() {
    this.model.onCommit = () => this.schedule(DEBOUNCE_MS)
    document.addEventListener('visibilitychange', () => {
      if (document.visibilityState === 'visible') this.foreground()
      else {
        // Leaving the page: don't wait for the debounce (keepalive lets the request finish after it).
        this.cancel()
        void this.sendNow(false, true)
      }
    })
    this.foreground()
  }

  foreground() {
    void this.sendNow().then(() => this.fetchNow(false))
  }

  /** "Jetzt prüfen": every friend's mailbox ([only]: that friend's), gone ones too. */
  checkNow(only: string | null = null): Promise<void> {
    return this.fetchNow(true, only)
  }

  private get sync(): string | null {
    return this.model.stored.sync
  }

  private async setSync(next: string) {
    if (next === this.model.stored.sync) return
    this.model.stored.sync = next
    this.model.emit()
    await save({ sync: next })
  }

  private cancel() {
    if (this.timer) clearTimeout(this.timer)
    this.timer = null
  }

  private schedule(ms: number) {
    this.cancel()
    this.timer = setTimeout(() => { this.timer = null; void this.sendNow() }, ms)
  }

  // ---- sending

  /** Turns sending on (a new mailbox from WebCrypto) and uploads at once. */
  async enableSending() {
    await this.model.core.enableSending()
    await this.model.commit()
    await this.sendNow(true)
  }

  /** Turns sending off: the mailbox is deleted on the server (now, or when back online) and forgotten here. */
  async disableSending() {
    this.model.core.disableSending()
    await this.model.commit()
    await this.sendNow()
  }

  /** "Zugang zurücksetzen": a new key and mailbox, the old one deleted. */
  async resetAccess() {
    await this.model.core.resetAccess()
    await this.model.commit()
    await this.sendNow(true)
  }

  /** Uploads my share if due, then deletes retired mailboxes; one at a time. */
  sendNow(force = false, keepalive = false): Promise<void> {
    this.sending = this.sending.then(() => this.send(force, keepalive)).catch(() => {})
    return this.sending
  }

  private async send(force: boolean, keepalive: boolean) {
    const up = await this.model.core.prepareUpload(this.sync, force)
    if (up) {
      const answer = await this.put(up, keepalive)
      // Applied to the current state (an undo may have replaced it; WebCore ignores a mailbox replaced meanwhile).
      const r = this.model.core.uploadResult(this.sync, up, answer)
      await this.setSync(r.sync)
      if (answer === 'ok' || answer === 'gone') await this.commitQuietly()
      if (r.retryMs > 0) this.schedule(r.retryMs)
    }
    for (const box of this.model.core.retired()) {
      const answer = await this.write('DELETE', box.id, box.token, null, keepalive)
      // "rejected": the token doesn't fit; retrying would never help. "gone": already deleted.
      if (answer === 'ok' || answer === 'rejected' || answer === 'gone') {
        this.model.core.retiredDone(box.id)
        await this.commitQuietly()
      }
    }
  }

  /** Stores a change the sync made itself (the upload check it schedules finds nothing to send: no request). */
  private commitQuietly(): Promise<void> {
    return this.model.commit()
  }

  private put(up: Upload, keepalive: boolean): Promise<UploadAnswer> {
    return this.write('PUT', up.id, up.token, new Uint8Array(up.blob.buffer, up.blob.byteOffset, up.blob.byteLength), keepalive)
  }

  private async write(method: 'PUT' | 'DELETE', id: string, token: string, body: Uint8Array | null, keepalive: boolean): Promise<UploadAnswer> {
    if (!ID.test(id)) return 'rejected'
    try {
      const res = await fetch(`${this.origin}/v1/m/${id}`, {
        method,
        headers: body ? { Authorization: `Bearer ${token}`, 'Content-Type': 'application/octet-stream' } : { Authorization: `Bearer ${token}` },
        // A copy in its own ArrayBuffer (a view into the Kotlin heap's buffer isn't a BodyInit).
        body: body ? body.slice().buffer as ArrayBuffer : null,
        cache: 'no-store',
        credentials: 'omit',
        redirect: 'error',
        referrerPolicy: 'no-referrer',
        keepalive,
      })
      if (res.status === 204 || res.status === 200) return 'ok'
      if (res.status === 410) return 'gone'
      if (res.status === 429 || res.status >= 500) return 'busy'
      return 'rejected'
    } catch {
      return 'offline'
    }
  }

  // ---- receiving

  private fetchNow(force: boolean, only: string | null = null): Promise<void> {
    // One check at a time; a forced one waits for a running one and then runs.
    const run = async () => {
      const due = this.model.core.dueChecks(this.sync, force, only)
      if (!due.length) return
      this.checking = true
      this.model.emit()
      try {
        for (const d of due) await this.check(d)
        await this.setSync(this.model.core.pruneSync(this.sync))
      } finally {
        this.checking = false
        this.model.emit()
      }
    }
    const next = (this.fetching ?? Promise.resolve()).then(run).catch(() => {})
    this.fetching = next.finally(() => { if (this.fetching === next) this.fetching = null })
    return next
  }

  private async check(d: DueCheck) {
    const core = this.model.core
    const r = await this.get(d.id, d.etag)
    switch (r.kind) {
      case 'blob': {
        const res = await core.received(this.sync, d, r.bytes, r.etag)
        // An undo replaced the state while this decrypted: record nothing, the next check fetches again.
        if (core !== this.model.core) return
        await this.setSync(res.sync)
        if (res.outcome === 'UPDATED' || res.outcome === 'UNCHANGED') await this.commitQuietly()
        return
      }
      case 'notModified': return this.setSync(core.notModified(this.sync, d.id))
      case 'missing': return this.setSync(core.missing(this.sync, d.id))
      case 'failed': return this.setSync(core.checkFailed(this.sync, d.id, r.busy))
    }
  }

  private async get(id: string, etag: string | null): Promise<Fetched> {
    if (!ID.test(id)) return { kind: 'failed', busy: true }
    // A simple CORS request (no custom headers, ETag in the query): no preflight per check.
    const url = `${this.origin}/v1/m/${id}` + (etag && ETAG.test(etag) ? `?etag=${etag}` : '')
    try {
      const res = await fetch(url, { cache: 'no-store', credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer' })
      if (res.status === 304) return { kind: 'notModified' }
      if (res.status === 404) return { kind: 'missing' }
      if (res.status !== 200) return { kind: 'failed', busy: true }
      const bytes = await readCapped(res, MAX_BLOB)
      if (!bytes) return { kind: 'failed', busy: true }
      const tag = res.headers.get('ETag')?.replace(/^W\//, '').replace(/^"|"$/g, '') ?? null
      return { kind: 'blob', bytes, etag: tag && ETAG.test(tag) ? tag : null }
    } catch {
      return { kind: 'failed', busy: false }
    }
  }
}

/** The body, or null past [max] bytes: stops reading there (a hostile server can't make the page buffer more). */
async function readCapped(res: Response, max: number): Promise<Uint8Array | null> {
  const length = Number(res.headers.get('Content-Length') ?? 0)
  if (length > max) { void res.body?.cancel(); return null }
  // No stream (an empty body): nothing to cap.
  if (!res.body) return new Uint8Array(await res.arrayBuffer())
  const reader = res.body.getReader()
  const parts: Uint8Array[] = []
  let size = 0
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    size += value.byteLength
    if (size > max) { void reader.cancel(); return null }
    parts.push(value)
  }
  const out = new Uint8Array(size)
  let at = 0
  for (const p of parts) { out.set(p, at); at += p.byteLength }
  return out
}

declare global {
  const __MAILBOX_ORIGIN__: string
}
