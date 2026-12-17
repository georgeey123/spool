# Architecture

Status: **implemented (v0.3)**.

## 1. Summary

Spool is a single-user, localhost HTTP proxy. It exposes a small number of
local endpoints and streams remote video bytes to a local player without writing
direct-URL video to disk.

Sources enter through one of two input paths:

- **Direct** — a fixed HTTP(S) URL.
- **Torrent** — a magnet URI or `.torrent` handed to a bridge process (the
  bundled WebTorrent bridge by default, or any `--bridge-cmd`), which exposes the
  selected file as a loopback HTTP URL. Spool then treats that URL as a
  normal source. The bundled bridge keeps at most `--cache-size` (default
  300 MB) of pieces on disk: it downloads just ahead of the player and discards
  pieces once played.

Two delivery modes share the same outer shell:

- **Proxy mode** — forwards the request to the origin and pipes the response
  body back to the player, preserving HTTP range semantics.
- **Remux mode** — launches ffmpeg with `-c copy`, reads the source, and streams
  a player-friendly container (Matroska or fragmented MP4) from ffmpeg's stdout.

```text
┌──────────────────┐        HTTPS        ┌──────────────────────────┐
│  Direct origin   │◄───────────────────►│  Scala 3 + http4s app    │
└──────────────────┘                     │  127.0.0.1:<port>        │
                                         │                          │
┌──────────────────┐   HTTP (loopback)   │  /health                 │
│ Torrent bridge   │◄───────────────────►│  /stream  (proxy)        │
│ (bounded cache)  │                     │  /remux   (ffmpeg)       │
└──────────────────┘                     └────────────┬─────────────┘
                                                      │ HTTP (localhost)
                                                      ▼
                                         ┌──────────────────────────┐
                                         │  IINA (mpv)              │
                                         │  RAM cache only          │
                                         └──────────────────────────┘
```

## 2. Design principles

1. **Zero disk for direct URLs, bounded disk for torrents.** No direct-URL
   video data is written to the filesystem; all buffering is bounded and in RAM.
   The bundled torrent bridge writes pieces to one fixed-size cache file
   (`--cache-size`, default 300 MB) and reuses its slots as playback advances;
   `--memory` keeps that cache in RAM instead.
2. **Pass-through first.** ffmpeg is a compatibility fallback, not the default.
3. **No transcoding.** `-c copy` only; decode/encode would waste CPU and alter
   quality.
4. **Backpressure everywhere.** The player's read rate controls the origin's
   read rate through the stream.
5. **Localhost only.** The server is not a network service.
6. **Forward-only is acceptable.** Seeking is a bonus when the origin supports
   HTTP `Range`.
7. **Small surface.** One URL at a time, one player, no persistence.

## 3. System context

```mermaid
flowchart LR
    U[User] -->|"starts app, provides URL or magnet"| A[Spool CLI]
    A -->|"launches"| P[Scala proxy]
    A -->|"launches"| I[IINA]
    A -->|"starts (magnet only)"| B[Torrent bridge]
    I -->|"GET /stream or /remux"| P
    P -->|"HTTPS GET, Range forwarding"| O[(Direct origin)]
    P -->|"HTTP GET"| B
    O -->|"media bytes"| P
    B -->|"media bytes"| P
    P -->|"streamed bytes"| I
    I -->|"video output"| U
```

External dependencies:

- The direct HTTP(S) origin, when using `--url`.
- Node.js 22+ and the bundled WebTorrent bridge (or a custom bridge), when using `--magnet`.
- IINA/mpv for playback.
- ffmpeg/ffprobe for the remux fallback and diagnostics.

## 4. Runtime components

```mermaid
flowchart TD
    subgraph CLI["Spool CLI"]
        C1[Argument parsing]
        C2[Port selection]
        C3[IINA launcher]
        C4[Torrent bridge supervisor]
    end

    subgraph Server["http4s Ember server 127.0.0.1"]
        R1[GET /health]
        R2[GET-HEAD /stream]
        R3[GET /remux]
        H1[Upstream client<br/>redirects, headers, timeouts]
        H2[Header filter<br/>hop-by-hop removal]
        H3[Byte counter + logging]
    end

    subgraph Child["Child processes"]
        F1[ffmpeg -c copy]
        B1[Torrent bridge]
    end

    subgraph Player["IINA / mpv"]
        P1[HTTP demuxer]
        P2[RAM cache]
        P3[Video/audio decode]
    end

    C1 --> C2 --> Server
    C3 --> Player
    C4 -->|"starts, waits for URL"| B1
    C4 --> C2
    R2 --> H1 --> H2 --> H3
    R3 --> F1
    B1 -->|"loopback HTTP"| H1
    F1 -->|stdout stream| R3
    P1 -->|GET| R2
    P1 -->|GET| R3
    R2 -->|body| P1
    R3 -->|body| P1
    P1 --> P2 --> P3
```

