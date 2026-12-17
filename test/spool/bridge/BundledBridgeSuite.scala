package spool.bridge

import java.nio.file.{Files, Path}

import cats.effect.IO
import munit.CatsEffectSuite

import spool.config.TorrentCache

class BundledBridgeSuite extends CatsEffectSuite:
  private val Script = Path.of("bridge/webtorrent-bridge.mjs")

  test("renders the default bundled command") {
    assertEquals(
      BundledBridge.command(Script, TorrentCache(), None),
      "'node' 'bridge/webtorrent-bridge.mjs' --magnet {magnet} --cache-size 300"
    )
  }

  test("quotes paths and adds optional flags") {
    val cache = TorrentCache(sizeMb = 64, dir = Some(Path.of("/tmp/it's here")), memory = true)
    assertEquals(
      BundledBridge.command(Path.of("/a b/bridge.mjs"), cache, Some(3)),
      "'node' '/a b/bridge.mjs' --magnet {magnet} --cache-size 64 --memory " +
        "--cache-dir '/tmp/it'\\''s here' --index 3"
    )
  }

  test("the rendered command still substitutes a quoted magnet") {
    val template = BundledBridge.command(Script, TorrentCache(), None)
    val rendered = BridgeCommand.render(template, "magnet:?xt=urn:btih:abc&dn=x")
    assert(rendered.contains("--magnet 'magnet:?xt=urn:btih:abc&dn=x'"), rendered)
  }

  test("preflight reports a missing script") {
    BundledBridge.preflight(Path.of("/definitely/not/here.mjs")).attempt.map {
      case Left(error) => assert(error.getMessage.contains("not found"), error.getMessage)
      case Right(_)    => fail("expected a failure")
    }
  }

  test("preflight reports missing node_modules") {
    IO.blocking {
      val dir = Files.createTempDirectory("vs-bundled")
      val script = dir.resolve("webtorrent-bridge.mjs")
      Files.writeString(script, "// stub")
      script
    }.flatMap(BundledBridge.preflight(_).attempt).map {
      case Left(error) => assert(error.getMessage.contains("npm --prefix"), error.getMessage)
      case Right(_)    => fail("expected a failure")
    }
  }

  test("preflight passes when the script and webtorrent are installed") {
    IO.blocking {
      val dir = Files.createTempDirectory("vs-bundled")
      val script = dir.resolve("webtorrent-bridge.mjs")
      Files.writeString(script, "// stub")
      Files.createDirectories(dir.resolve("node_modules").resolve("webtorrent"))
      script
    }.flatMap(BundledBridge.preflight)
  }

  test("checks that a local .torrent file exists") {
    for
      magnet <- BundledBridge.checkTorrentFile("magnet:?xt=urn:btih:abc").attempt
      url <- BundledBridge.checkTorrentFile("https://example.com/a.torrent").attempt
      missing <- BundledBridge.checkTorrentFile("/nope/missing.torrent").attempt
    yield
      assert(magnet.isRight)
      assert(url.isRight)
      assert(missing.swap.exists(_.getMessage.contains("torrent file not found")))
  }
