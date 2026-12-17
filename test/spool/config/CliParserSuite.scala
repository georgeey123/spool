package spool.config

import java.nio.file.Path

import scala.concurrent.duration.*

import munit.FunSuite

class CliParserSuite extends FunSuite:
  private val Url = "https://example.com/video.mp4"
  private val Magnet = "magnet:?xt=urn:btih:0123456789abcdef&dn=video"
  private val BridgeCommand = "node bridge/webtorrent-bridge.mjs --magnet {magnet}"

  test("parses a URL and defaults") {
    CliParser.parse(List("--url", Url)) match
      case Right(CliAction.Run(config)) =>
        assertEquals(config.input, InputSource.Direct(org.http4s.Uri.unsafeFromString(Url)))
        assertEquals(config.mode, RunMode.Proxy)
        assertEquals(config.port, 0)
        assertEquals(config.openPlayer, false)
        assertEquals(config.remuxFormat, RemuxFormat.Matroska)
      case other => fail(s"unexpected result: $other")
  }

  test("parses a positional URL") {
    CliParser.parse(List(Url)) match
      case Right(CliAction.Run(config)) =>
        assertEquals(config.input, InputSource.Direct(org.http4s.Uri.unsafeFromString(Url)))
      case other => fail(s"unexpected result: $other")
  }

  test("parses all options") {
    val args = List(
      "--url",
      Url,
      "--mode",
      "remux",
      "--port",
      "8080",
      "--open",
      "--remux-format",
      "mp4"
    )

    CliParser.parse(args) match
      case Right(CliAction.Run(config)) =>
        assertEquals(config.mode, RunMode.Remux)
        assertEquals(config.port, 8080)
        assertEquals(config.openPlayer, true)
        assertEquals(config.remuxFormat, RemuxFormat.Mp4)
      case other => fail(s"unexpected result: $other")
  }

  test("parses a magnet with a bridge command") {
    CliParser.parse(
      List("--magnet", Magnet, "--bridge-cmd", BridgeCommand)
    ) match
      case Right(CliAction.Run(config)) =>
        config.input match
          case InputSource.Torrent(magnet, bridge) =>
            assertEquals(magnet, Magnet)
            assertEquals(bridge.command, BridgeCommand)
            assertEquals(bridge.startupTimeout, 120.seconds)
          case other => fail(s"unexpected input: $other")
      case other => fail(s"unexpected result: $other")
  }

  test("parses a positional magnet and bridge timeout") {
    CliParser.parse(
      List(
        Magnet,
        "--bridge-cmd",
        BridgeCommand,
        "--bridge-timeout",
        "30"
      )
    ) match
      case Right(CliAction.Run(config)) =>
        config.input match
          case InputSource.Torrent(magnet, bridge) =>
            assertEquals(magnet, Magnet)
            assertEquals(bridge.startupTimeout, 30.seconds)
          case other => fail(s"unexpected input: $other")
      case other => fail(s"unexpected result: $other")
  }

  test("supports --flag=value") {
    CliParser.parse(
      List(s"--url=$Url", "--port=9000", "--bridge-timeout=0")
    ) match
      case Left(message) => assert(message.contains("invalid bridge timeout"))
      case other         => fail(s"unexpected result: $other")

    CliParser.parse(
      List(
        s"--magnet=$Magnet",
        s"--bridge-cmd=$BridgeCommand",
        "--bridge-timeout=45"
      )
    ) match
      case Right(CliAction.Run(config)) =>
        config.input match
          case InputSource.Torrent(_, bridge) =>
            assertEquals(bridge.startupTimeout, 45.seconds)
          case other => fail(s"unexpected input: $other")
      case other => fail(s"unexpected result: $other")
  }

  test("rejects a missing URL or magnet") {
    assertEquals(
      CliParser.parse(Nil),
      Left("missing required --url or --magnet")
    )
  }

  test("rejects using both --url and --magnet") {
    assertEquals(
      CliParser.parse(List("--url", Url, "--magnet", Magnet)),
      Left("use either --url or --magnet, not both")
    )
  }

  private def torrentInput(args: String*): (String, BridgeConfig) =
    CliParser.parse(args.toList) match
      case Right(CliAction.Run(config)) =>
        config.input match
          case InputSource.Torrent(id, bridge) => (id, bridge)
          case other => fail(s"unexpected input: $other")
      case other => fail(s"unexpected result: $other")

  test("uses the bundled bridge with a 300 MB cache by default") {
    val (magnet, bridge) = torrentInput("--magnet", Magnet)
    assertEquals(magnet, Magnet)
    assertEquals(
      bridge.command,
      "'node' 'bridge/webtorrent-bridge.mjs' --magnet {magnet} --cache-size 300"
    )
    assertEquals(bridge.bundledScript, Some(Path.of("bridge/webtorrent-bridge.mjs")))
    assertEquals(bridge.startupTimeout, 120.seconds)
  }

  test("passes cache and file options to the bundled bridge") {
    val (_, bridge) = torrentInput(
      Magnet,
      "--cache-size", "500",
      "--cache-dir", "/Volumes/Scratch/vs cache",
      "--file-index", "2",
      "--bridge-script", "/opt/vs/bridge.mjs",
      "--bridge-timeout", "60"
    )
    assertEquals(
      bridge.command,
      "'node' '/opt/vs/bridge.mjs' --magnet {magnet} --cache-size 500 " +
        "--cache-dir '/Volumes/Scratch/vs cache' --index 2"
    )
    assertEquals(bridge.bundledScript, Some(Path.of("/opt/vs/bridge.mjs")))
    assertEquals(bridge.startupTimeout, 60.seconds)
  }

  test("supports a RAM-only piece cache") {
    val (_, bridge) = torrentInput("--torrent", Magnet, "--memory")
    assert(bridge.command.contains("--memory"), bridge.command)
  }

  test("accepts .torrent files and URLs, positionally or via --torrent") {
    assertEquals(torrentInput("movie.torrent")._1, "movie.torrent")
    assertEquals(torrentInput("--torrent", "/tmp/Movie.TORRENT")._1, "/tmp/Movie.TORRENT")
    assertEquals(
      torrentInput("https://example.com/files/movie.torrent?key=1")._1,
      "https://example.com/files/movie.torrent?key=1"
    )
  }

  test("rejects bundled-bridge options with a custom bridge command") {
    assertEquals(
      CliParser.parse(
        List("--magnet", Magnet, "--bridge-cmd", BridgeCommand, "--cache-size", "100")
      ),
      Left("--cache-size only applies to the bundled bridge; drop --bridge-cmd to use it")
    )
  }

  test("rejects torrent cache options with a direct URL") {
    assertEquals(
      CliParser.parse(List("--url", Url, "--cache-size", "100")),
      Left("--cache-size requires --magnet")
    )
    assertEquals(
      CliParser.parse(List("--url", Url, "--memory")),
      Left("--memory requires --magnet")
    )
    assertEquals(
      CliParser.parse(List("--url", Url, "--file-index", "1")),
      Left("--file-index requires --magnet")
    )
  }

  test("rejects invalid cache sizes and file indexes") {
    for bad <- List("0", "-5", "abc", "2000000") do
      CliParser.parse(List("--magnet", Magnet, "--cache-size", bad)) match
        case Left(message) => assert(message.contains("invalid cache size"), message)
        case other         => fail(s"unexpected result for $bad: $other")
    CliParser.parse(List("--magnet", Magnet, "--file-index", "-1")) match
      case Left(message) => assert(message.contains("invalid file index"), message)
      case other         => fail(s"unexpected result: $other")
  }

  test("rejects a blank bridge command") {
    assertEquals(
      CliParser.parse(
        List("--magnet", Magnet, "--bridge-cmd", "   ")
      ),
      Left("--bridge-cmd must not be empty")
    )
  }

  test("rejects bridge options with a direct URL") {
    assertEquals(
      CliParser.parse(
        List("--url", Url, "--bridge-cmd", BridgeCommand)
      ),
      Left("--bridge-cmd requires --magnet")
    )
    assertEquals(
      CliParser.parse(List("--url", Url, "--bridge-timeout", "10")),
      Left("--bridge-timeout requires --magnet")
    )
  }

  test("rejects invalid magnet URIs") {
    CliParser.parse(
      List("--magnet", "https://example.com/not-a-magnet", "--bridge-cmd", BridgeCommand)
    ) match
      case Left(message) => assert(message.contains("invalid"))
      case other         => fail(s"unexpected result: $other")
  }

  test("rejects non-http schemes") {
    CliParser.parse(List("ftp://example.com/video.mp4")) match
      case Left(message) => assert(message.contains("http or https"))
      case other         => fail(s"unexpected result: $other")
  }

  test("rejects invalid ports") {
    CliParser.parse(List("--url", Url, "--port", "70000")) match
      case Left(message) => assert(message.contains("invalid port"))
      case other         => fail(s"unexpected result: $other")
  }

  test("rejects invalid bridge timeouts") {
    CliParser.parse(
      List("--magnet", Magnet, "--bridge-cmd", BridgeCommand, "--bridge-timeout", "nope")
    ) match
      case Left(message) => assert(message.contains("invalid bridge timeout"))
      case other         => fail(s"unexpected result: $other")
  }

  test("rejects unknown options") {
    CliParser.parse(List("--url", Url, "--nope")) match
      case Left(message) => assert(message.contains("unknown option"))
      case other         => fail(s"unexpected result: $other")
  }

  test("handles help and version") {
    assertEquals(CliParser.parse(List("--help")), Right(CliAction.ShowHelp))
    assertEquals(CliParser.parse(List("-h")), Right(CliAction.ShowHelp))
    assertEquals(CliParser.parse(List("--version")), Right(CliAction.ShowVersion))
  }
