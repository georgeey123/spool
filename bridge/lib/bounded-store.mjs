// Bounded, rolling chunk store for WebTorrent.
//
// Holds at most `slots` pieces (cache size / piece length) in one fixed-size
// slot file (or in RAM). When a new piece arrives and every slot is taken, a
// victim is evicted and handed back to WebTorrent as "unverified", so the piece
// is downloaded again if a reader ever needs it (e.g. after a backward seek).
//
// Eviction order:
//   1. pieces no active reader needs (behind the playhead, or outside every
//      readahead window), least recently used first;
//   2. otherwise the needed piece furthest ahead of its reader.
// A reader's current piece and pieces with in-flight reads are never evicted.
//
// Implements the abstract-chunk-store interface (get/put/close/destroy).
// Relies on WebTorrent 3.0.x internals (`torrent._markUnverified`), which is
// why the bridge pins an exact webtorrent version.

import fs from 'node:fs'
import { join } from 'node:path'

export const MIN_SLOTS = 4

export function slotCount (cacheBytes, pieceLength) {
  return Math.max(MIN_SLOTS, Math.floor(cacheBytes / pieceLength))
}

function notFound (index) {
  const err = new Error(`Chunk not found: ${index}`)
  err.notFound = true
  return err
}

export class BoundedChunkStore {
  /**
   * Called by WebTorrent as `new Store(pieceLength, opts)`.
   * Extra settings (see `boundedStore`): { cacheBytes, cacheDir, memory, onEvict, onCreate }
   */
  constructor (chunkLength, opts = {}) {
    this.chunkLength = Number(chunkLength)
    if (!this.chunkLength) throw new Error('First argument must be a chunk length')

    this.torrent = opts.torrent ?? null
    this.length = Number(opts.length) || Infinity
    this.lastChunkIndex = this.length === Infinity
      ? Infinity
      : Math.ceil(this.length / this.chunkLength) - 1
    this.lastChunkLength = this.length === Infinity
      ? this.chunkLength
      : (this.length % this.chunkLength) || this.chunkLength

    this.slots = slotCount(opts.cacheBytes ?? 300 * 1024 * 1024, this.chunkLength)
    this.capacityBytes = this.slots * this.chunkLength
    this.memory = Boolean(opts.memory)
    this.onEvict = opts.onEvict ?? null
    opts.onCreate?.(this)

    this.pieceToSlot = new Map() // piece index -> slot
    this.slotPiece = new Array(this.slots).fill(-1)
    this.slotLength = new Array(this.slots).fill(0)
    this.lastUsed = new Map() // piece index -> tick
    this.inflight = new Map() // piece index -> pending reads
    this.free = []
    for (let i = this.slots - 1; i >= 0; i--) this.free.push(i)
    this.tick = 0
    this.evictions = 0
    this.closed = false

    /** @type {Set<{pos: number, end: number}>} readers registered by the HTTP server */
    this.readers = new Set()

    if (this.memory) {
      this.buffers = new Array(this.slots).fill(null)
      this.path = null
      this.fd = null
    } else {
      if (!opts.cacheDir) throw new Error('cacheDir is required for the disk-backed store')
      this.path = join(opts.cacheDir, 'pieces.bin')
      this.fd = fs.openSync(this.path, 'w+')
    }
  }

  get usedBytes () {
    let total = 0
    for (const len of this.slotLength) total += len
    return total
  }

  get storedPieces () {
    return this.pieceToSlot.size
  }

  has (index) {
    return this.pieceToSlot.has(index)
  }

  put (index, buf, cb = () => {}) {
    if (this.closed) return queueMicrotask(() => cb(new Error('Storage is closed')))

    const expected = index === this.lastChunkIndex ? this.lastChunkLength : this.chunkLength
    if (buf.length !== expected) {
      return queueMicrotask(() => cb(new Error(`Chunk ${index} length must be ${expected}`)))
    }

    let slot = this.pieceToSlot.get(index)
    if (slot === undefined) {
      slot = this.free.length > 0 ? this.free.pop() : this._evictOne(index)
      if (slot === undefined) {
        return queueMicrotask(() => cb(new Error('bounded store has no evictable slot')))
      }
      this.pieceToSlot.set(index, slot)
      this.slotPiece[slot] = index
    }
    this.slotLength[slot] = buf.length
    this._touch(index)

    if (this.memory) {
      this.buffers[slot] = Buffer.from(buf)
      return queueMicrotask(() => cb(null))
    }

    this._pin(index) // a pending write must not have its slot reused
    fs.write(this.fd, buf, 0, buf.length, slot * this.chunkLength, (err) => {
      this._unpin(index)
      if (err) return cb(err)
      cb(null)
    })
  }

