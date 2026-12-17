# Torrent streaming

Status: **implemented (v0.3)**.

Pass a magnet link or `.torrent` and Spool streams the largest file in it
to IINA while keeping at most **300 MB** of torrent pieces on disk. Pieces are
downloaded just ahead of the player and discarded once played, so an 80 GB
torrent plays end to end on a machine with ~10 GB free.

```bash
npm --prefix bridge install          # once

scala-cli run . -- "magnet:?xt=urn:btih:..." --open
scala-cli run . -- ~/Downloads/movie.torrent --open
```

Run from the `spool` folder (or pass `--bridge-script`).

## How it works

```
magnet/.torrent ─> bundled bridge (Node + WebTorrent) ─> http://127.0.0.1:<p>/stream/<file>
                     │  bounded piece cache (≤ --cache-size)
                     ▼
               Spool /stream or /remux ─> IINA
```

Spool does not embed a BitTorrent client. It starts
`bridge/webtorrent-bridge.mjs`, waits for its `URL=` line, and proxies that URL
exactly like a direct link, so `--mode remux`, `--open`, and `--port` all work
the same.

The bridge replaces WebTorrent's built-in HTTP server, which would select every
piece from the playhead to the end of the file and keep downloading until the
disk filled. Instead:

1. Nothing is downloaded until the player requests a byte range.
2. Each open request ("reader") selects only its current piece plus a readahead
   window. With one reader the window is roughly `cache slots - 2` pieces.
3. Pieces live in one fixed-size cache file. When a new piece arrives and every
   slot is taken, the bridge evicts a piece no reader needs (oldest first). If
   every piece is needed, it evicts the one furthest ahead. A reader's current
   piece is never evicted.
4. An evicted piece is marked as missing again, so seeking back simply
   downloads it again.
5. HTTP backpressure is respected: pausing IINA stops the window from moving.

### Sizing

- Slots = `floor(cache-size / piece length)`, minimum 4. A typical 80 GB
  torrent has 8–16 MB pieces, so 300 MB gives 18–37 slots, or about
  250–280 MB of readahead with one reader.
- If `--cache-size` is smaller than four pieces, the bridge warns and uses four
  pieces.
- IINA keeps its own 512 MiB **RAM** readahead on top of this.
- The cache file is deleted on exit (Ctrl-C, SIGTERM, or normal shutdown); the
  temporary directory is removed too unless you chose `--cache-dir`.

## CLI

```text
--magnet, --torrent <id>    Magnet URI, .torrent file, or .torrent URL (or positional)
--cache-size <MB>           Max disk used for pieces (default: 300)
--cache-dir <dir>           Where the cache file lives (default: temp dir)
--memory                    Keep the cache in RAM instead (zero disk)
--file-index <n>            Which file in a multi-file torrent (default: largest)
--bridge-timeout <seconds>  Wait for metadata/URL (default: 120)
--bridge-script <path>      Bundled bridge location (default: bridge/webtorrent-bridge.mjs)
--bridge-cmd <command>      Use a different bridge entirely (see below)
```

The bridge lists every file in a multi-file torrent on stderr with its index,
so you can rerun with `--file-index`.

Examples:

```bash
# Cache on an external drive, 1 GB budget, slow-to-find torrent
scala-cli run . -- "magnet:?xt=urn:btih:..." \
  --cache-dir /Volumes/Scratch/vs-cache --cache-size 1000 --bridge-timeout 300 --open

# No disk at all: 300 MB of pieces in RAM
scala-cli run . -- "magnet:?xt=urn:btih:..." --memory --open

# Pick episode 3 of a season pack
scala-cli run . -- season.torrent --file-index 3 --open
```

## Running the bridge on its own

```bash
node bridge/webtorrent-bridge.mjs --magnet "magnet:?xt=urn:btih:..." --cache-size 300
# [bridge] ... progress on stderr
# URL=http://127.0.0.1:54321/stream/Movie.mkv
```

