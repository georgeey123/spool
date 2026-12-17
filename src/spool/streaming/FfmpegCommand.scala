package spool.streaming

import org.http4s.Uri

import spool.config.RemuxFormat

final case class FfmpegCommand(program: String, args: Vector[String]):
  def display: String = (program +: args).mkString(" ")

object FfmpegCommand:
  /**
   * Builds a stream-copy remux command.
   *
   * No input is written to disk and no codec is re-encoded. Output always goes
   * to stdout so the process can be piped directly to the player.
   */
  def build(
      source: Uri,
      format: RemuxFormat,
      program: String = "ffmpeg"
  ): FfmpegCommand =
    val input = Vector(
      "-hide_banner",
      "-loglevel",
      "warning",
      "-nostdin",
      "-fflags",
      "+genpts",
      "-probesize",
      "5M",
      "-analyzeduration",
      "5M",
      "-reconnect",
      "1",
      "-reconnect_streamed",
      "1",
      "-reconnect_delay_max",
      "5",
      "-rw_timeout",
      "15000000",
      "-i",
      source.renderString
    )

    val output = format match
      case RemuxFormat.Matroska =>
        Vector(
          "-map",
          "0:v:0?",
          "-map",
          "0:a:0?",
          "-map",
          "0:s?",
          "-c",
          "copy",
          "-f",
          "matroska",
          "pipe:1"
        )
      case RemuxFormat.Mp4 =>
        Vector(
          "-map",
          "0:v:0?",
          "-map",
          "0:a:0?",
          "-c",
          "copy",
          "-movflags",
          "+frag_keyframe+empty_moov+default_base_moof",
          "-f",
          "mp4",
          "pipe:1"
        )

    FfmpegCommand(program, input ++ output)
