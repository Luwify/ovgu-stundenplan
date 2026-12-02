import { defineConfig, type Plugin } from 'vite'
import preact from '@preact/preset-vite'
import { readFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = fileURLToPath(new URL('.', import.meta.url))

const version = process.env.APP_VERSION ?? `dev-${new Date().toISOString().slice(0, 10)}`

// The mailbox server of the automatic updates (worker/): a bare https origin (http only to this machine, for tests).
// It goes into the code and into the CSP's connect-src; nothing else may be contacted.
const mailboxOrigin = (process.env.MAILBOX_URL ?? 'https://stundenplan-mailbox.luwify.workers.dev').replace(/\/$/, '')
if (!/^https:\/\/[a-z0-9-]+(\.[a-z0-9-]+)+$/.test(mailboxOrigin) && !/^http:\/\/(127\.0\.0\.1|localhost)(:\d{1,5})?$/.test(mailboxOrigin)) {
  throw new Error(`MAILBOX_URL must be a bare https origin: ${mailboxOrigin}`)
}

/** Allows exactly the mailbox server in the CSP (connect-src), next to 'self'. */
function mailboxCsp(): Plugin {
  return {
    name: 'stundenplan-mailbox-csp',
    transformIndexHtml(html) {
      const out = html.replace("connect-src 'self';", `connect-src 'self' ${mailboxOrigin};`)
      if (out === html) throw new Error("index.html: CSP connect-src 'self'; not found")
      return out
    },
  }
}

/** Writes dist/sw.js from src/sw.template.js with the list of built files and a version derived from their content. */
function serviceWorker(): Plugin {
  return {
    name: 'stundenplan-sw',
    apply: 'build',
    generateBundle(_, bundle) {
      const files = Object.keys(bundle).filter((f) => !f.endsWith('.map'))
      const statics = ['icons/icon-192.png', 'icons/icon-512.png', 'icons/apple-touch-icon.png', 'icons/favicon-32.png', 'manifest.webmanifest']
      const assets = ['./', './index.html', ...[...files.filter((f) => f !== 'index.html'), ...statics].map((f) => `./${f}`)]
      const hash = createHash('sha256')
      for (const f of files) {
        const o = bundle[f]
        hash.update(f).update(o.type === 'chunk' ? o.code : typeof o.source === 'string' ? o.source : Buffer.from(o.source))
      }
      const template = readFileSync(resolve(here, 'src/sw.template.js'), 'utf8')
      this.emitFile({
        type: 'asset',
        fileName: 'sw.js',
        source: template.replace("'__VERSION__'", JSON.stringify(`${version}-${hash.digest('hex').slice(0, 12)}`)).replace('__ASSETS__', JSON.stringify(assets)),
      })
    },
  }
}

export default defineConfig({
  base: './',
  plugins: [preact(), serviceWorker(), mailboxCsp()],
  define: { __APP_VERSION__: JSON.stringify(version), __MAILBOX_ORIGIN__: JSON.stringify(mailboxOrigin) },
  build: { target: 'safari15', sourcemap: false, chunkSizeWarningLimit: 900 },
  server: { host: '127.0.0.1' },
})
