package spool.player

import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit

import cats.effect.IO
import scala.jdk.CollectionConverters.*

import spool.logging.AppLogger

final case class IinaCommand(program: String, args: Vector[String])

/** Launches IINA with a RAM-only mpv cache. */
object IinaPlayer:
  private val MpvOptions: Vector[String] = Vector(
    "--mpv-cache=yes",
    "--mpv-demuxer-max-bytes=512MiB",
    "--mpv-demuxer-max-back-bytes=64MiB",
    "--mpv-demuxer-readahead-secs=30",
    "--mpv-cache-on-disk=no"
  )

  def buildCommand(cliPath: Path, url: String): IinaCommand =
    IinaCommand(
      program = cliPath.toString,
      args = Vector("--no-stdin") ++ MpvOptions :+ url
    )

  def buildFallbackCommand(url: String): IinaCommand =
    IinaCommand(program = "open", args = Vector("-a", "IINA", url))

  def launch(
      cliPath: Path,
      url: String,
      logger: AppLogger
  ): IO[Unit] =
    if Files.isExecutable(cliPath) then
      logger.info(s"launching IINA: $url") *> run(buildCommand(cliPath, url))
    else
      logger.warn(
        s"IINA CLI not found at $cliPath; falling back to 'open -a IINA'"
      ) *> run(buildFallbackCommand(url))

  private def run(command: IinaCommand): IO[Unit] =
    IO.blocking {
      val arguments = (command.program +: command.args).asJava
      val process = new ProcessBuilder(arguments).inheritIO().start()
      val _ = process.waitFor(StartupWaitSeconds, TimeUnit.SECONDS)
      ()
    }

  private val StartupWaitSeconds = 5L