Component responsibilities:

| Component | Responsibility |
| --- | --- |
| CLI | Parse `--url`/`--magnet`, delivery options, and bridge options; start server; launch IINA |
| Bridge supervisor | Build the bundled bridge command (or use `--bridge-cmd`), preflight its install, start it, parse `URL=...`, enforce startup timeout, terminate on exit |
| `/health` | Readiness probe and manual sanity check |
| `/stream` | Forward request/response, preserve range semantics, stream body |
| `/remux` | Spawn and supervise ffmpeg, stream stdout, clean up on disconnect |
| Upstream client | Redirects, connection management, idle timeouts |
| Header filter | Copy end-to-end headers; drop hop-by-hop headers |
| IINA launcher | Build `iina-cli` command with mpv cache options |
| ffmpeg child | Remux source to a streamable container without re-encoding |
| Torrent bridge child | Turn a magnet/.torrent into a loopback HTTP file URL; download a rolling window of pieces into a bounded cache |

## 5. Processes, ports, and connections

| Process | Binds | Connects to | Notes |
| --- | --- | --- | --- |
| Spool (JVM) | `127.0.0.1:<ephemeral>` | origin on 80/443 or bridge on loopback | One server, one source per run |
| ffmpeg (remux only) | none | origin or bridge | Child of the JVM; one per request |
| Torrent bridge (torrent only) | `127.0.0.1:<ephemeral>` | BitTorrent peers/trackers/DHT | Child of the JVM; one per run |
| IINA | none | `127.0.0.1:<ephemeral>` | Player; RAM cache only |

- The proxy port is chosen by the OS (`port 0`) unless the user passes `--port`.
- The actual bound port is read from the server address after binding and is
  passed to IINA.
- There are no inbound connections from outside the machine.

## 6. HTTP contracts

### 6.1 `GET /health`

Response:

```text
200 OK
Content-Type: text/plain
Body: ok
```

### 6.2 `GET /stream` (proxy mode)

Request headers forwarded from the player:

| Header | Behavior |
| --- | --- |
| `Range` | Forwarded unchanged |
| `If-Range` | Forwarded unchanged |
| `Accept` | Forwarded |
| `User-Agent` | Replaced with a stable desktop UA, unless configured otherwise |
| `Accept-Encoding` | Forced to `identity` |
| `Host` | Not forwarded; set by the HTTP client for the origin |
| `Cookie` / `Referer` | Not used in v1 (plain direct URLs) |

Response headers preserved:

- `Content-Type`
- `Content-Length`
- `Content-Range`
- `Accept-Ranges`
- `ETag`
- `Last-Modified`
- `Cache-Control`

Response status preserved:

- `200 OK` — full body or origin ignoring `Range`
- `206 Partial Content` — range honored
- `416 Range Not Satisfiable` — invalid range

Headers removed (hop-by-hop):

`Connection`, `Keep-Alive`, `Proxy-Authenticate`, `Proxy-Authorization`, `TE`,
`Trailer`, `Transfer-Encoding`, `Upgrade`.

### 6.3 `GET /remux` (ffmpeg mode)

Request: no special headers. The source URL is fixed at startup.

Response:

```text
200 OK
Content-Type: video/x-matroska    (or video/mp4)
Cache-Control: no-store
Transfer-Encoding: chunked        (no known Content-Length)
Body: ffmpeg stdout
```

If ffmpeg fails before the first byte:

```text
502 Bad Gateway
Body: short error + stderr tail
```

This endpoint does not support `Range`. Players should treat it as a live,
forward-only stream.

### 6.4 Torrent bridge contract

When the input is `InputSource.Torrent`, the bridge supervisor:

1. Uses `--bridge-cmd` if given; otherwise builds the bundled command
   (`node bridge/webtorrent-bridge.mjs --magnet {magnet} --cache-size <MB> ...`)
   and checks that the script and `bridge/node_modules/webtorrent` exist.
   Substitutes the shell-quoted magnet and starts `/bin/sh -c <command>`.
2. Reads stdout until a line matches `URL=http(s)://...`.
3. Enforces `--bridge-timeout` while waiting for that line.
4. Converts the URL into a normal `MediaSource` and starts the same proxy/remux
   stack used for direct URLs.
5. Drains remaining stdout, inherits stderr, and terminates the process on
   shutdown (SIGTERM, then force-kill after two seconds).

