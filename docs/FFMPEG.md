# ffmpeg Notes

Status: **implemented reference** — used by `/remux`.

## 1. Role in the system

ffmpeg is a **fallback**, not the default path.

- `/stream` pass-through copies bytes from the origin to the player. It is the
  fastest and lowest-CPU path and should be preferred.
- `/remux` is used when:
  - the source container is not player-friendly (AVI, FLV, TS, WMV, etc.),
  - the codec combination is awkward for the player's demuxer,
  - a streamable output container is needed.

ffmpeg runs with `-c copy`: it changes the container only and never decodes or
re-encodes video/audio. The cost is a muxing pass, not a transcoding pass.

## 2. What ffmpeg cannot do here

- It cannot create disk space. Output is piped to stdout and never stored.
- It cannot make a non-seekable origin seekable. Seeking still depends on the
  origin's HTTP `Range` support and on the player's access to the file.
- It cannot cheaply fix an MP4 with `moov` at the end and a non-seekable
  origin. ffmpeg must read the index at the end before it can start output.
- It cannot preserve quality while shrinking the file unless it re-encodes,
  which is out of scope.

## 3. Probe commands

Run these before choosing a mode.

### Headers and range support

```bash
curl -sSIL -A "Mozilla/5.0" "$URL"

curl -sS -L -A "Mozilla/5.0" \
  -r 0-1 -D - -o /dev/null "$URL"

curl -sS -L -A "Mozilla/5.0" \
  -r 1000000000-1000000001 --max-filesize 10M \
  -D - -o /dev/null "$URL"
```

What to look for:

- `Accept-Ranges: bytes` and `206 Partial Content` for the first range.
- The mid-file range also returns `206`. If it returns `200`, the origin is
  ignoring `Range` (or the file is smaller than the requested offset).
- `Content-Range` values match the requested bytes.

### Streams and container

```bash
ffprobe -v error -of json \
  -show_entries format=format_name,duration,size:stream=index,codec_type,codec_name,width,height \
  "$URL"
```

### Rough `moov` placement check

For MP4 sources, check whether the tail contains a `moov` atom:

```bash
curl -sS -L -A "Mozilla/5.0" -r -65536 "$URL" | grep -a -o moov | head
```

If `moov` is only at the tail, the file is not "faststart". Over a
range-capable origin this is still fine in proxy mode because mpv fetches the
tail. Over a non-range origin it is a problem.

## 4. Remux commands

### 4.1 Matroska (default)

Most flexible; supports most codec combinations and subtitles.

```bash
ffmpeg -hide_banner -loglevel warning -nostdin \
  -fflags +genpts -probesize 5M -analyzeduration 5M \
  -reconnect 1 -reconnect_streamed 1 -reconnect_delay_max 5 \
  -rw_timeout 15000000 \
  -i "$URL" \
  -map 0:v:0? -map 0:a:0? -map 0:s? -c copy \
  -f matroska pipe:1
```

### 4.2 Fragmented MP4 (MP4-compatible codecs)

Use when the source is H.264/HEVC + AAC/MP3/AC3 and the player prefers MP4.
`empty_moov` makes the output start without a trailing index.

```bash
ffmpeg -hide_banner -loglevel warning -nostdin \
  -fflags +genpts -probesize 5M -analyzeduration 5M \
  -reconnect 1 -reconnect_streamed 1 -reconnect_delay_max 5 \
  -rw_timeout 15000000 \
  -i "$URL" \
  -map 0:v:0? -map 0:a:0? -c copy \
  -movflags +frag_keyframe+empty_moov+default_base_moof \
  -f mp4 pipe:1
```

### 4.3 MPEG-TS (H.264/AAC only)

Lowest per-packet overhead and very robust for live-style streaming, but
limited codec support.

```bash
ffmpeg -hide_banner -loglevel warning -nostdin \
  -fflags +genpts \
  -reconnect 1 -reconnect_streamed 1 -reconnect_delay_max 5 \
  -rw_timeout 15000000 \
  -i "$URL" \
  -map 0:v:0? -map 0:a:0? -c copy \
  -f mpegts pipe:1
```

## 5. Flag reference

