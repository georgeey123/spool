# Build Plan

> The project was called VideoStream while this plan was written; it is now
> **Spool**. Names below are kept as they were at the time.

Status: **implemented (v0.1)**. This document is retained as the build record;
see the root README for current usage.

## 1. Context

This plan is based on a Gemini conversation saved as
`https://share.gemini.google/ebYASmXmWKNc` (resolved share:
`https://gemini.google.com/share/c1eb73988009`, title "Scala 80GB Video
Streaming", 5 turns).

Summary of the conversation:

1. The original idea was a Scala service using memory-mapped files and virtual
   memory tricks to download and stream an 80 GB video at the same time.
2. It was clarified that the constraint is **disk**, not RAM: only ~10 GB of
   free SSD space.
3. The refined design is a **zero-storage pass-through proxy**: read bytes from
   the remote source, stream them to the player, never persist them.
4. TCP guarantees in-order delivery, so sequential playback is naturally
   supported.
5. The final design is a **local Scala/http4s server** bound to `localhost`
   that proxies a third-party download link to a player such as VLC/IINA.

This document turns that discussion into an implementation plan.

## 2. Goal

Watch a third-party video from a plain direct HTTP(S) URL with:

- effectively **zero local disk usage**,
- low CPU overhead (no transcoding),
- playback in **IINA** (mpv),
- forward-only playback as the minimum acceptable behavior,
- optional seeking when the origin supports HTTP `Range`,
- a fallback path for containers the player cannot consume directly.

## 3. Decisions

| Decision | Choice | Rationale |
| --- | --- | --- |
| Language/runtime | Scala 3 + http4s (Ember) | Matches the original discussion; good streaming primitives via fs2 |
| Build tool | scala-cli | Single-file app, no sbt project needed |
| Default mode | Pass-through proxy | Lowest CPU, zero disk, least complexity |
| Storage | Zero disk (hard requirement) | Only ~10 GB free; 80 GB file |
| Seeking | Best effort | Works if origin supports `Range`; otherwise forward-only |
| Remux | ffmpeg `-c copy` fallback | Fixes containers without re-encoding |
| Player | IINA via `iina-cli` | Installed; mpv handles HTTP and multiple containers well |
| Link type | Plain direct URL | No cookies/Referer/UA handling in v1 |
| Bind address | `127.0.0.1` only | Local single-user tool |
| Port | Ephemeral (`0`) | Avoids conflicts; real port passed to IINA |

### Why not download and play?

- The file is 8× larger than free disk space.
- A bounded cache would still not allow watching an 80 GB file end to end.

### Why not let IINA open the URL directly?

That is the simplest option and should be tested first. The proxy is still
useful because it:

- gives a stable localhost URL,
- centralizes redirect/header/timeout behavior,
- can add headers later without changing the player invocation,
- provides the `/remux` fallback for incompatible sources.

If the probe shows a directly playable URL, the proxy is effectively a thin
pass-through with negligible overhead.

## 4. Environment (verified)

| Item | Value |
| --- | --- |
| macOS | 15.5 |
| IINA | `/Applications/IINA.app` |
| IINA CLI | `/Applications/IINA.app/Contents/MacOS/iina-cli` |
| ffmpeg / ffprobe | 8.0 (`/opt/homebrew/bin`) |
| Java | 21.0.8 LTS |
| Scala / scala-cli | not installed |
| CPU arch | arm64 |

`iina-cli` supports:

- `--stdin` / `--no-stdin`
- `--mpv-*` option passthrough
- `iina://weblink?url=...` URL scheme

Install the missing build tool:

```bash
brew install scala-cli
```

## 5. Architecture

See [ARCHITECTURE.md](ARCHITECTURE.md) for component diagrams, sequence
diagrams, header contracts, lifecycle, and failure modes.

```
Origin ──HTTP──> Scala proxy (127.0.0.1) ──HTTP──> IINA/mpv
                    │
                    └── /remux: spawn ffmpeg -c copy, stream stdout
```

Two serving paths:

| Path | Purpose | Disk | Seek | CPU |
| --- | --- | --- | --- | --- |
| `/stream` | Pass-through bytes, forward `Range` | none | if origin supports Range | negligible |
| `/remux` | ffmpeg remux to MKV or fragmented MP4 | none (pipe) | no (forward-only) | low (`-c copy`) |

## 6. Project layout (planned)

```text
video-stream/
  README.md
  docs/
    PLAN.md
    ARCHITECTURE.md
    FFMPEG.md
  VideoStream.scala        # not created yet
  scripts/
    probe.sh               # not created yet
```

The implementation is intentionally a single Scala file plus a probe script.

## 7. Phase 0 — Probe the link

Create `scripts/probe.sh "$URL"` and report:

1. Redirect chain, final URL, status.
2. `Content-Type`, `Content-Length`, `Accept-Ranges`, `ETag`,
   `Last-Modified`.
3. Whether a byte-range request returns `206 Partial Content` or `200 OK`.
4. Whether a mid-file range is honored (prevents false positives where the
   origin returns `200` and ignores `Range`).
5. `ffprobe` output: container, video codec, audio codec, duration, resolution.
6. A rough check for `moov` atom placement for MP4 sources.

Sketch:

```bash
curl -sSIL -A "Mozilla/5.0" "$URL"

curl -sS -L -A "Mozilla/5.0" \
  -r 0-1 -D - -o /dev/null "$URL"

curl -sS -L -A "Mozilla/5.0" \
  -r 1000000000-1000000001 --max-filesize 10M \
  -D - -o /dev/null "$URL"

ffprobe -v error -of json \
  -show_entries format=format_name,duration,size:stream=index,codec_type,codec_name,width,height \
  "$URL"
```

### Decision table

| Probe result | Recommended mode |
| --- | --- |
| Directly playable container + codecs (MP4/MKV/WebM with H.264/HEVC/AV1 + AAC/MP3/AC3/Opus) | `/stream` |
| `Range` supported, even if `moov` is at the end | `/stream` (mpv fetches the tail) |
| AVI/FLV/TS/WMV or player-unfriendly codecs | `/remux` |
| No `Range` but playable container | `/stream`, forward-only |
| No `Range` and `moov` at end | Warn: remux startup requires scanning to the end; expect a long delay or failure |

## 8. Phase 1 — Pass-through MVP (`/stream`)

### CLI

```text
--url <URL>          required
--mode proxy|remux   default: proxy
--port <n>           default: 0 (ephemeral)
--open               launch IINA after the server is ready
--no-open            print the URL instead
```

### Server behavior

- Bind `127.0.0.1` only.
- `GET /health` → `200 OK`.
- `GET /stream`:
  - Forward `Range`, `If-Range`, `Accept`, `User-Agent` upstream.
  - Force `Accept-Encoding: identity`.
  - Do not forward `Host`.
  - Follow up to 10 redirects.
  - Preserve `200`/`206`/`416` and the headers:
    `Content-Type`, `Content-Length`, `Content-Range`, `Accept-Ranges`,
    `ETag`, `Last-Modified`, `Cache-Control`.
  - Strip hop-by-hop headers: `Connection`, `Keep-Alive`,
    `Proxy-Authenticate`, `Proxy-Authorization`, `TE`, `Trailer`,
    `Transfer-Encoding`, `Upgrade`.
  - Stream with backpressure; never buffer the whole body.
- `HEAD /stream`:
  - Proxy upstream `HEAD`; if rejected, retry `GET` with
    `Range: bytes=0-0` and discard the body.

### Important http4s detail

Do not return `upstreamResponse.body` from inside `client.run(req).use { ... }`;
the upstream resource is released when `use` returns. Use one of:

- `client.toHttpApp(upstreamReq)`, then adjust headers/body as needed; or
- `client.run(upstreamReq).allocated` and finalize the release **after** the
  body stream completes.

### Lifecycle

- Client disconnect cancels the body stream and aborts the upstream request.
- Log one line per request: status, range, bytes sent, elapsed.
- Never log the full URL if it contains a signed token; log host + path hash.

## 9. Phase 2 — Remux fallback (`/remux`)

Spawn ffmpeg and serve its stdout as an HTTP response. No temp files.

### Default: Matroska (most flexible)

```bash
ffmpeg -hide_banner -loglevel warning -nostdin \
  -fflags +genpts -probesize 5M -analyzeduration 5M \
  -reconnect 1 -reconnect_streamed 1 -reconnect_delay_max 5 \
  -rw_timeout 15000000 \
  -i "$URL" \
  -map 0:v:0? -map 0:a:0? -map 0:s? -c copy \
  -f matroska pipe:1
```

### Optional: fragmented MP4 (MP4-compatible sources only)

```bash
... -map 0:v:0? -map 0:a:0? -c copy \
  -movflags +frag_keyframe+empty_moov+default_base_moof \
  -f mp4 pipe:1
```

### Server behavior

- Content type: `video/x-matroska` or `video/mp4`.
- `Cache-Control: no-store`.
- Read stdout with `fs2.io.readInputStream` on the blocking pool, 64–256 KiB
  chunks.
- Destroy the child process on client disconnect or stream finalization.
- Capture stderr tail; if ffmpeg exits before the first byte, return `502`.
- Do not advertise seeking; this path is forward-only.
- One ffmpeg process per request; reject concurrent `/remux` requests in v1.

ffmpeg flag rationale and container trade-offs are documented in
[FFMPEG.md](FFMPEG.md).

## 10. Phase 3 — IINA integration

Launch after the server binds, using the actual port:

```bash
/Applications/IINA.app/Contents/MacOS/iina-cli --no-stdin \
  --mpv-cache=yes \
  --mpv-demuxer-max-bytes=512MiB \
  --mpv-demuxer-max-back-bytes=64MiB \
  --mpv-demuxer-readahead-secs=30 \
  --mpv-cache-on-disk=no \
  "http://127.0.0.1:<port>/stream"
```

Notes:

- Keep mpv's cache in RAM: `--mpv-cache-on-disk=no`.
- 512 MiB of readahead absorbs jitter while staying far below the 10 GB
  storage constraint.
- `iina-cli` returns immediately after launching the app; do not use
  `--keep-running`.
- If `iina-cli` is unavailable or misbehaves, fall back to
  `open -a IINA "http://127.0.0.1:<port>/stream"`.
- URL-scheme alternative:
  `open "iina://weblink?url=<percent-encoded local URL>"`.

### Server/player lifecycle

- Server runs until Ctrl-C.
- Closing IINA does not need to stop the server in v1.
- Optionally add `--exit-when-idle` later.

## 11. ffmpeg role and performance

Full details in [FFMPEG.md](FFMPEG.md). Summary:

- ffmpeg is **not** in the default hot path.
- Use `-c copy`; never transcode.
- Use fMP4 `empty_moov` flags or Matroska for streamable output.
- Use reconnect/probe flags to improve reliability and startup.
- Do **not** use `-movflags +faststart`; it requires rewriting the file.
- `-hwaccel` is irrelevant without decoding/encoding.

## 12. Validation and acceptance

### Functional

1. `curl -sI http://127.0.0.1:<port>/health` → `200`.
2. `curl -r 0-1023 http://127.0.0.1:<port>/stream` returns the same bytes as
   the origin.
3. `ffprobe http://127.0.0.1:<port>/stream` reports the expected streams.
4. `ffmpeg -t 10 -i http://127.0.0.1:<port>/stream -f null -` decodes cleanly.
5. IINA opens the localhost URL and plays.
6. Killing IINA releases the upstream connection.
7. In remux mode, killing IINA kills the ffmpeg child.
8. If the origin supports `Range`, seeking in IINA works.
9. If the origin does not support `Range`, playback continues forward without
   claiming seek support.

### Resource checks

- No video bytes written to disk (`lsof`, `fs_usage`).
- RAM stays bounded by proxy buffers + mpv's 512 MiB cache.
- CPU remains low in passthrough mode; modest and single-threaded in remux.

### Error cases

- Origin `403`, `404`, `5xx` → pass through and log a short reason.
- Redirect loop → fail with a clear message.
- Expired signed URL → clear error; user supplies a fresh URL.
- `416` from origin → pass through.
- ffmpeg missing → fail with install guidance.
- Port conflict → use ephemeral port by default.

## 13. Risks

| Risk | Impact | Mitigation |
| --- | --- | --- |
| Origin ignores `Range` | No seeking; remux may need a full scan | Probe first; document forward-only |
| MP4 `moov` at end + no Range | Playback may not start until nearly the whole file is read | Prefer Range-capable sources; warn |
| Signed URL expires mid-stream | Playback stops | Refresh URL and restart |
| http4s stream lifetime handled incorrectly | Hung connections or leaked upstream requests | Use `toHttpApp`/`allocated` + finalizer |
| ffmpeg flag/version differences | Startup failures | Pin ffmpeg 8.x; validate with `ffprobe` |
| IINA CLI option changes | Launch flags ignored/fail | Test after IINA updates; fallback to `open -a IINA` |
| Large readahead cache | High RAM use | 512 MiB cap; lower if needed |
| Gemini share API changes | Documentation source only | Plan stands independently |

## 14. Non-goals (v1)

- Disk cache, partial download, resume
- Transcoding, quality selection, subtitles conversion
- HLS/DASH packaging or a web UI
- Authentication, cookies, hotlink-protection headers
- Multiple simultaneous URLs, playlists, queues
- Background service or menu bar app

## 15. Build order

1. Install `scala-cli`; scaffold `VideoStream.scala` with `/health`.
2. Add `/stream` pass-through with redirects, headers, `Range`, and
   disconnect handling.
3. Add `--open` IINA launch and verify playback.
4. Add `scripts/probe.sh`; use it to classify a link.
5. Add `/remux` with ffmpeg process management and cleanup.
6. Harden logging/errors; write usage notes in the README.

The v0.1 implementation covers Phases 1-3, the probe script, and unit tests.

## 16. v0.2 addendum — external torrent bridge

Torrent support was added without embedding a BitTorrent client:

- New CLI input: `--magnet <URI>` with `--bridge-cmd <template>` and
  `--bridge-timeout <seconds>`.
- New `InputSource` ADT: `Direct(uri)` or `Torrent(magnet, bridge config)`.
- `TorrentBridge` starts the externally supplied command, waits for a
  `URL=http://...` line, and passes that URL to the existing proxy/remux stack.
- Bridge process is terminated on shutdown; stdout is drained, stderr inherited.
- Reference WebTorrent bridge lives in `bridge/` and is optional.
- Direct-URL mode remains zero-disk. The reference bridge caches torrent pieces
  on disk; this is documented as an explicit tradeoff.

Tests cover command quoting, URL-line parsing, CLI validation, bridge startup,
early exit, timeout, and process cleanup.

## 17. v0.3 addendum — built-in torrent streaming with a bounded cache

Goal: watch an ~80 GB torrent with ~10 GB free, using about 300 MB of disk.

- `--magnet` / `--torrent` (magnet URI, `.torrent` file, or `.torrent` URL)
  works without `--bridge-cmd`; the CLI builds the bundled bridge command and
  preflights `bridge/node_modules`.
- New options: `--cache-size <MB>` (default 300), `--cache-dir`, `--memory`,
  `--file-index`, `--bridge-script`. They are rejected with `--url` or with a
  custom `--bridge-cmd`.
- The bundled bridge no longer uses WebTorrent's HTTP server. A bounded chunk
  store plus a windowed range server keep downloads a fixed number of pieces
  ahead of each reader and evict played pieces. Backward seeks re-download.
- WebTorrent is pinned to 3.0.21 because the store uses its internals.
- Tests: `npm --prefix bridge test` seeds a generated file locally, streams it
  through an 8 MB cache, checks full/mid/tail/backward-seek bytes, HEAD/416,
  that the cache file never exceeds the cap, and cleanup on SIGTERM. Scala
  tests cover the new CLI options and bundled-command rendering.
