package spool.streaming

import cats.effect.{Clock, IO, Ref}
import fs2.Stream
import org.http4s.{Method, Response}

import spool.domain.PlayerStreamRequest
import spool.logging.AppLogger
import spool.upstream.UpstreamGateway

/**
 * Zero-storage pass-through backend.
 *
 * The upstream response body is forwarded unchanged. `Range` and `If-Range`
 * are forwarded by the gateway, which means seeking works whenever the origin
 * supports it. Adding a local cache later should be a matter of introducing a
 * different `UpstreamGateway`, not changing this backend's contract.
 */
final class PassThroughBackend(
    gateway: UpstreamGateway,
    logger: AppLogger
) extends StreamingBackend:

  override def open(
      method: Method,
      request: PlayerStreamRequest
  ): IO[Response[IO]] =
    for
      sent <- Ref.of[IO, Long](0L)
      started <- Clock[IO].monotonic
      response <- gateway.open(method, request)
      _ <- logger
        .info(
          s"stream opened: method=${method.name}, status=${response.status.code}, " +
            s"range=${request.range.getOrElse("none")}"
        )
        .attempt
        .void
      body = response.body.chunks
        .evalTap(chunk => sent.update(_ + chunk.size.toLong))
        .flatMap(Stream.chunk)
        .onFinalize {
          (for
            total <- sent.get
            finished <- Clock[IO].monotonic
            elapsedSeconds = (finished - started).toSeconds
            _ <- logger.info(
              s"stream closed: status=${response.status.code}, bytes=$total, " +
                s"seconds=$elapsedSeconds"
            )
          yield ()).attempt.void
        }
    yield response.withBodyStream(body)
