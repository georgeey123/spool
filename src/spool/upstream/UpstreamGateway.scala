package spool.upstream

import cats.effect.IO
import org.http4s.{Method, Response}

import spool.domain.PlayerStreamRequest

/**
 * Opens a remote media response.
 *
 * A future cache/seek implementation can decorate this interface without
 * changing the HTTP routes or the player integration.
 */
trait UpstreamGateway:
  def open(method: Method, request: PlayerStreamRequest): IO[Response[IO]]
