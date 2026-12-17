#!/usr/bin/env node

// Spool torrent bridge.
//
// Turns a magnet URI / .torrent into a loopback HTTP URL while keeping at most
// --cache-size of pieces on disk (default 300 MB). Pieces are downloaded just
// ahead of the player and discarded once played; seeking backwards simply
// downloads the needed pieces again.

import fs from 'node:fs'
import { mkdtemp } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import process from 'node:process'
import WebTorrent from 'webtorrent'

import { boundedStore, MIN_SLOTS, slotCount } from './lib/bounded-store.mjs'
import { StreamController, createStreamServer } from './lib/stream-server.mjs'

const MB = 1024 * 1024
const DEFAULT_CACHE_MB = 300

const USAGE = `Usage: webtorrent-bridge.mjs --magnet <URI|file.torrent|URL> [options]

Options:
  --magnet <id>         Magnet URI, path to a .torrent file, or .torrent URL
  --port <0-65535>      Local HTTP port (default: 0 = ephemeral)
  --index <n>           File index to stream (default: largest file)
  --cache-size <MB>     Max piece cache size (default: ${DEFAULT_CACHE_MB})
  --cache-dir <dir>     Where the cache file lives (default: temporary directory)
  --memory              Keep the piece cache in RAM instead of on disk
  --peer <host:port>    Add a peer directly (repeatable)
  --tracker <url>       Extra tracker (repeatable); defaults are added when the
                        magnet has none
  --no-default-trackers Do not add the built-in public trackers
  --offline             Disable DHT, trackers and LSD (use with --peer)
  --stats <seconds>     Progress log interval on stderr (default: 10, 0 = off)
  --help, -h            Show this help

The bridge prints one readiness line to stdout:
  URL=http://127.0.0.1:<port>/stream/<file name>

All diagnostics go to stderr. Disk use is bounded by --cache-size (rounded down
to whole pieces, minimum ${MIN_SLOTS} pieces); the cache file is deleted on exit.`

function log (message) {
  console.error(`[bridge] ${message}`)
}

function fail (message) {
  log(message)
  process.exit(1)
}

function parseArgs (argv) {
  const options = {
    magnet: null,
    port: 0,
    index: null,
    cacheMb: DEFAULT_CACHE_MB,
    cacheDir: null,
    memory: false,
    peers: [],
    trackers: [],
    defaultTrackers: true,
    offline: false,
    stats: 10,
    help: false
  }

  const number = (name, raw, { min, max, integer = true }) => {
    const value = Number(raw)
    if (raw === '' || !Number.isFinite(value) || (integer && !Number.isInteger(value)) ||
        value < min || value > max) {
      fail(`invalid value '${raw}' for ${name}`)
    }
    return value
  }

  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i]
    const equals = arg.startsWith('--') ? arg.indexOf('=') : -1
    const name = equals >= 0 ? arg.slice(0, equals) : arg
    const inline = equals >= 0 ? arg.slice(equals + 1) : undefined

    const takeValue = () => {
      if (inline !== undefined) return inline
      i += 1
      if (i >= argv.length) fail(`missing value for ${name}`)
      return argv[i]
    }

    switch (name) {
      case '--magnet':
      case '--torrent':
        options.magnet = takeValue()
        break
      case '--port':
        options.port = number(name, takeValue(), { min: 0, max: 65535 })
        break
      case '--index':
        options.index = number(name, takeValue(), { min: 0, max: Number.MAX_SAFE_INTEGER })
        break
      case '--cache-size':
        options.cacheMb = number(name, takeValue(), { min: 1, max: 1024 * 1024, integer: false })
        break
      case '--cache-dir':
      case '--out': // v0.2 name
        options.cacheDir = takeValue()
        break
      case '--memory':
        options.memory = true
        break
      case '--peer':
        options.peers.push(takeValue())
        break
      case '--tracker':
        options.trackers.push(takeValue())
        break
      case '--no-default-trackers':
        options.defaultTrackers = false
        break
      case '--offline':
        options.offline = true
        break
      case '--stats':
        options.stats = number(name, takeValue(), { min: 0, max: 3600 })
        break
      case '--help':
      case '-h':
        options.help = true
        break
      default:
        if (name.startsWith('-')) fail(`unknown option: ${name}`)
        if (options.magnet !== null) fail(`unexpected argument: ${arg}`)
        options.magnet = arg
    }
  }

  options.magnet ??= process.env.SPOOL_MAGNET || null
  return options
}