Bridge options:

```text
--magnet <id>         Magnet URI, .torrent file path, or .torrent URL
--port <n>            HTTP port (default: 0 = ephemeral)
--index <n>           File index (default: largest file)
--cache-size <MB>     Piece cache budget (default: 300)
--cache-dir <dir>     Cache file location (default: temp dir; --out also accepted)
--memory              RAM cache instead of disk
--peer <host:port>    Add a peer directly (repeatable)
--offline             Disable DHT, trackers, LSD (testing with --peer)
--stats <seconds>     Progress interval on stderr (default: 10, 0 = off)
```

A stats line looks like:

```text
[bridge] peers=23 down=6.1 MB/s cache=288.0 MB/288.0 MB evicted=412 readers=1 at piece 1530/5120
```

The bridge serves `GET`/`HEAD /stream/<name>` with single byte ranges (the
first range of a multi-range request), `206`/`416`, and `GET /health`.

## Custom bridges

`--bridge-cmd` replaces the bundled bridge with any command that:

1. Reads the magnet from the shell-quoted `{magnet}` placeholder or the
   `SPOOL_MAGNET` environment variable.
2. Serves the file over HTTP on loopback.
3. Prints exactly one `URL=http://127.0.0.1:<port>/...` line to stdout when
   ready; logs go to stderr.
4. Stays alive during playback.

```bash
scala-cli run . -- --magnet "magnet:?..." --bridge-cmd 'my-bridge --magnet {magnet}'
```

`--cache-size`, `--cache-dir`, `--memory`, `--file-index`, and
`--bridge-script` only apply to the bundled bridge and are rejected together
with `--bridge-cmd`. A custom bridge owns its own disk use.

## Lifecycle

- Spool checks that the script and `bridge/node_modules/webtorrent` exist
  (and that a local `.torrent` file exists) before starting anything.
- The bridge starts before the proxy server. If it exits early or the timeout
  expires, startup fails and the bridge is terminated.
- On shutdown Spool sends `SIGTERM` to the bridge and its descendants,
  waits two seconds, then force-kills them. The bridge deletes its cache file
  on the way out.
- Bridge stderr is inherited, so progress appears in the Spool terminal.

## Troubleshooting

| Symptom | Check |
| --- | --- |
| `bundled torrent bridge not found` | Run from the `spool` folder or pass `--bridge-script` |
| `torrent bridge dependencies are missing` | `npm --prefix bridge install` |
| Exit code 127 | `node` is not on `PATH` |
| `bridge did not print a URL= line within ...` | No peers or metadata yet; increase `--bridge-timeout` and check the magnet |
| `waiting Ns for piece N` on stderr | No peer has that piece, or peers are slow; playback resumes when it arrives |
| Frequent rebuffering on a fast connection | Raise `--cache-size` for a longer readahead window |
| Seeking back is slow | Expected: earlier pieces were discarded and are re-downloaded |

Test the bridge on its own before involving Spool:

```bash
node bridge/webtorrent-bridge.mjs --magnet "magnet:?xt=urn:btih:..."
curl -I "http://127.0.0.1:<port>/stream/<file>"
```

Automated test (seeds a generated file locally, no network needed):

```bash
npm --prefix bridge test
```

## Caveats

- The cache file is sparse at first and grows up to the cap; `du` shows the
  real usage.
- While you watch, you also upload pieces to other peers (normal BitTorrent
  behaviour). Evicted pieces are no longer offered.
- The bounded store uses WebTorrent 3.0.x internals, so `webtorrent` is pinned
  to an exact version. Rerun `npm --prefix bridge test` before upgrading it.

## Security notes

- Bridge commands run under `/bin/sh` with a quoted magnet. Do not pass
  untrusted `--bridge-cmd` templates.
- The bridge and Spool bind only `127.0.0.1`.
- Magnets and bridge URLs can be sensitive. Spool logs only
  scheme/host/port of the bridge URL.
