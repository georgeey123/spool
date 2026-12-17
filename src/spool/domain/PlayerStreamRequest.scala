package spool.domain

import org.http4s.Request
import org.typelevel.ci.*

/**
 * The parts of a player request that affect media delivery.
 *
 * Keeping this separate from http4s' `Request` lets alternative backends
 * (future disk cache, seeking, multi-connection fetch) consume a stable,
 * transport-agnostic representation.
 */
final case class PlayerStreamRequest(
    range: Option[String],
    ifRange: Option[String]
):
  def byteRange: Option[ByteRange] = range.flatMap(ByteRange.parse)

object PlayerStreamRequest:
  val empty: PlayerStreamRequest = PlayerStreamRequest(None, None)

  def from[F[_]](request: Request[F]): PlayerStreamRequest =
    PlayerStreamRequest(
      range = headerValue(request, ci"Range"),
      ifRange = headerValue(request, ci"If-Range")
    )

  private def headerValue[F[_]](
      request: Request[F],
      name: CIString
  ): Option[String] =
    request.headers.get(name).map(_.head.value).filter(_.nonEmpty)
