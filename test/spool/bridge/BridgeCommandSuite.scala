package spool.bridge

import munit.FunSuite

class BridgeCommandSuite extends FunSuite:
  private val Magnet = "magnet:?xt=urn:btih:abc123&dn=video"

  test("substitutes a shell-quoted magnet") {
    val rendered =
      BridgeCommand.render("bridge --magnet {magnet} --port 0", Magnet)
    assertEquals(
      rendered,
      "bridge --magnet 'magnet:?xt=urn:btih:abc123&dn=video' --port 0"
    )
  }

  test("shell-quotes apostrophes and command-substitution characters") {
    val magnet = "magnet:?x=it's$(touch /tmp/pwned)"
    val quoted = BridgeCommand.shellQuote(magnet)
    assertEquals(quoted, "'magnet:?x=it'\\''s$(touch /tmp/pwned)'")
    assert(!quoted.startsWith("\""))
  }

  test("parses a plain URL line") {
    assertEquals(
      BridgeCommand.parseUrl("URL=http://127.0.0.1:8000/webtorrent/hash/video.mp4")
        .map(_.renderString),
      Some("http://127.0.0.1:8000/webtorrent/hash/video.mp4")
    )
  }

  test("parses whitespace, ANSI colour, and query parameters") {
    val line =
      "\u001b[32m  URL = https://127.0.0.1:9000/stream?token=abc  \u001b[0m"
    assertEquals(
      BridgeCommand.parseUrl(line).map(_.renderString),
      Some("https://127.0.0.1:9000/stream?token=abc")
    )
  }

  test("ignores log lines before the readiness line") {
    assertEquals(BridgeCommand.parseUrl("[bridge] loading metadata..."), None)
    assertEquals(BridgeCommand.parseUrl("ready"), None)
  }

  test("rejects non-http or malformed URLs") {
    assertEquals(BridgeCommand.parseUrl("URL=ftp://example.com/video"), None)
    assertEquals(BridgeCommand.parseUrl("URL=not a url"), None)
    assertEquals(BridgeCommand.parseUrl("URL="), None)
  }
