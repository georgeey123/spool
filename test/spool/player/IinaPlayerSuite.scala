package spool.player

import java.nio.file.Path

import munit.FunSuite

class IinaPlayerSuite extends FunSuite:
  private val Cli = Path.of("/Applications/IINA.app/Contents/MacOS/iina-cli")
  private val Url = "http://127.0.0.1:8080/stream"

  test("builds the CLI command with RAM-only cache options") {
    val command = IinaPlayer.buildCommand(Cli, Url)

    assertEquals(command.program, Cli.toString)
    assertEquals(command.args.head, "--no-stdin")
    assertEquals(command.args.last, Url)
    assert(command.args.contains("--mpv-cache=yes"))
    assert(command.args.contains("--mpv-cache-on-disk=no"))
    assert(command.args.contains("--mpv-demuxer-max-bytes=512MiB"))
  }

  test("builds a fallback open command") {
    val command = IinaPlayer.buildFallbackCommand(Url)

    assertEquals(command.program, "open")
    assertEquals(command.args, Vector("-a", "IINA", Url))
  }
