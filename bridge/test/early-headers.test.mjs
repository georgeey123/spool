// Response headers must reach the client before the first piece is available.

import assert from 'node:assert/strict'
import { test } from 'node:test'

import { createStreamServer } from '../lib/stream-server.mjs'

test('headers are sent before any body byte is ready', async () => {
  const controller = {
    file: { name: 'movie.mkv', length: 1000 },
    pump: () => new Promise(() => {}) // never produces data
  }
  const server = createStreamServer(controller)
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  const { port } = server.address()

  try {
    const res = await fetch(`http://127.0.0.1:${port}/stream/movie.mkv`, {
      headers: { Range: 'bytes=0-499' },
      signal: AbortSignal.timeout(2000)
    })
    assert.equal(res.status, 206)
    assert.equal(res.headers.get('content-range'), 'bytes 0-499/1000')
    assert.equal(res.headers.get('content-length'), '500')
    await res.body.cancel()
  } finally {
    server.closeAllConnections()
    await new Promise((resolve) => server.close(resolve))
  }
})