function torrentId (raw) {
  // A local .torrent file is read here so WebTorrent never treats the path as
  // a URL. Magnets and http(s) .torrent URLs pass through unchanged.
  if (!raw.startsWith('magnet:') && !/^https?:\/\//i.test(raw) && fs.existsSync(raw)) {
    return fs.readFileSync(raw)
  }
  return raw
}

// Used only when the magnet carries no trackers of its own (e.g. a trimmed
// link), so peer discovery does not depend on DHT alone.
const DEFAULT_TRACKERS = [
  'udp://tracker.opentrackr.org:1337/announce',
  'udp://tracker.torrent.eu.org:451/announce',
  'udp://open.stealth.si:80/announce',
  'udp://exodus.desync.com:6969/announce',
  'udp://tracker.qu.ax:6969/announce'
]

function extraTrackers (id) {
  const given = options.trackers
  const isMagnet = typeof id === 'string' && id.startsWith('magnet:')
  const hasOwn = isMagnet && /[?&]tr=/.test(id)
  if (given.length > 0) return given
  if (isMagnet && !hasOwn && options.defaultTrackers && !options.offline) {
    return DEFAULT_TRACKERS
  }
  return []
}

function formatBytes (n) {
  if (n >= 1024 * MB) return `${(n / (1024 * MB)).toFixed(2)} GB`
  return `${(n / MB).toFixed(1)} MB`
}

const options = parseArgs(process.argv.slice(2))
if (options.help) {
  console.log(USAGE)
  process.exit(0)
}
if (!options.magnet) {
  console.error(USAGE)
  process.exit(2)
}

let ownedCacheDir = null
let cacheDir = null
if (!options.memory) {
  if (options.cacheDir) {
    fs.mkdirSync(options.cacheDir, { recursive: true })
    cacheDir = options.cacheDir
  } else {
    cacheDir = await mkdtemp(join(tmpdir(), 'spool-torrent-'))
    ownedCacheDir = cacheDir
  }
}

let store = null
const client = new WebTorrent(
  options.offline ? { dht: false, tracker: false, lsd: false, natUpnp: false, natPmp: false } : {}
)

let httpServer = null
let closing = false

function cleanupFiles () {
  // Runs on every exit path; the store also deletes its file when closed.
  try { store?._shutdown(true, () => {}) } catch {}
  if (ownedCacheDir) {
    try { fs.rmSync(ownedCacheDir, { recursive: true, force: true }) } catch {}
  }
}

function shutdown (signal) {
  if (closing) return
  closing = true
  log(`received ${signal}; shutting down`)
  try { httpServer?.close() } catch {}
  try { client.destroy() } catch {}
  setTimeout(() => process.exit(0), 200).unref()
}

process.on('SIGINT', () => shutdown('SIGINT'))
process.on('SIGTERM', () => shutdown('SIGTERM'))
process.on('SIGHUP', () => shutdown('SIGHUP'))
process.on('exit', cleanupFiles)

client.on('error', (error) => fail(`torrent client error: ${error.message}`))

const cacheBytes = Math.floor(options.cacheMb * MB)
const Store = boundedStore({
  cacheBytes,
  cacheDir,
  memory: options.memory,
  onCreate: (created) => { store = created }
})

