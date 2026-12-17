#!/usr/bin/env bash
#
# Probe a remote video URL before streaming it with Spool.
#
set -euo pipefail

URL="${1:-}"
UA="Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124 Safari/537.36"

if [[ -z "$URL" || "$URL" == "-h" || "$URL" == "--help" ]]; then
  cat <<'EOF'
Usage: ./scripts/probe.sh <URL>

Reports:
  - redirect chain / final status
  - content type, length, Accept-Ranges
  - whether byte ranges are honored
  - ffprobe container/codec information
  - rough moov placement for MP4 files

Requires: curl, ffprobe (optional but recommended)
EOF
  exit 0
fi

for command in curl; do
  if ! command -v "$command" >/dev/null 2>&1; then
    echo "missing required command: $command" >&2
    exit 1
  fi
done

TMP_HEADERS="$(mktemp -t spool-headers.XXXXXX)"
TMP_RANGE="$(mktemp -t spool-range.XXXXXX)"
trap 'rm -f "$TMP_HEADERS" "$TMP_RANGE"' EXIT

echo "== URL =="
echo "$URL"
echo

echo "== Redirect and final response =="
FINAL_URL="$(curl -sSIL -A "$UA" --max-time 20 -o /dev/null -w '%{url_effective}' "$URL" || true)"
FINAL_STATUS="$(curl -sSIL -A "$UA" --max-time 20 -o /dev/null -w '%{http_code}' "$URL" || true)"
echo "status: ${FINAL_STATUS:-unknown}"
echo "final:  ${FINAL_URL:-unknown}"
echo

echo "== Response headers (final) =="
curl -sSIL -A "$UA" --max-time 20 "$URL" 2>/dev/null \
  | grep -iE '^(HTTP/|content-type:|content-length:|accept-ranges:|etag:|last-modified:|location:|cf-mitigated:)' \
  || true
echo

if [[ "$FINAL_STATUS" == "000" || -z "$FINAL_STATUS" ]]; then
  echo "result: URL is unreachable (DNS, connection, TLS, or timeout)"
  echo
  echo "== Recommendation =="
  echo "Check the link in a browser first; Spool cannot stream an unreachable URL."
  exit 1
fi

if [[ "$FINAL_STATUS" == "401" || "$FINAL_STATUS" == "403" || "$FINAL_STATUS" == "407" || "$FINAL_STATUS" == "429" ]]; then
  echo "warning: the origin rejected the probe (HTTP $FINAL_STATUS); it may require a"
  echo "         browser session, cookie, token, referer, or challenge solving."
  echo
fi

echo "== Range support =="
FIRST_STATUS="$(curl -sS -L -A "$UA" --max-time 20 -r 0-1 -D "$TMP_HEADERS" -o /dev/null -w '%{http_code}' "$URL" || true)"
FIRST_RANGE="$(grep -i '^content-range:' "$TMP_HEADERS" | tail -1 || true)"
echo "bytes=0-1:          status=${FIRST_STATUS:-unknown} ${FIRST_RANGE}"

MID_STATUS="$(curl -sS -L -A "$UA" --max-time 20 -r 1000000000-1000000001 \
  --max-filesize 1048576 -D "$TMP_RANGE" -o /dev/null -w '%{http_code}' "$URL" || true)"
MID_RANGE="$(grep -i '^content-range:' "$TMP_RANGE" | tail -1 || true)"
echo "bytes=1000000000-:  status=${MID_STATUS:-unknown} ${MID_RANGE}"

if [[ "$FIRST_STATUS" == "206" && "$MID_STATUS" == "206" ]]; then
  RANGE_SUPPORTED="yes"
  echo "result: byte ranges are supported"
elif [[ "$FIRST_STATUS" == "206" && "$MID_STATUS" == "416" ]]; then
  RANGE_SUPPORTED="yes"
  echo "result: byte ranges are supported (the 1 GB probe offset is past EOF)"
elif [[ "$FIRST_STATUS" == "416" ]]; then
  RANGE_SUPPORTED="partial"
  echo "result: the origin understands ranges, but this file is tiny"
elif [[ "$FIRST_STATUS" == "000" || "$MID_STATUS" == "000" ]]; then
  RANGE_SUPPORTED="unknown"
  echo "result: the range probe failed (network, timeout, or origin error)"
else
  RANGE_SUPPORTED="no"
  echo "result: range requests are NOT reliably supported (forward-only playback)"
fi
echo

echo "== Media description (ffprobe) =="
if command -v ffprobe >/dev/null 2>&1; then
  if ! ffprobe -v error -of json \
    -show_entries format=format_name,duration,size:stream=index,codec_type,codec_name,width,height \
    "$URL" 2>/dev/null; then
    echo "ffprobe could not read the URL (expired link, missing Range support, or unsupported container)"
  fi
else
  echo "ffprobe not installed; skipping"
fi
echo

echo "== MP4 moov placement (rough) =="
if [[ "$RANGE_SUPPORTED" != "no" ]]; then
  if curl -sS -L -A "$UA" --max-time 20 -r -65536 "$URL" 2>/dev/null | grep -a -q moov; then
    echo "moov found near the end of the file (not faststart)"
  else
    echo "no moov found in the last 64 KiB (probably faststart or not MP4)"
  fi
else
  echo "skipped: range requests are not supported"
fi
echo

echo "== Recommendation =="
if [[ "$RANGE_SUPPORTED" == "unknown" ]]; then
  echo "The URL did not respond reliably; fix reachability/access before streaming."
  echo "  scala-cli run . -- --url \"$URL\""
elif [[ "$RANGE_SUPPORTED" != "no" ]]; then
  echo "Start with the default proxy mode; seeking should work if the container is player-friendly:"
  echo "  scala-cli run . -- --url \"$URL\" --open"
else
  echo "Start with proxy mode for forward-only playback:"
  echo "  scala-cli run . -- --url \"$URL\" --open"
  echo "If IINA cannot open the container, try remux mode:"
  echo "  scala-cli run . -- --url \"$URL\" --mode remux --open"
fi
