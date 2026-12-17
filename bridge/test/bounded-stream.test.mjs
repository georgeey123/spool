// End-to-end: seed a generated file from a local WebTorrent client, stream it
// through the bridge with a small cache, and check bytes, seeking, and that the
// cache file never grows past the cap.
//
//   npm --prefix bridge test

import { spawn } from 'node:child_process'
import { createHash, randomBytes } from 'node:crypto'
import fs from 'node:fs'
import { tmpdir } from 'node:os'
import { join, dirname } from 'node:path'
import { after, before, test } from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import WebTorrent from 'webtorrent'

import { parseRange } from '../lib/stream-server.mjs'

const here = dirname(fileURLToPath(import.meta.url))
const bridgeScript = join(here, '..', 'webtorrent-bridge.mjs')

const MB = 1024 * 1024
const PIECE = 1 * MB
const FILE_SIZE = 40 * MB + 12345 // not a multiple of the piece length
const CACHE_MB = 8

let work, data, seeder, bridge, url, cacheDir
let maxCacheBytes = 0
let monitor

function sha (buf) {
  return createHash('sha256').update(buf).digest('hex')
}

async function fetchBytes (headers = {}) {
  const res = await fetch(url, { headers })
  const body = Buffer.from(await res.arrayBuffer())
  return { res, body }
}

before(async () => {
  work = fs.mkdtempSync(join(tmpdir(), 'vs-bridge-test-'))
  cacheDir = join(work, 'cache')
  data = randomBytes(FILE_SIZE)
  const source = join(work, 'movie.mkv')
  fs.writeFileSync(source, data)

  seeder = new WebTorrent({ dht: false, tracker: false, lsd: false, natUpnp: false, natPmp: false })
  const torrent = await new Promise((resolve, reject) => {
    seeder.on('error', reject)
    seeder.seed(source, { pieceLength: PIECE, announce: [] }, resolve)
  })
  const torrentFile = join(work, 'movie.torrent')
  fs.writeFileSync(torrentFile, torrent.torrentFile)
  const port = seeder.address().port

  bridge = spawn(process.execPath, [
    bridgeScript,
    '--magnet', torrentFile,
    '--offline',
    '--peer', `127.0.0.1:${port}`,
    '--cache-size', String(CACHE_MB),
    '--cache-dir', cacheDir,
    '--stats', '0'
  ], { stdio: ['ignore', 'pipe', 'pipe'] })

  let stderr = ''
  bridge.stderr.on('data', (d) => { stderr += d })

  url = await new Promise((resolve, reject) => {
    let buffered = ''
    const timer = setTimeout(() => reject(new Error(`no URL line; stderr:\n${stderr}`)), 30000)
    bridge.stdout.on('data', (d) => {
      buffered += d
      const m = /^URL=(\S+)$/m.exec(buffered)
      if (m) { clearTimeout(timer); resolve(m[1]) }
    })
    bridge.on('exit', (code) => reject(new Error(`bridge exited ${code}; stderr:\n${stderr}`)))
  })

  monitor = setInterval(() => {
    try {
      const st = fs.statSync(join(cacheDir, 'pieces.bin'))
      maxCacheBytes = Math.max(maxCacheBytes, st.size, st.blocks * 512)
    } catch {}
  }, 5)
})

after(async () => {
  clearInterval(monitor)
  if (bridge && bridge.exitCode === null) bridge.kill('SIGKILL')
  await new Promise((resolve) => seeder ? seeder.destroy(resolve) : resolve())
  fs.rmSync(work, { recursive: true, force: true })
})

test('parseRange handles the common forms', () => {
  assert.deepEqual(parseRange('bytes=0-9', 100), { start: 0, end: 9 })
  assert.deepEqual(parseRange('bytes=90-', 100), { start: 90, end: 99 })
  assert.deepEqual(parseRange('bytes=-10', 100), { start: 90, end: 99 })
  assert.deepEqual(parseRange('bytes=50-1000', 100), { start: 50, end: 99 })
  assert.deepEqual(parseRange('bytes=0-1,5-6', 100), { start: 0, end: 1 })
  assert.equal(parseRange('bytes=100-', 100), 'unsatisfiable')
  assert.equal(parseRange('bytes=9-1', 100), 'unsatisfiable')
  assert.equal(parseRange(undefined, 100), null)
  assert.equal(parseRange('items=0-1', 100), null)
})

test('streams the whole file byte-for-byte', async () => {
  const { res, body } = await fetchBytes()
  assert.equal(res.status, 200)
  assert.equal(res.headers.get('accept-ranges'), 'bytes')
  assert.equal(res.headers.get('content-type'), 'video/x-matroska')
  assert.equal(Number(res.headers.get('content-length')), FILE_SIZE)
  assert.equal(body.length, FILE_SIZE)
  assert.equal(sha(body), sha(data))
})

test('serves a mid-file range', async () => {
  const start = 30 * MB + 777
  const end = start + 3 * MB
  const { res, body } = await fetchBytes({ Range: `bytes=${start}-${end}` })
  assert.equal(res.status, 206)
  assert.equal(res.headers.get('content-range'), `bytes ${start}-${end}/${FILE_SIZE}`)
  assert.equal(sha(body), sha(data.subarray(start, end + 1)))
})

test('backward seek re-downloads evicted pieces', async () => {
  const { res, body } = await fetchBytes({ Range: 'bytes=1000-2500000' })
  assert.equal(res.status, 206)
  assert.equal(sha(body), sha(data.subarray(1000, 2500001)))
})

test('serves the tail (container index) range', async () => {
  const { res, body } = await fetchBytes({ Range: 'bytes=-65536' })
  assert.equal(res.status, 206)
  assert.equal(sha(body), sha(data.subarray(FILE_SIZE - 65536)))
})

test('HEAD and unsatisfiable ranges', async () => {
  const head = await fetch(url, { method: 'HEAD' })
  assert.equal(head.status, 200)
  assert.equal(Number(head.headers.get('content-length')), FILE_SIZE)
  const bad = await fetch(url, { headers: { Range: `bytes=${FILE_SIZE}-` } })
  assert.equal(bad.status, 416)
  assert.equal(bad.headers.get('content-range'), `bytes */${FILE_SIZE}`)
})

test('cache never exceeded the configured size', () => {
  assert.ok(maxCacheBytes > 0, 'cache file should have been used')
  assert.ok(maxCacheBytes <= CACHE_MB * MB,
    `cache peaked at ${maxCacheBytes} bytes, cap is ${CACHE_MB * MB}`)
})

test('SIGTERM removes the cache file', async () => {
  const exited = new Promise((resolve) => bridge.once('exit', resolve))
  bridge.kill('SIGTERM')
  await exited
  assert.equal(fs.existsSync(join(cacheDir, 'pieces.bin')), false)
})
