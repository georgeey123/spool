package spool.streaming

import java.util.concurrent.TimeUnit

import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Resource}
import cats.effect.std.Semaphore
import org.http4s.{Header, Headers, Method, Response, Status}
import org.typelevel.ci.*

import spool.config.RemuxFormat
import spool.domain.{MediaSource, PlayerStreamRequest}
import spool.logging.AppLogger

/**
 * Forward-only ffmpeg remux backend.
 *
 * This path is intentionally a last resort: it adds a process and loses
 * random access, but it makes otherwise unplayable containers consumable
 * without writing anything to disk.
 */
final class RemuxBackend private (
    source: MediaSource,
    format: RemuxFormat,
    ffmpegProgram: String,
    logger: AppLogger,
    slot: Semaphore[IO]
) extends StreamingBackend:

  override def open(
      method: Method,
      request: PlayerStreamRequest
  ): IO[Response[IO]] =
    if method != Method.GET then
      IO.pure(
        Response[IO](Status.MethodNotAllowed).withEntity("GET only\n")
      )
    else
      slot.tryAcquire.flatMap {
        case false =>
          IO.pure(
            Response[IO](Status.TooManyRequests)
              .withEntity("another remux stream is already running\n")
          )
        case true =>
          val process = Resource.make(startProcess)(stopProcess)
          process.allocated.attempt.flatMap {
            case Left(error) =>
              slot.release *> IO.raiseError(error)
            case Right((child, release)) =>
              val body = ProcessStream
                .fromInputStream(child.getInputStream, RemuxBackend.ChunkSize)
                .onFinalize(release)

              logger
                .info(
                  s"remux opened: format=$format, range=${request.range.getOrElse("none")}"
                )
                .attempt
                .void
                .as(
                  Response[IO](Status.Ok, headers = responseHeaders)
                    .withBodyStream(body)
                )
          }
      }.handleErrorWith { error =>
        logger.error("remux failed", error) *>
          IO.pure(
            Response[IO](Status.BadGateway)
              .withEntity("ffmpeg remux failed; check that ffmpeg is installed\n")
          )
      }

  private def startProcess: IO[Process] =
    IO.blocking {
      val command = FfmpegCommand.build(source.uri, format, ffmpegProgram)
      val builder = new ProcessBuilder((command.program +: command.args).asJava)
      val _ = builder.redirectError(ProcessBuilder.Redirect.INHERIT)
      builder.start()
    }

  private def stopProcess(child: Process): IO[Unit] =
    IO.blocking {
      child.destroy()
      if !child.waitFor(StopGraceSeconds, TimeUnit.SECONDS) then
        val _ = child.destroyForcibly()
        val _ = child.waitFor(StopGraceSeconds, TimeUnit.SECONDS)
      ()
    }.handleError { _ =>
      val _ = child.destroyForcibly()
      ()
    }.guarantee(slot.release)

  private def responseHeaders: Headers =
    Headers(
      Header.Raw(ci"Content-Type", contentType),
      Header.Raw(ci"Cache-Control", "no-store"),
      Header.Raw(ci"X-Content-Type-Options", "nosniff")
    )

  private def contentType: String =
    format match
      case RemuxFormat.Matroska => "video/x-matroska"
      case RemuxFormat.Mp4      => "video/mp4"

  private val StopGraceSeconds = 2L

object RemuxBackend:
  private val ChunkSize: Int = 64 * 1024

  def create(
      source: MediaSource,
      format: RemuxFormat,
      ffmpegProgram: String,
      logger: AppLogger
  ): IO[RemuxBackend] =
    Semaphore[IO](1).map(new RemuxBackend(source, format, ffmpegProgram, logger, _))
