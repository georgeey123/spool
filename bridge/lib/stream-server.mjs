// Range-capable HTTP server for one torrent file, driving a rolling download
// window instead of WebTorrent's built-in server (which selects every piece
// from the requested offset to the end of the file and so downloads without
// bound).
//
// Each HTTP response is a "reader". A reader asks WebTorrent only for the
// pieces in [current piece, current piece + readahead]. The readahead is sized
// so that all readers' windows fit inside the bounded store together.

import http from 'node:http'
import { extname } from 'node:path'

const MIME = {
  '.mkv': 'video/x-matroska',
  '.mk3d': 'video/x-matroska',
  '.webm': 'video/webm',
  '.mp4': 'video/mp4',
  '.m4v': 'video/mp4',
  '.mov': 'video/quicktime',
  '.avi': 'video/x-msvideo',
  '.ts': 'video/mp2t',
  '.m2ts': 'video/mp2t',
  '.mpg': 'video/mpeg',
  '.mpeg': 'video/mpeg',
  '.wmv': 'video/x-ms-wmv',
  '.flv': 'video/x-flv'
}

export function contentType (name) {
  return MIME[extname(name).toLowerCase()] ?? 'application/octet-stream'
}

/**
 * Parse the first range of a `Range` header against a file length.
 * Returns {start, end} (inclusive), null when there is no usable header,
 * or 'unsatisfiable'.
 */
export function parseRange (header, length) {
  if (!header) return null
  const match = /^\s*bytes\s*=\s*(.+)$/i.exec(header)
  if (!match) return null
  const first = match[1].split(',')[0].trim()
  const parts = /^(\d*)\s*-\s*(\d*)$/.exec(first)
  if (!parts) return null
  const [, a, b] = parts
  if (a === '' && b === '') return null
  if (length === 0) return 'unsatisfiable'
  if (a === '') {
    const suffix = Number(b)
    if (suffix === 0) return 'unsatisfiable'
    return { start: Math.max(0, length - suffix), end: length - 1 }
  }
  const start = Number(a)
  if (start >= length) return 'unsatisfiable'
  const end = b === '' ? length - 1 : Math.min(Number(b), length - 1)
  if (end < start) return 'unsatisfiable'
  return { start, end }
}

export class StreamController {
  constructor ({ torrent, file, store, log = () => {} }) {
    this.torrent = torrent
    this.file = file
    this.store = store
    this.log = log
    this.pieceLength = torrent.pieceLength
    this.firstPiece = Math.floor(file.offset / this.pieceLength)
    this.lastPiece = Math.floor((file.offset + Math.max(file.length, 1) - 1) / this.pieceLength)
    this.readers = store.readers
  }

  /** Pieces each reader may select ahead of its current piece. */
  get readahead () {
    const n = Math.max(1, this.readers.size)
    // Leave one slot of slack for the incoming piece; each window also
    // includes the reader's current piece.
    return Math.max(1, Math.floor((this.store.slots - 1) / n) - 1)
  }

  pieceSize (index) {
    return index === this.torrent.pieces.length - 1
      ? this.torrent.lastPieceLength
      : this.pieceLength
  }

  openReader (piece) {
    const reader = { pos: piece, end: piece, sel: null }
    this.readers.add(reader)
    this._rebalance()
    return reader
  }

  moveReader (reader, piece) {
    if (reader.pos === piece && reader.sel) return
    reader.pos = piece
    this._applyWindow(reader)
  }

  closeReader (reader) {
    if (!this.readers.delete(reader)) return
    this._clearSelection(reader)
    this._rebalance()
  }

  _rebalance () {
    for (const r of this.readers) this._applyWindow(r)
  }

  _applyWindow (reader) {
    const end = Math.min(this.lastPiece, reader.pos + this.readahead)
    reader.end = end
    if (reader.sel && reader.sel.from === reader.pos && reader.sel.to === end) return
    this._clearSelection(reader)
    if (this.torrent.destroyed) return
    this.torrent._select(reader.pos, end, 1, null, true)
    reader.sel = { from: reader.pos, to: end }
  }

  _clearSelection (reader) {
    if (!reader.sel) return
    if (!this.torrent.destroyed) {
      this.torrent._deselect(reader.sel.from, reader.sel.to, true)
    }
    reader.sel = null
  }

