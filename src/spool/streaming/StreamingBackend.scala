package spool.streaming

import cats.effect.IO
import org.http4s.{Method, Response}

import spool.domain.PlayerStreamRequest

/**
 * Produces a player-facing response.
 *
 * Implementations must attach resource cleanup to the response body: the
 * returned response may outlive the `open` call, and http4s will finalize the
 * body when the client disconnects or reaches EOF.
 */
trait StreamingBackend:
  def open(
      method: Method,
      request: PlayerStreamRequest
  ): IO[Response[IO]]
