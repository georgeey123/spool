# Spool

**Watch an 80 GB video on a laptop with 10 GB free.**

Spool is a small localhost streaming proxy for macOS. Give it a direct
HTTP(S) link or a torrent/magnet link and it streams the video straight into
[IINA](https://iina.io), so you can start watching in seconds without
downloading the whole file first.

- **Direct links:** zero disk. Bytes flow from the server to the player and are
  never written to the filesystem.
- **Torrents:** a fixed **300 MB** rolling cache. Pieces are downloaded just
  ahead of the playhead and discarded once played, so disk use stays flat for
  the whole film.

> **Status:** v0.3, working and used day to day. Built in public; see the
> [Changelog](#changelog) and [Roadmap](#roadmap).

---

## Contents

- [Motivation](#motivation)
- [What it does](#what-it-does)
- [Quick start](#quick-start)
- [Usage](#usage)
- [Architecture](#architecture)
- [How the torrent cache works](#how-the-torrent-cache-works)
- [Design decisions](#design-decisions)
- [Project layout](#project-layout)
- [Testing](#testing)
- [Troubleshooting](#troubleshooting)
- [Limitations](#limitations)
- [Changelog](#changelog)
- [Roadmap](#roadmap)
- [Contributing](#contributing)
- [Responsible use](#responsible-use)
- [License](#license)

---

## Motivation

I had an ~80 GB video and ~10 GB of free SSD space. The obvious options all
failed:

| Option | Why it failed |
| --- | --- |
| Download, then play | The file is 8× larger than the free space |
| Download with a bounded cache | Still can't hold the whole film to watch end to end |
| A torrent client's "stream while downloading" | Still keeps every downloaded piece on disk until the disk fills |
| Open the link in the player directly | Works for some links, but gives no control over headers, redirects, containers, or torrents |

The constraint was **disk**, not RAM or bandwidth. A video player only needs the
bytes it is about to play, so the answer was to fetch exactly those bytes on
demand and throw them away afterwards. TCP already delivers bytes in order,
so sequential playback works naturally, and HTTP `Range` requests make seeking
possible.

The project started as a design conversation (memory-mapped files and virtual
memory tricks were the first idea) and narrowed into a pass-through proxy. It
later grew torrent support with a bounded rolling cache. The full history is in
[docs/PLAN.md](docs/PLAN.md).

## What it does

**Sources**
- Direct HTTP(S) URLs.
- Magnet URIs, `.torrent` files, and `.torrent` URLs. For multi-file torrents
  it picks the largest file by default, and `--file-index` selects another.

**Delivery**
- **Proxy mode (`/stream`, default):** pass-through bytes with HTTP range
  support. Seeking works whenever the source supports ranges.
- **Remux mode (`/remux`):** `ffmpeg -c copy` into Matroska or fragmented MP4
  for containers the player can't handle. No re-encoding and no temp files.

**Torrents**
- A bounded piece cache: 300 MB by default, configurable, or RAM-only with
  `--memory`.
- The download window follows playback; pausing the player pauses the window.
- Forward and backward seeking. Discarded pieces are re-downloaded on demand.
- Public trackers are added automatically when a magnet has none.
- A live progress line: peers, speed, cache use, evictions, playhead.
- The cache file is deleted on exit.

**Player**
- `--open` launches IINA with a RAM-only mpv cache (512 MiB of readahead).
- Without `--open`, it prints a local URL to open in any player.

**Safety and ergonomics**
- Binds to `127.0.0.1` only, on a random port by default.
- Logs never include full URLs, tokens, or query strings.
- Clean shutdown of every child process (bridge, ffmpeg).
- Preflight checks with actionable errors (missing bridge, `npm install` not
  run, missing `.torrent` file).
- A link diagnostic script (`scripts/probe.sh`).

## Quick start

### Requirements

| Tool | Needed for | Install |
| --- | --- | --- |
| macOS + [IINA](https://iina.io) | Playback | `brew install --cask iina` |
| `scala-cli` | Building and running | `brew install scala-cli` |
| Java 21+ | Runtime | `brew install openjdk@21` (scala-cli can also fetch one) |
| Node.js 22+ | Torrent input only | `brew install node` |
| ffmpeg / ffprobe | Remux mode and `probe.sh` only | `brew install ffmpeg` |

### Run

```bash
git clone https://github.com/georgeey123/spool.git && cd spool

# Direct link
scala-cli run . -- "https://example.com/video.mp4" --open

# Torrent or magnet (install the bridge once)
npm --prefix bridge install
scala-cli run . -- "magnet:?xt=urn:btih:..." --open
scala-cli run . -- ~/Downloads/video.torrent --open
```

Run from the project folder so the bundled bridge is found, or pass
`--bridge-script <path>`.

## Usage

```text
spool --url <URL> [options]
spool --magnet <magnet|file.torrent|URL> [options]
spool <URL | magnet | file.torrent> [options]
```

### Options

| Option | Default | Description |
| --- | --- | --- |
| `--url <URL>` | | Direct HTTP(S) media URL |
| `--magnet`, `--torrent <id>` | | Magnet URI, `.torrent` file, or `.torrent` URL |
| `--mode proxy\|remux` | `proxy` | Pass-through or ffmpeg remux |
| `--remux-format mkv\|mp4` | `mkv` | Remux container |
| `--port <n>` | `0` (random) | Local port |
| `--open` / `--no-open` | `--no-open` | Launch IINA after startup |
| `--iina <path>` | IINA's bundled `iina-cli` | Path to `iina-cli` |
| `--cache-size <MB>` | `300` | Torrent piece cache budget |
| `--cache-dir <dir>` | temp dir | Where the cache file lives |
| `--memory` | off | Keep the torrent cache in RAM |
| `--file-index <n>` | largest file | File inside the torrent |
| `--bridge-timeout <s>` | `120` | Time allowed for torrent metadata |
| `--bridge-script <path>` | `bridge/webtorrent-bridge.mjs` | Bundled bridge location |
| `--bridge-cmd <cmd>` | | Use a custom bridge; `{magnet}` placeholder |
| `--help`, `--version` | | |

Torrent-only options are rejected with `--url`, and the bundled-bridge options
are rejected together with `--bridge-cmd`.

### Examples

```bash
# Container IINA can't open: remux without re-encoding
scala-cli run . -- "https://example.com/video.avi" --mode remux --open

# Larger torrent cache on an external drive, slow-to-start swarm
scala-cli run . -- "magnet:?xt=urn:btih:..." \
  --cache-size 1000 --cache-dir /Volumes/Scratch/vs --bridge-timeout 300 --open

# No disk at all for a torrent
scala-cli run . -- "magnet:?xt=urn:btih:..." --memory --open

# Diagnose a direct link before streaming it
./scripts/probe.sh "https://example.com/video.mp4"
```

### Endpoints

| Endpoint | Purpose |
| --- | --- |
| `GET /health` | Readiness check |
| `GET`/`HEAD /stream` | Pass-through stream with range support |
| `GET /remux` | ffmpeg remux stream (forward-only) |

## Architecture

```text
 Direct HTTPS URL ─────────────────────────────────┐
                                                   │
 Magnet / .torrent ──> Torrent bridge (Node) ──────┤  loopback HTTP
                       WebTorrent + bounded cache  │
                       (≤ 300 MB, rolling)         │
                                                   ▼
                 Spool (Scala 3 + http4s) on 127.0.0.1:<port>
                    /health   readiness
                    /stream   zero-disk pass-through   ← default
                    /remux    ffmpeg -c copy           ← fallback
                                                   │
                                                   ▼
                          IINA (mpv), RAM-only cache
```

**Core proxy (Scala 3, http4s Ember, fs2).** One process, one source per run.
Routes delegate to a `StreamingBackend`, which is either pass-through or remux.
The pass-through backend uses an `UpstreamGateway` that forwards the player's
`Range`/`If-Range` headers and returns the origin's body as a stream. The body
is pulled with backpressure, so the player's read rate drives the origin's read
rate and only chunk-sized buffers exist in memory.

**Remux (ffmpeg child process).** For awkward containers, ffmpeg copies streams
into a streamable container on stdout, and the proxy serves that pipe. The
child is killed when the player disconnects.

**Torrent bridge (Node.js child process).** Spool does not embed a
BitTorrent client. It starts a bridge that prints one `URL=http://127.0.0.1:...`
line on stdout, then proxies that URL like any direct link. That keeps the
proxy and remux code unaware of torrents. The bundled bridge uses WebTorrent
with its own bounded store and range server; any other bridge that follows the
same one-line contract can be swapped in with `--bridge-cmd`.

**Player.** IINA is launched via `iina-cli` with mpv's cache kept in RAM
(`--mpv-cache-on-disk=no`, 512 MiB). If `iina-cli` is missing it falls back to
`open -a IINA`.

More detail, including sequence diagrams, header contracts, failure modes, and
the resource profile, is in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## How the torrent cache works

WebTorrent's built-in HTTP server selects every piece from the playhead to the
end of the file, so it downloads as fast as peers allow and never frees
anything. The bundled bridge replaces that server with two pieces:

1. **Bounded store** (`bridge/lib/bounded-store.mjs`). One cache file is split
   into `floor(cache-size / piece length)` slots (minimum 4). When a new piece
   arrives and the store is full, it evicts a piece that no reader needs, oldest
   first. If every stored piece is needed, it evicts the one furthest ahead.
   It never evicts a reader's current piece or a piece with a pending read or
   write. Evicted pieces are marked missing in WebTorrent, so they are
   re-downloaded if a seek needs them and are never served to peers from a
   reused slot.
2. **Windowed range server** (`bridge/lib/stream-server.mjs`). Each HTTP
   response is a "reader" that asks peers only for its current piece plus a
   readahead window. Windows are sized so that all readers fit in the cache
   together. Headers go out immediately, so a slow first piece doesn't trip
   the proxy's header timeout.

The torrent is added with nothing selected, so nothing downloads until the
player asks for bytes. With typical 2–16 MB pieces, a 300 MB cache gives about
250–300 MB of readahead.

Full details are in [docs/TORRENT_BRIDGE.md](docs/TORRENT_BRIDGE.md).

## Design decisions

| Decision | Why | Trade-off |
| --- | --- | --- |
| Pass-through by default | Zero disk, negligible CPU | Seeking depends on the source supporting ranges |
| Remux only as a fallback, `-c copy` only | Fixes containers without quality loss | Forward-only; can't fix unsupported codecs |
| No transcoding, ever | Original quality, low CPU | Out of scope by design |
| Torrents through a separate bridge process | Keeps the JVM side small and torrent-agnostic; the bridge is swappable | Needs Node.js |
| Bounded rolling torrent cache | Plays files far larger than free disk | Backward seeks past the cache re-download pieces |
| RAM-only player cache | Smooths network jitter without touching disk | Up to 512 MiB of RAM |
| Loopback only, random port | Simple and safe for a single-user tool | Not reachable from other devices |
| scala-cli instead of sbt | Single-command build, small project | Fewer build-tool features |

**Rejected along the way:** downloading first; memory-mapped download
buffers; a bounded cache for direct links (deferred); `-movflags +faststart`
and any re-encoding in ffmpeg; and embedding a native JVM BitTorrent client.

## Project layout

```text
spool/
├── project.scala              # scala-cli build definition and dependencies
├── src/spool/
│   ├── Main.scala             # entry point
│   ├── SpoolApp.scala   # wires client, server, backends, player
│   ├── config/                # CLI parsing, AppConfig, InputSource
│   ├── bridge/                # bridge command, preflight, process lifecycle
│   ├── domain/                # ByteRange, MediaSource, PlayerStreamRequest
│   ├── http/                  # routes, header policy
│   ├── streaming/             # pass-through and remux backends, ffmpeg command
│   ├── upstream/              # upstream gateway
│   ├── player/                # IINA launcher
│   └── logging/               # testable logger
├── test/                      # munit + munit-cats-effect suites
├── bridge/                    # Node torrent bridge
│   ├── webtorrent-bridge.mjs  # entry point and CLI
│   ├── lib/bounded-store.mjs  # bounded rolling chunk store
│   ├── lib/stream-server.mjs  # windowed range server
│   └── test/                  # end-to-end tests with a local seeder
├── scripts/probe.sh           # direct-link diagnostics
├── resources/logback.xml
└── docs/
    ├── PLAN.md                # build plan and version history
    ├── ARCHITECTURE.md        # components, contracts, sequences
    ├── FFMPEG.md              # remux flags and container choices
    └── TORRENT_BRIDGE.md      # torrent streaming in depth
```

## Testing

```bash
scala-cli test .          # Scala: CLI, bridge lifecycle, routes, headers, ranges, ffmpeg, IINA
npm --prefix bridge test  # Bridge end to end against a local seeder (no network needed)
```

The bridge tests seed a generated file from a local WebTorrent client and
stream it through an 8 MB cache. They check full-file, mid-file, tail, and
backward-seek bytes; `HEAD` and `416` responses; that headers arrive before the
first piece; that the cache file never exceeds the cap; and that it is deleted
on `SIGTERM`.

Manual checks for direct links:

```bash
curl -sI http://127.0.0.1:<port>/health
curl -r 0-1023 http://127.0.0.1:<port>/stream | xxd | head
ffprobe http://127.0.0.1:<port>/stream
```

## Troubleshooting

| Symptom | Likely cause / fix |
| --- | --- |
| `502` from `/stream` | Source unreachable, expired, or erroring; run `scripts/probe.sh` |
| `502` from `/remux` | ffmpeg missing or rejected the source |
| `429` from `/remux` | A remux stream is already running |
| Seeking doesn't work | Source doesn't support `Range`, or you're in remux mode |
| IINA doesn't open | Pass `--iina /path/to/iina-cli`, or open the printed URL manually |
| `torrent bridge dependencies are missing` | `npm --prefix bridge install` |
| `bundled torrent bridge not found` | Run from the project folder or pass `--bridge-script` |
| `bridge did not print a URL= line` | No metadata yet; raise `--bridge-timeout`, keep the magnet's trackers |
| `DHT nodes: 0`, no peers | UDP likely blocked (VPN or firewall); try another network |
| Frequent buffering on torrents | Swarm slower than the video bitrate; raise `--cache-size`, pause briefly to pre-buffer, allow incoming connections for `node` |

## Limitations

- macOS and IINA are the supported target, though the proxy itself is portable.
- Direct links: no Cookie, Referer, or custom User-Agent support yet; no
  multi-connection acceleration.
- Remux mode is forward-only and handles one stream at a time.
- Torrents need Node.js. The bounded store relies on WebTorrent 3.0.x
  internals, so `webtorrent` is pinned to 3.0.21.
- Torrent throughput is only as good as the swarm.
- Single user, single source per run, no GUI.

## Changelog

**v0.3: built-in torrent streaming with a bounded cache**
- `--magnet`/`--torrent` works out of the box, with no `--bridge-cmd` needed.
- Bounded rolling piece cache (`--cache-size`, `--cache-dir`, `--memory`),
  windowed range server, and `--file-index`.
- Default public trackers for magnets without any, plus metadata progress
  logging.
- Fix: headers are sent immediately, so a slow first piece no longer causes a
  `502`.
- Preflight checks and an end-to-end bridge test suite.

**v0.2: torrents via an external bridge**
- `--magnet` + `--bridge-cmd` with a one-line `URL=` contract, plus a startup
  timeout and process-tree cleanup.
- Reference WebTorrent bridge, which cached all pieces on disk.

**v0.1: zero-disk proxy**
- Pass-through `/stream` with range forwarding and backpressure.
- ffmpeg `/remux` fallback (Matroska or fragmented MP4).
- IINA launcher with a RAM-only cache, `probe.sh`, and unit tests.

## Roadmap

Ideas, roughly in priority order. None are promised.

- [ ] Pass `--tracker` and stats options through the main CLI.
- [ ] Smarter torrent prefetch: fetch the container index (file tail) early and
      prioritise rarer pieces inside the window.
- [ ] Cookie, Referer, and User-Agent headers for protected direct links.
- [ ] Multi-connection fetching for slow direct origins.
- [ ] `--exit-when-idle` once the player disconnects.
- [ ] Tokenised local URL so other local processes can't use the proxy.
- [ ] Other players (VLC, mpv) behind the same launcher interface.
- [ ] Packaged binary, so scala-cli isn't needed to run it.

## Contributing

Issues and pull requests are welcome. Before opening a PR:

1. Run both test suites (`scala-cli test .` and `npm --prefix bridge test`).
2. Keep the guiding constraint: **no unbounded disk use and no transcoding.**
3. Add a test for any behaviour change, and update the relevant doc in `docs/`.

## Responsible use

Spool is a general-purpose streaming tool. Use it for content you have
the right to access: your own files, public-domain and openly licensed media
(for example the Blender Foundation films), or services whose terms allow it.
While a torrent is streaming, the bridge also uploads pieces to other peers, as
BitTorrent does.

## License

Not yet chosen. Until a license is added, all rights are reserved by the
author.