log(options.memory
  ? `piece cache: RAM, up to ${formatBytes(cacheBytes)}`
  : `piece cache: ${cacheDir} (up to ${formatBytes(cacheBytes)})`)
log('fetching torrent metadata...')

const id = torrentId(options.magnet)
const announce = extraTrackers(id)
if (announce.length > 0) {
  log(`adding ${announce.length} tracker(s)` +
    (options.trackers.length > 0 ? '' : ' (magnet has none)'))
}

const torrent = client.add(id, {
  announce,
  store: Store,
  storeCacheSlots: 0, // no extra in-memory LRU on top of the bounded store
  deselect: true, // download nothing until a reader asks for it
  strategy: 'sequential',
  path: cacheDir ?? tmpdir()
})

torrent.on('error', (error) => fail(`torrent error: ${error.message}`))
torrent.on('warning', (warning) => log(`warning: ${warning.message ?? warning}`))
torrent.on('infoHash', () => {
  for (const peer of options.peers) torrent.addPeer(peer)
})
const metadataWait = setInterval(() => {
  const dhtNodes = client.dht?.nodes?.toArray?.().length ?? 0
  log(`still waiting for metadata (peers: ${torrent.numPeers}, DHT nodes: ${dhtNodes})`)
  if (!options.offline && torrent.numPeers === 0 && dhtNodes === 0) {
    log('no peers and no DHT nodes: UDP may be blocked on this network (VPN/firewall?)')
  }
}, 20000)
metadataWait.unref()
torrent.once('metadata', () => clearInterval(metadataWait))
torrent.on('metadata', () => {
  const slots = slotCount(cacheBytes, torrent.pieceLength)
  log(`metadata: ${torrent.name} (${formatBytes(torrent.length)}, ` +
    `${torrent.pieces.length} pieces of ${formatBytes(torrent.pieceLength)})`)
  if (Math.floor(cacheBytes / torrent.pieceLength) < MIN_SLOTS) {
    log(`warning: --cache-size is smaller than ${MIN_SLOTS} pieces; ` +
      `using ${formatBytes(slots * torrent.pieceLength)} instead`)
  }
})

torrent.once('ready', () => {
  const files = torrent.files
  if (!files || files.length === 0) fail('torrent contains no files')

  let file
  if (options.index !== null) {
    file = files[options.index]
    if (!file) fail(`file index ${options.index} is out of range (0-${files.length - 1})`)
  } else {
    file = files.reduce((largest, f) => (f.length > largest.length ? f : largest))
  }
  if (files.length > 1) {
    files.forEach((f, i) => log(`  [${i}] ${f.path} (${formatBytes(f.length)})${f === file ? '  <- streaming' : ''}`))
  }

  const controller = new StreamController({ torrent, file, store, log })
  httpServer = createStreamServer(controller, { log })
  httpServer.on('error', (error) => fail(`HTTP server error: ${error.message}`))

  httpServer.listen(options.port, '127.0.0.1', () => {
    const { port } = httpServer.address()
    const url = `http://127.0.0.1:${port}/stream/${encodeURIComponent(file.name)}`
    log(`streaming ${file.name} (${formatBytes(file.length)}); cache holds ` +
      `${store.slots} pieces = ${formatBytes(store.capacityBytes)}`)
    console.log(`URL=${url}`)
  })

  if (options.stats > 0) {
    setInterval(() => {
      const positions = [...store.readers].map((r) => r.pos - controller.firstPiece)
      const total = controller.lastPiece - controller.firstPiece + 1
      log(`peers=${torrent.numPeers} down=${formatBytes(torrent.downloadSpeed)}/s ` +
        `cache=${formatBytes(store.usedBytes)}/${formatBytes(store.capacityBytes)} ` +
        `evicted=${store.evictions} readers=${store.readers.size}` +
        (positions.length ? ` at piece ${positions.join(',')}/${total}` : ''))
    }, options.stats * 1000).unref()
  }
})