  /** Resolve when `piece` is verified, or reject if `signal` aborts. */
  waitFor (reader, piece, signal) {
    if (this.torrent.bitfield.get(piece)) return Promise.resolve()
    return new Promise((resolve, reject) => {
      const startedAt = Date.now()
      const onVerified = (index) => {
        if (index === piece) finish(resolve)
      }
      const onAbort = () => finish(() => reject(new Error('aborted')))
      const timer = setInterval(() => {
        // Re-assert the window: selections are garbage-collected once their
        // pieces arrive, and evictions can punch holes in them.
        reader.sel = null
        this._applyWindow(reader)
        const waited = Math.round((Date.now() - startedAt) / 1000)
        this.log(`waiting ${waited}s for piece ${piece} (peers: ${this.torrent.numPeers})`)
      }, 15000)
      const finish = (fn) => {
        clearInterval(timer)
        this.torrent.removeListener('verified', onVerified)
        signal.removeEventListener('abort', onAbort)
        fn()
      }
      this.torrent.on('verified', onVerified)
      signal.addEventListener('abort', onAbort, { once: true })
      // Force a fresh selection so the missing piece is requested even if an
      // older selection already advanced past it.
      reader.sel = null
      this._applyWindow(reader)
      this.torrent.critical(piece, Math.min(piece + 1, this.lastPiece))
      if (this.torrent.bitfield.get(piece)) finish(resolve)
    })
  }

  read (piece, offset, length) {
    return new Promise((resolve, reject) => {
      this.torrent.store.get(piece, { offset, length }, (err, buf) => {
        if (err) {
          if (err.notFound) resolve(null) // evicted between verify and read
          else reject(err)
        } else resolve(buf)
      })
    })
  }

  /** Stream bytes [start, end] of the file to `res`. */
  async pump (res, start, end, signal) {
    const startAbs = this.file.offset + start
    const reader = this.openReader(Math.floor(startAbs / this.pieceLength))
    try {
      let pos = start
      while (pos <= end) {
        if (signal.aborted) return
        const abs = this.file.offset + pos
        const piece = Math.floor(abs / this.pieceLength)
        const offset = abs - piece * this.pieceLength
        const length = Math.min(end - pos + 1, this.pieceSize(piece) - offset)

        this.moveReader(reader, piece)
        await this.waitFor(reader, piece, signal)
        const buf = await this.read(piece, offset, length)
        if (buf === null) continue // evicted; wait for it again

        if (!res.write(buf)) {
          await new Promise((resolve) => {
            const done = () => {
              res.removeListener('drain', done)
              res.removeListener('close', done)
              resolve()
            }
            res.once('drain', done)
            res.once('close', done)
          })
        }
        pos += buf.length
      }
    } finally {
      this.closeReader(reader)
    }
  }
}

export function createStreamServer (controller, { log = () => {} } = {}) {
  const { file } = controller
  const type = contentType(file.name)

  return http.createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1')
    if (url.pathname === '/health') {
      res.writeHead(200, { 'Content-Type': 'text/plain' })
      return res.end('ok\n')
    }
    if (url.pathname !== '/stream' && !url.pathname.startsWith('/stream/')) {
      res.writeHead(404, { 'Content-Type': 'text/plain' })
      return res.end('not found\n')
    }
    if (req.method !== 'GET' && req.method !== 'HEAD') {
      res.writeHead(405, { Allow: 'GET, HEAD' })
      return res.end()
    }

    const range = parseRange(req.headers.range, file.length)
    const headers = {
      'Accept-Ranges': 'bytes',
      'Content-Type': type,
      'Cache-Control': 'no-store'
    }

    if (range === 'unsatisfiable') {
      res.writeHead(416, { ...headers, 'Content-Range': `bytes */${file.length}` })
      return res.end()
    }

    const start = range ? range.start : 0
    const end = range ? range.end : file.length - 1
    headers['Content-Length'] = String(Math.max(0, end - start + 1))
    if (range) headers['Content-Range'] = `bytes ${start}-${end}/${file.length}`
    res.writeHead(range ? 206 : 200, headers)
    // Node holds headers back until the first body byte. The first piece can
    // take a long time on a thin swarm, and the proxy in front gives up on a
    // response whose headers take more than 45 s, so send them now.
    res.flushHeaders()

    if (req.method === 'HEAD' || file.length === 0) return res.end()

    const abort = new AbortController()
    res.on('close', () => abort.abort())

    controller.pump(res, start, end, abort.signal).then(
      () => res.end(),
      (err) => {
        if (!abort.signal.aborted) log(`stream error: ${err.message}`)
        res.destroy()
      }
    )
  })
}