Non-URL stdout lines are ignored. Bridge stderr is not parsed. The magnet is also
available as `SPOOL_MAGNET`.

### 6.5 Bundled bridge: bounded rolling cache

WebTorrent's own HTTP server selects every piece from the requested offset to
the end of the file, so it downloads as fast as peers allow and never frees
anything. The bundled bridge replaces it:

- **Bounded store** (`bridge/lib/bounded-store.mjs`): a chunk store with
  `floor(cache-size / piece length)` slots (minimum 4) in one cache file. When
  a new piece arrives and the store is full, it evicts a piece no reader needs
  (least recently used), or failing that the needed piece furthest ahead.
  A reader's current piece and pieces with pending reads or writes are never
  evicted. Evicted pieces are marked unverified in WebTorrent, so they are
  re-downloaded if needed and never served to peers from a reused slot.
- **Windowed server** (`bridge/lib/stream-server.mjs`): each HTTP response is
  a reader that selects only `[current piece, current piece + readahead]`.
  Readahead is `floor((slots - 1) / readers) - 1`, so all windows fit in the
  cache together. Responses respect Node stream backpressure, so a paused
  player stops the window from moving.
- The torrent is added with `deselect: true` and `storeCacheSlots: 0`, so
  nothing is downloaded until a reader asks and there is no second, unbounded
  cache layer.

Seeking backwards re-downloads evicted pieces. The store relies on WebTorrent
3.0.x internals (`_select`, `_deselect`, `_markUnverified`), so the bridge pins
an exact WebTorrent version; `npm --prefix bridge test` covers the behaviour
end to end.

## 7. Sequence diagrams

### 7.1 Pass-through playback

```mermaid
sequenceDiagram
    autonumber
    participant I as IINA/mpv
    participant P as Scala proxy
    participant O as Origin

    I->>P: GET /stream
    P->>O: GET source URL (UA, Accept, Range)
    O-->>P: 200/206 + Content-* headers
    P-->>I: same status + filtered headers
    loop until EOF or player stops
        O-->>P: body chunk
        P-->>I: body chunk
    end
    I--xP: close connection
    P--xO: abort upstream
```

### 7.2 Seeking when the origin supports Range

```mermaid
sequenceDiagram
    autonumber
    participant I as IINA/mpv
    participant P as Scala proxy
    participant O as Origin

    I->>P: GET /stream Range: bytes=500000000-
    P->>O: GET source Range: bytes=500000000-
    O-->>P: 206 Partial Content Content-Range: bytes 500000000-.../...
    P-->>I: 206 + Content-Range
    loop
        O-->>P: body chunk
        P-->>I: body chunk
    end
```

If the origin returns `200` instead of `206`, the proxy passes the `200`
through. mpv cannot seek reliably in that response; playback remains
forward-only.

### 7.3 Remux fallback

```mermaid
sequenceDiagram
    autonumber
    participant I as IINA/mpv
    participant P as Scala proxy
    participant F as ffmpeg
    participant O as Origin

    I->>P: GET /remux
    P->>F: spawn ffmpeg -c copy -f matroska pipe:1
    F->>O: GET source URL
    O-->>F: source bytes
    F-->>P: remuxed bytes on stdout
    P-->>I: chunked response body
    alt player disconnects
        I--xP: close
        P->>F: destroy process
    end
    alt ffmpeg exits early
        F-->>P: EOF + non-zero status
        P-->>I: 502 if no bytes were sent
    end
```

### 7.4 Startup and shutdown

```mermaid
sequenceDiagram
    autonumber
    participant U as User
    participant A as CLI
    participant B as Bridge
    participant P as Server
    participant I as IINA

    U->>A: run --url/--magnet ... --open
    alt magnet input
        A->>B: start bridge
        B-->>A: URL=http://127.0.0.1:...
    end
    A->>P: bind 127.0.0.1:0
    P-->>A: actual port
    A->>I: iina-cli http://127.0.0.1:port/stream
    I->>P: GET /stream
    Note over U,P: playback runs
    U->>A: Ctrl-C
    A->>P: shutdown
    A->>B: terminate (magnet only)
    Note over I: IINA may remain open; v1 does not force-close it
```

## 8. Request lifecycle and state

### 8.1 Proxy request state

```mermaid
stateDiagram-v2
    [*] --> Received
    Received --> UpstreamConnecting
    UpstreamConnecting --> Failed: DNS/TLS/timeout
    UpstreamConnecting --> Streaming: 2xx or 4xx response
    Streaming --> Streaming: body chunks
    Streaming --> Done: EOF
    Streaming --> Aborted: client disconnect
    Failed --> [*]
    Done --> [*]
    Aborted --> [*]
```

