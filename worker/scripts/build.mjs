// Builds dist/worker.js: the Worker as one plain ES module (no imports, no dependencies) to paste into the
// Cloudflare dashboard's editor. src/ stays the source of truth.
//   node scripts/build.mjs           write dist/worker.js
//   node scripts/build.mjs --check   fail if dist/worker.js differs from a fresh build (run by `npm test`)
import { build } from 'esbuild'
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('..', import.meta.url))
const target = `${root}dist/worker.js`
const banner = [
  '// Stundenplan MD mailbox Worker (automatic plan updates, end-to-end encrypted).',
  '// GENERATED from worker/src by worker/scripts/build.mjs: do not edit; change src/ and run `npm run build`.',
  '// Deploy: paste this whole file into the Cloudflare dashboard editor (worker/README.md).',
  '// License: GPL-3.0-or-later.',
].join('\n')

const result = await build({
  absWorkingDir: root,
  entryPoints: ['src/index.ts'],
  bundle: true,
  format: 'esm',
  platform: 'neutral',
  target: 'es2022',
  charset: 'utf8',
  legalComments: 'none',
  banner: { js: banner },
  write: false,
  logLevel: 'silent',
})
const code = result.outputFiles[0].text

// The dashboard takes one module: nothing may be imported or required, and the only export is the handler.
if (/^\s*import[\s{*"']/m.test(code) || /\bimport\s*\(/.test(code) || /\brequire\s*\(/.test(code)) {
  throw new Error('dist/worker.js would import something')
}
const exports = (code.match(/^export\b[^;]*;?/gm) ?? []).map((e) => e.replace(/\s+/g, ' '))
if (exports.length !== 1 || !/^export \{ \w+ as default \};?$/.test(exports[0])) {
  throw new Error(`dist/worker.js must export only the default handler, got: ${exports.join(' | ')}`)
}

if (process.argv.includes('--check')) {
  let current = ''
  try { current = readFileSync(target, 'utf8') } catch {}
  if (current !== code) {
    console.error('dist/worker.js is out of date: run `npm run build` in worker/ and commit it.')
    process.exit(1)
  }
  console.log('dist/worker.js matches src/')
} else {
  mkdirSync(`${root}dist`, { recursive: true })
  writeFileSync(target, code)
  console.log(`wrote dist/worker.js (${code.length} bytes)`)
}
