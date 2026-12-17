package spool.streaming

import munit.FunSuite
import org.http4s.Uri

import spool.config.RemuxFormat

class FfmpegCommandSuite extends FunSuite:
  private val Source = Uri.unsafeFromString("https://example.com/video.mkv")

  test("uses stream copy and writes to stdout") {
    val command = FfmpegCommand.build(Source, RemuxFormat.Matroska)

    assert(command.args.contains("-nostdin"))
    assert(command.args.contains("-c"))
    assert(command.args.contains("copy"))
    assert(!command.args.contains("+faststart"))
    assert(command.args.takeRight(3) == Vector("-f", "matroska", "pipe:1"))
  }

  test("selects Matroska output") {
    val command = FfmpegCommand.build(Source, RemuxFormat.Matroska)
    assertEquals(command.args(command.args.length - 2), "matroska")
    assertEquals(command.args.last, "pipe:1")
    assert(command.args.contains("0:s?"))
  }

  test("selects fragmented MP4 output") {
    val command = FfmpegCommand.build(Source, RemuxFormat.Mp4)

    assert(
      command.args.contains(
        "+frag_keyframe+empty_moov+default_base_moof"
      )
    )
    assertEquals(command.args(command.args.length - 2), "mp4")
    assertEquals(command.args.last, "pipe:1")
    assert(!command.args.contains("0:s?"))
  }

  test("keeps the source URL as an input") {
    val command = FfmpegCommand.build(Source, RemuxFormat.Matroska)
    val inputIndex = command.args.indexOf("-i")
    assert(inputIndex >= 0)
    assertEquals(command.args(inputIndex + 1), Source.renderString)
  }