  get (index, opts, cb = () => {}) {
    if (typeof opts === 'function') return this.get(index, null, opts)
    if (this.closed) return queueMicrotask(() => cb(new Error('Storage is closed')))

    const slot = this.pieceToSlot.get(index)
    if (slot === undefined) return queueMicrotask(() => cb(notFound(index)))

    const pieceLength = this.slotLength[slot]
    const offset = opts?.offset ?? 0
    const length = opts?.length ?? (pieceLength - offset)
    if (offset < 0 || length < 0 || offset + length > pieceLength) {
      return queueMicrotask(() => cb(new Error(`invalid read of piece ${index}`)))
    }
    this._touch(index)

    if (this.memory) {
      const buf = this.buffers[slot].subarray(offset, offset + length)
      return queueMicrotask(() => cb(null, buf))
    }

    this._pin(index)
    const out = Buffer.allocUnsafe(length)
    fs.read(this.fd, out, 0, length, slot * this.chunkLength + offset, (err, bytesRead) => {
      this._unpin(index)
      if (err) return cb(err)
      if (this.slotPiece[slot] !== index) return cb(notFound(index)) // evicted mid-read
      cb(null, bytesRead === length ? out : out.subarray(0, bytesRead))
    })
  }

  close (cb = () => {}) {
    this._shutdown(false, cb)
  }

  destroy (cb = () => {}) {
    this._shutdown(true, cb)
  }

  /** Close the store and delete the slot file. Safe to call more than once. */
  _shutdown (_destroy, cb) {
    if (this.closed) return queueMicrotask(() => cb(null))
    this.closed = true
    this.buffers = null
    if (this.fd !== null) {
      try { fs.closeSync(this.fd) } catch {}
      this.fd = null
    }
    if (this.path) {
      try { fs.unlinkSync(this.path) } catch {}
    }
    queueMicrotask(() => cb(null))
  }

  _touch (index) {
    this.lastUsed.set(index, ++this.tick)
  }

  _pin (index) {
    this.inflight.set(index, (this.inflight.get(index) ?? 0) + 1)
  }

  _unpin (index) {
    const n = (this.inflight.get(index) ?? 1) - 1
    if (n <= 0) this.inflight.delete(index)
    else this.inflight.set(index, n)
  }

  /** Distance ahead of the nearest reader whose window contains `index`, or -1. */
  _neededDistance (index) {
    let best = -1
    for (const r of this.readers) {
      if (index >= r.pos && index <= r.end) {
        const d = index - r.pos
        if (best === -1 || d < best) best = d
      }
    }
    return best
  }

  _isProtected (index, incoming) {
    if (index === incoming) return true
    if (this.inflight.has(index)) return true
    for (const r of this.readers) if (r.pos === index) return true
    return false
  }

  _evictOne (incoming) {
    let lruVictim
    let lruTick = Infinity
    let aheadVictim
    let aheadDistance = -1

    for (const [piece] of this.pieceToSlot) {
      if (this._isProtected(piece, incoming)) continue
      const distance = this._neededDistance(piece)
      if (distance === -1) {
        const t = this.lastUsed.get(piece) ?? 0
        if (t < lruTick) { lruTick = t; lruVictim = piece }
      } else if (distance > aheadDistance) {
        aheadDistance = distance
        aheadVictim = piece
      }
    }

    const victim = lruVictim ?? aheadVictim
    if (victim === undefined) return undefined

    const slot = this.pieceToSlot.get(victim)
    this.pieceToSlot.delete(victim)
    this.lastUsed.delete(victim)
    this.slotPiece[slot] = -1
    this.slotLength[slot] = 0
    if (this.memory) this.buffers[slot] = null
    this.evictions++

    // Tell WebTorrent the piece is gone so it is re-downloaded when needed and
    // never served to peers from a reused slot.
    if (this.torrent && !this.torrent.destroyed) this.torrent._markUnverified(victim)
    this.onEvict?.(victim)
    return slot
  }
}

/** Factory so per-run settings reach the class WebTorrent instantiates. */
export function boundedStore (settings) {
  return class extends BoundedChunkStore {
    constructor (chunkLength, opts) {
      super(chunkLength, { ...opts, ...settings })
    }
  }
}
