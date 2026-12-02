import { type BrowserContext, type Page, type Route, expect, test } from '@playwright/test'
import { createHash } from 'node:crypto'
import { mkdirSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { NOW, captureShare, importMyPlan, people, pick } from './helpers'

// Automatic updates between two browsers (two people), against an in-memory mailbox that answers like worker/ does
// (token = SHA-256 preimage of the id, ETag from the content, 404, CORS for the page's origin). The Worker itself has
// its own tests (worker/test); here the web app's side: switches, requests, encryption, applying, status.

const OUT = join(dirname(fileURLToPath(import.meta.url)), '../android-check')
const SERVER = 'https://stundenplan-mailbox.luwify.workers.dev'
const PAGE_ORIGIN = 'http://127.0.0.1:4173'

const b64url = (b: Buffer) => b.toString('base64url')

class FakeMailbox {
  boxes = new Map<string, Buffer>()
  log: string[] = []

  /** Playwright's WebKit can't fulfill a routed request with 304: there the blob comes again (applied as unchanged). */
  constructor(private readonly can304: boolean) {}

  private etag(b: Buffer) {
    return b64url(createHash('sha256').update(b).digest().subarray(0, 16))
  }

  async handle(route: Route) {
    const req = route.request()
    const url = new URL(req.url())
    // Like the Worker's ALLOWED_ORIGINS, a fixed list (WebKit's routed preflight doesn't show the Origin header).
    const cors = { 'Access-Control-Allow-Origin': PAGE_ORIGIN, 'Access-Control-Expose-Headers': 'ETag, Retry-After', Vary: 'Origin' }
    const headers = { 'Cache-Control': 'no-store', ...cors }
    if (req.method() === 'OPTIONS') {
      return route.fulfill({ status: 204, headers: { ...headers, 'Access-Control-Allow-Methods': 'GET, PUT, DELETE', 'Access-Control-Allow-Headers': 'Authorization, Content-Type', 'Access-Control-Max-Age': '600' } })
    }
    const id = /^\/v1\/m\/([A-Za-z0-9_-]{43})$/.exec(url.pathname)?.[1]
    this.log.push(`${req.method()} ${id ?? url.pathname}${url.search}`)
    if (!id) return route.fulfill({ status: 404, headers })
    if (req.method() === 'GET') {
      const b = this.boxes.get(id)
      if (!b) return route.fulfill({ status: 404, headers })
      const etag = this.etag(b)
      if (this.can304 && url.searchParams.get('etag') === etag) return route.fulfill({ status: 304, headers: { ...headers, ETag: `"${etag}"` } })
      return route.fulfill({ status: 200, body: b, headers: { ...headers, ETag: `"${etag}"`, 'Content-Type': 'application/octet-stream' } })
    }
    const token = /^Bearer ([A-Za-z0-9_-]{43})$/.exec(req.headers()['authorization'] ?? '')?.[1]
    if (!token) return route.fulfill({ status: 401, headers })
    if (b64url(createHash('sha256').update(Buffer.from(token, 'base64url')).digest()) !== id) return route.fulfill({ status: 403, headers })
    if (req.method() === 'DELETE') { this.boxes.delete(id); return route.fulfill({ status: 204, headers }) }
    const body = req.postDataBuffer() ?? Buffer.alloc(0)
    if (body.length > 65536) return route.fulfill({ status: 413, headers })
    if (body.subarray(0, 5).toString('latin1') !== 'SPMB\x01') return route.fulfill({ status: 400, headers })
    this.boxes.set(id, body)
    return route.fulfill({ status: 204, headers: { ...headers, ETag: `"${this.etag(body)}"` } })
  }

  async attach(ctx: BrowserContext) {
    await ctx.route(`${SERVER}/**`, (r) => this.handle(r))
  }
}

/** The page with a controllable clock (the upload waits 10 s after a change; "gone" needs an hour). */
async function openAt(page: Page) {
  await page.clock.install({ time: NOW })
  await page.goto('/')
}

async function openAutoUpdates(page: Page) {
  await page.getByRole('button', { name: 'Einstellungen' }).click()
  await page.getByTestId('auto-updates').click()
  return page.getByRole('dialog', { name: 'Automatische Updates' })
}

// Playwright's WebKit doesn't route requests of a page its service worker controls (sw.js passes other origins through
// untouched anyway: app.spec.ts tests the service worker).
test.use({ serviceWorkers: 'block' })

test.describe('automatic updates', () => {
  test.beforeEach(({}, info) => {
    test.skip(info.project.name !== 'ipad-pro11-landscape' && info.project.name !== 'chromium-phone', 'one WebKit and one Chromium run')
  })

  test('off by default: the page explains it and nothing is requested', async ({ page, context, browserName }) => {
    const server = new FakeMailbox(browserName !== 'webkit')
    await server.attach(context)
    await openAt(page)
    await importMyPlan(page)
    const auto = await openAutoUpdates(page)
    await expect(auto.getByRole('switch', { name: /Meinen Plan automatisch aktualisieren/ })).not.toBeChecked()
    await expect(auto.getByRole('switch', { name: /Pläne von Freunden automatisch abrufen/ })).not.toBeChecked()
    await expect(auto.getByText('Verschlüsselung und was der Server sieht')).toBeVisible()
    await expect(auto.getByText(/Ende zu Ende/)).toBeVisible()
    await expect(auto.getByText(/Was der Server trotzdem sieht/)).toBeVisible()
    await expect(auto.getByText(/Dein Postfach wird auf dem Server gelöscht/)).toBeVisible()
    await expect(auto.getByRole('button', { name: 'Zugang zurücksetzen' })).toBeDisabled()
    await page.reload()
    await page.clock.runFor(60_000)
    expect(server.log).toEqual([])
    // The CSP allows exactly this server besides the page itself.
    const csp = await page.locator('meta[http-equiv="Content-Security-Policy"]').getAttribute('content')
    expect(csp).toContain(`connect-src 'self' ${SERVER};`)
  })

  test('a change reaches a friend, encrypted; turning off deletes the mailbox', async ({ page, browser, browserName }, info) => {
    const server = new FakeMailbox(browserName !== 'webkit')
    // Alex sends.
    const alex = page
    await server.attach(alex.context())
    await captureShare(alex)
    await openAt(alex)
    await importMyPlan(alex)
    let auto = await openAutoUpdates(alex)
    const send = auto.getByRole('switch', { name: /Meinen Plan automatisch aktualisieren/ })
    await send.click()
    // No share name yet: asked first.
    await alex.getByRole('textbox', { name: 'Name' }).fill('Alex')
    await alex.getByRole('button', { name: 'Speichern' }).click()
    await expect(send).not.toBeChecked()
    await send.click()
    await expect(send).toBeChecked()
    await expect(auto.getByTestId('auto-send-status')).toContainText('Zuletzt hochgeladen gerade eben')
    expect(server.log.filter((l) => l.startsWith('PUT'))).toHaveLength(1)
    const [id, blob] = [...server.boxes.entries()][0]
    // The server holds an envelope, nothing readable.
    expect(blob.subarray(0, 5).toString('latin1')).toBe('SPMB\x01')
    expect(blob.length % 1024).toBe((13 + 12 + 16) % 1024)
    expect(blob.toString('latin1')).not.toContain('Alex')
    await alex.keyboard.press('Escape')
    await alex.keyboard.press('Escape')

    // A file share asks "Mit automatischen Updates" (on) and carries the mailbox (format 6).
    const list = await people(alex)
    await list.getByRole('button', { name: 'Teilen' }).click()
    const ask = alex.getByRole('dialog', { name: 'Plan als Datei teilen' })
    await expect(ask.getByRole('switch', { name: /Mit automatischen Updates/ })).toBeChecked()
    await ask.getByRole('button', { name: 'Teilen' }).click()
    await expect.poll(() => alex.evaluate(() => (window as unknown as { __shared: unknown[] }).__shared.length)).toBe(1)
    const shared = Buffer.from(await alex.evaluate(() => (window as unknown as { __shared: { b64: string }[] }).__shared[0].b64), 'base64')
    expect(shared.subarray(0, 5).toString('latin1')).toBe('SPMD\x06')
    const file = join(tmpdir(), `alex-updates-${process.pid}-${info.project.name}.stundenplan`)
    writeFileSync(file, shared)

    // Sam receives: the import dialog offers receiving (unticked).
    const samCtx = await browser.newContext({ ...info.project.use, baseURL: PAGE_ORIGIN, serviceWorkers: 'block' })
    await server.attach(samCtx)
    const sam = await samCtx.newPage()
    await openAt(sam)
    const samList = await people(sam)
    await samList.getByRole('button', { name: /Hinzufügen/ }).click()
    await pick(sam, () => sam.getByRole('button', { name: /Datei auswählen/ }).click(), file)
    const offer = sam.getByTestId('receive-updates').getByRole('checkbox')
    await expect(offer).not.toBeChecked()
    await offer.check()
    await sam.getByRole('dialog').getByRole('button', { name: 'Hinzufügen', exact: true }).click()
    await expect(sam.locator('.snackbar')).toContainText('Alex')

    // Alex renames themself: uploaded 10 s later, with a higher seq. Alex's clock stands still from the change on (a
    // loaded machine can take 10 real seconds for the next steps).
    auto = await openAutoUpdates(alex)
    await alex.keyboard.press('Escape')
    await alex.getByRole('button', { name: /Dein Name für Freunde/ }).click()
    await alex.getByRole('textbox', { name: 'Name' }).fill('Alex B.')
    await alex.clock.pauseAt(await alex.evaluate(() => Date.now() + 200))
    await alex.getByRole('button', { name: 'Speichern' }).click()
    await alex.keyboard.press('Escape')
    expect(server.log.filter((l) => l.startsWith('PUT'))).toHaveLength(1)
    await alex.clock.runFor(11_000)
    await expect.poll(() => server.log.filter((l) => l.startsWith('PUT')).length).toBe(2)
    await alex.clock.resume()

    // Sam checks now: the plan is updated, the status says so.
    const samPeople = await people(sam)
    await samPeople.getByText('Alex', { exact: true }).click()
    await sam.getByRole('button', { name: 'Details' }).click()
    const details = sam.getByRole('dialog')
    await details.getByRole('button', { name: 'Jetzt prüfen' }).click()
    await expect(details.getByTestId('friend-updates')).toHaveAttribute('data-kind', 'OK')
    await expect(details.getByText(/Automatisch aktualisiert/)).toBeVisible()
    await expect(details.getByText(/Zuletzt geprüft/)).toBeVisible()
    await sam.keyboard.press('Escape')
    await expect((await people(sam)).getByText('Alex B.')).toBeVisible()
    if (await sam.locator('.drawer').isVisible()) await sam.keyboard.press('Escape')

    // For the JVM: the web's blob and the share with its key (e2e.sh opens it with javax.crypto).
    mkdirSync(OUT, { recursive: true })
    writeFileSync(join(OUT, `mailbox-${info.project.name}.blob`), server.boxes.get(id)!)
    writeFileSync(join(OUT, `mailbox-${info.project.name}.stundenplan`), shared)

    // A second check within 30 minutes asks nothing; after it, with the ETag: 304.
    const gets = () => server.log.filter((l) => l.startsWith('GET')).length
    const before = gets()
    await sam.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))
    await sam.clock.runFor(1000)
    expect(gets()).toBe(before)
    await sam.clock.runFor(31 * 60_000)
    await sam.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))
    await expect.poll(() => gets()).toBe(before + 1)
    expect(server.log.at(-1)).toMatch(/\?etag=[A-Za-z0-9_-]+$/)

    // A file of Alex's without updates: Sam's dialog says their automatic updates would end (Sam cancels).
    if (await alex.locator('.drawer').isVisible()) await alex.keyboard.press('Escape')
    await (await people(alex)).getByRole('button', { name: 'Teilen' }).click()
    const ask2 = alex.getByRole('dialog', { name: 'Plan als Datei teilen' })
    await ask2.getByRole('switch', { name: /Mit automatischen Updates/ }).click()
    await ask2.getByRole('button', { name: 'Teilen' }).click()
    await expect.poll(() => alex.evaluate(() => (window as unknown as { __shared: unknown[] }).__shared.length)).toBe(2)
    const plain = Buffer.from(await alex.evaluate(() => (window as unknown as { __shared: { b64: string }[] }).__shared[1].b64), 'base64')
    expect(plain[4]).toBeLessThan(6) // no mailbox: the lowest file version
    const plainFile = join(tmpdir(), `alex-plain-${process.pid}-${info.project.name}.stundenplan`)
    writeFileSync(plainFile, plain)
    if (await alex.locator('.drawer').isVisible()) await alex.keyboard.press('Escape')
    await (await people(sam)).getByRole('button', { name: /Hinzufügen/ }).click()
    await pick(sam, () => sam.getByRole('button', { name: /Datei auswählen/ }).click(), plainFile)
    await expect(sam.getByTestId('updates-change')).toContainText('enden damit')
    await sam.getByRole('dialog').getByRole('button', { name: 'Abbrechen' }).click()
    if (await sam.locator('.drawer').isVisible()) await sam.keyboard.press('Escape')

    // Alex turns sending off: the mailbox is deleted; Sam sees "nicht mehr verfügbar" after two misses an hour apart.
    auto = await openAutoUpdates(alex)
    await auto.getByRole('switch', { name: /Meinen Plan automatisch aktualisieren/ }).click()
    await alex.getByRole('button', { name: 'Abschalten' }).click()
    await expect.poll(() => server.boxes.size).toBe(0)
    expect(server.log.at(-1)).toBe(`DELETE ${id}`)
    await sam.getByRole('button', { name: 'Details' }).click()
    await sam.getByRole('dialog').getByRole('button', { name: 'Jetzt prüfen' }).click()
    await sam.clock.runFor(61 * 60_000)
    await sam.getByRole('dialog').getByRole('button', { name: 'Jetzt prüfen' }).click()
    await expect(sam.getByRole('dialog').getByTestId('friend-updates')).toHaveAttribute('data-kind', 'GONE')
    await expect(sam.getByRole('dialog').getByText(/nicht mehr verfügbar/)).toBeVisible()
    await samCtx.close()
  })

  test('a blob under another key is never applied', async ({ page, browser, browserName }, info) => {
    const server = new FakeMailbox(browserName !== 'webkit')
    await server.attach(page.context())
    await captureShare(page)
    await openAt(page)
    await importMyPlan(page)
    const auto = await openAutoUpdates(page)
    await auto.getByRole('switch', { name: /Meinen Plan automatisch aktualisieren/ }).click()
    await page.getByRole('textbox', { name: 'Name' }).fill('Alex')
    await page.getByRole('button', { name: 'Speichern' }).click()
    await auto.getByRole('switch', { name: /Meinen Plan automatisch aktualisieren/ }).click()
    await expect.poll(() => server.boxes.size).toBe(1)
    await page.keyboard.press('Escape')
    await page.keyboard.press('Escape')
    const list = await people(page)
    await list.getByRole('button', { name: 'Teilen' }).click()
    await page.getByRole('dialog', { name: 'Plan als Datei teilen' }).getByRole('button', { name: 'Teilen' }).click()
    await expect.poll(() => page.evaluate(() => (window as unknown as { __shared: unknown[] }).__shared.length)).toBe(1)
    const file = join(tmpdir(), `alex-forged-${process.pid}-${info.project.name}.stundenplan`)
    writeFileSync(file, Buffer.from(await page.evaluate(() => (window as unknown as { __shared: { b64: string }[] }).__shared[0].b64), 'base64'))

    // The server swaps in an envelope with a newer seq that wasn't sealed with the key.
    const [id, blob] = [...server.boxes.entries()][0]
    const forged = Buffer.from(blob)
    forged.writeBigUInt64BE(forged.readBigUInt64BE(5) + 1000n, 5)
    server.boxes.set(id, forged)

    const ctx = await browser.newContext({ ...info.project.use, baseURL: PAGE_ORIGIN, serviceWorkers: 'block' })
    await server.attach(ctx)
    const sam = await ctx.newPage()
    await openAt(sam)
    await (await people(sam)).getByRole('button', { name: /Hinzufügen/ }).click()
    await pick(sam, () => sam.getByRole('button', { name: /Datei auswählen/ }).click(), file)
    await sam.getByTestId('receive-updates').getByRole('checkbox').check()
    await sam.getByRole('dialog').getByRole('button', { name: 'Hinzufügen', exact: true }).click()
    await (await people(sam)).getByText('Alex', { exact: true }).click()
    await sam.getByRole('button', { name: 'Details' }).click()
    await sam.getByRole('dialog').getByRole('button', { name: 'Jetzt prüfen' }).click()
    await expect(sam.getByRole('dialog').getByTestId('friend-updates')).toHaveAttribute('data-kind', 'BROKEN')
    await expect(sam.getByRole('dialog').getByText(/konnte nicht gelesen werden/)).toBeVisible()
    await ctx.close()
  })
})