### 8.2 Remux child lifecycle

```mermaid
stateDiagram-v2
    [*] --> Spawned
    Spawned --> Running: stdout available
    Spawned --> Failed: spawn/exit before first byte
    Running --> Streaming: chunks forwarded
    Streaming --> Done: ffmpeg EOF
    Streaming --> Killed: client disconnect
    Failed --> [*]
    Done --> [*]
    Killed --> [*]
```

## 9. Backpressure and buffering

- http4s/fs2 streams are pull-based: the player's read rate controls how fast
  the proxy reads from the origin.
- In remux mode, ffmpeg's stdout pipe provides backpressure to ffmpeg, which in
  turn slows its origin reads.
- The proxy does not accumulate the body in memory. Only chunk-sized buffers
  are live at any moment.
- IINA/mpv adds its own RAM cache (`--mpv-demuxer-max-bytes=512MiB`). This is
  the largest intentional buffer in the system and is bounded.
- No proxy/remux component writes media to disk. `--mpv-cache-on-disk=no` must
  be set. The bundled torrent bridge's disk use is capped at `--cache-size`
  (rounded down to whole pieces, minimum 4 pieces); a custom `--bridge-cmd`
  owns its own disk use.

## 10. Failure modes

| Failure | Detection | Behavior |
| --- | --- | --- |
| Origin DNS/TLS error | Client exception | `502`, short message, stderr/log detail |
| Origin `403`/`404`/`5xx` | Upstream status | Status passed through; body streamed as-is |
| Expired signed URL | Origin `403` | Pass through; log that the URL may need refreshing |
| Redirect loop | Redirect middleware | Stop after 10 redirects, `502` |
| Origin ignores `Range` | `200` response to ranged request | Pass through; playback is forward-only |
| `416` | Upstream status | Pass through |
| Client disconnects | Stream cancellation | Abort upstream request; release resources |
| ffmpeg missing | Process start error | `500` with install instructions |
| ffmpeg exits before first byte | Process exit + empty stdout | `502` with stderr tail |
| ffmpeg exits mid-stream | EOF + non-zero exit | Truncated stream; log stderr tail |
| ffmpeg hangs | No bytes for idle timeout | Destroy child; log |
| Port already in use | Bind exception | Use ephemeral port by default; otherwise fail clearly |
| IINA CLI fails | Non-zero exit/timeout | Print equivalent manual `open -a IINA` command |
| Disk pressure | N/A | No video writes; mpv disk cache disabled |

## 11. Resource profile

| Resource | Proxy mode | Remux mode |
| --- | --- | --- |
| Disk | none | none |
| CPU | network copy only; negligible | copy/mux only; low, single-threaded |
| JVM heap | bounded by stream chunk buffers | same |
| Native memory | sockets and TLS buffers | sockets + ffmpeg |
| Player cache | up to 512 MiB RAM | up to 512 MiB RAM |
| Network | source bitrate | source bitrate |

The dominant memory consumer is intentionally mpv's readahead cache, not the
proxy.

## 12. Security

- Bind to `127.0.0.1` only; never `0.0.0.0`.
- Do not log full signed URLs; log origin host plus a hash or path only.
- Do not forward cookies or credentials in v1.
- Reject non-HTTP(S) source schemes.
- Allow only one configured source URL per process.
- No arbitrary proxy target supplied by the player; the URL is fixed at
  startup, so the player cannot use the server as an open proxy.

## 13. Extensibility

Deferred but compatible with this design:

- **Header injection:** add Cookie/Referer/User-Agent flags for protected
  links. The proxy already centralizes request construction.
- **Bounded disk cache:** add a sparse temp file with an LRU window for
  origins without `Range`. This would trade the zero-disk guarantee for better
  seeking.
- **Tokenized local URL:** require `/stream?token=...` to prevent other local
  processes from using the proxy.
- **HLS/DASH:** not needed for a single file; mpv can already handle HLS
  manifests directly.
- **Player abstraction:** add VLC/`ffplay` launchers behind the same interface.

## 14. Key trade-offs

| Decision | Benefit | Cost |
| --- | --- | --- |
| Zero disk, pass-through | Works with 10 GB free; no cleanup | No persistence; restart from zero on drop |
| ffmpeg remux only when needed | Fixes containers cheaply | Adds a process and forward-only limitation |
| Forward Range headers | Free seeking when origin supports it | None |
| Large mpv RAM cache | Smooth playback over jittery links | Up to 512 MiB RAM |
| No transcoding | Low CPU, original quality | Unsupported codecs cannot be fixed by remux |
| Localhost-only | Simple and safe | Not usable from other devices |