| Flag | Purpose | Notes |
| --- | --- | --- |
| `-hide_banner` | Cleaner logs | Cosmetic |
| `-loglevel warning` | Avoid per-frame noise | Errors still visible |
| `-nostdin` | Do not consume the proxy's stdin | Important for a server child process |
| `-fflags +genpts` | Generate missing timestamps | Common in odd downloads |
| `-probesize 5M` | Faster stream detection | Raise if ffmpeg reports missing codec parameters |
| `-analyzeduration 5M` | Faster startup | Same trade-off as probesize |
| `-reconnect 1` | Reopen the HTTP connection | Origin/network resilience |
| `-reconnect_streamed 1` | Reconnect even for non-seekable streams | Useful with CDNs |
| `-reconnect_delay_max 5` | Cap reconnect backoff | Avoid long stalls |
| `-rw_timeout 15000000` | 15 s read/write timeout (µs) | Detects dead connections |
| `-i URL` | Input | Options before `-i` apply to input |
| `-map 0:v:0?` | First video stream if present | `?` makes it optional |
| `-map 0:a:0?` | First audio stream if present | Optional |
| `-map 0:s?` | All subtitles | MKV only; drop for MP4 |
| `-c copy` | Stream copy | No re-encoding |
| `-movflags +frag_keyframe+empty_moov+default_base_moof` | Streamable fMP4 | Must use a fragmented output |
| `-f matroska` | MKV output | Most flexible container |
| `-f mp4` | MP4 output | Requires MP4-compatible codecs |
| `-f mpegts` | TS output | H.264/AAC; robust, some overhead |
| `pipe:1` | Write to stdout | Keeps zero-disk guarantee |

## 6. Flags to avoid

| Flag | Why not |
| --- | --- |
| `-movflags +faststart` | Requires rewriting the file (usually with a temp file) |
| `-c:v libx264` / any encoder | Transcoding: CPU-heavy, quality loss, unnecessary |
| `-hwaccel ...` | No decoding happens with `-c copy` |
| Two-pass anything | Requires storage and full-file passes |
| `-y output.mp4` | Writes to disk; violates zero-storage |
| `-re` / `-stream_loop` | Only relevant to synthetic/live inputs |

## 7. Container choice matrix

| Source | Best remux target | Reason |
| --- | --- | --- |
| MP4 (H.264/HEVC + AAC/MP3/AC3), faststart | No remux needed | Direct playback |
| MP4 (H.264/HEVC + AAC), moov at end | No remux over Range; otherwise fMP4 | mpv can fetch the tail with Range |
| MKV (H.264/HEVC/AV1 + AAC/Opus) | No remux needed | mpv handles MKV directly |
| AVI/FLV/WMV | Matroska | Codec/container compatibility |
| MPEG-TS | Remux or direct | mpv often handles TS directly |
| HLS/DASH manifest | No remux needed | mpv handles manifests natively |
| Unknown/odd subtitles | Matroska | Broad subtitle support; MP4 may reject |

## 8. Startup performance

- `-probesize` and `-analyzeduration` control how much data ffmpeg reads before
  it starts muxing. Lower values start faster; too low can cause "could not
  find codec parameters" errors.
- Start with `5M`; increase to `32M` only if needed.
- Fragmented MP4 with `empty_moov` starts as soon as the first fragment is
  muxed. Non-fragmented MP4 waits for the index.
- Matroska output starts quickly and has no trailing index requirement for
  sequential playback.
- A source with `moov` at the end and no Range support cannot start quickly;
  ffmpeg has to read to the end. This is a source limitation, not a flag issue.

## 9. Network resilience

- `-reconnect*` flags let ffmpeg reopen the origin connection on transient
  failures.
- `-rw_timeout` prevents an indefinitely blocked read.
- These flags improve remux mode only. In proxy mode, mpv handles reconnects
  and range retries, depending on the origin.
- A signed URL that expires mid-stream cannot be recovered by reconnecting;
  the URL itself must be refreshed.

## 10. Verifying output without a player

```bash
# Confirm the remuxed stream is decodable
ffmpeg -v error -i "http://127.0.0.1:<port>/remux" -t 10 -f null -

# Inspect what the proxy is serving
ffprobe -v error -show_streams -show_format \
  "http://127.0.0.1:<port>/remux"
```

## 11. One-line proof of concept

Before implementing `/remux`, this validates the approach end to end:

```bash
ffmpeg -hide_banner -loglevel warning -nostdin \
  -fflags +genpts \
  -reconnect 1 -reconnect_streamed 1 -reconnect_delay_max 5 \
  -i "$URL" \
  -map 0:v:0? -map 0:a:0? -c copy \
  -f matroska pipe:1 \
| /Applications/IINA.app/Contents/MacOS/iina-cli --stdin
```

If this plays, the ffmpeg portion of the design is sound. The Scala `/remux`
endpoint simply wraps this pipeline in HTTP with proper process cleanup.
