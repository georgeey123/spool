package spool.upstream

import cats.effect.IO
import org.http4s.{Method, Request, Response}
import org.http4s.client.Client

import spool.domain.{MediaSource, PlayerStreamRequest}
import spool.http.HeaderPolicy

/**
 * Default upstream implementation.
 *
 * `Client#toHttpApp` is deliberate: it ties the lifetime of the upstream
 * connection to the lifetime of the response body. Returning `resp.body` from
 * inside `run(...).use(...)` would release the connection too early.
 */
final class HttpUpstreamGateway(
    client: Client[IO],
    source: MediaSource
) extends UpstreamGateway:

  override def open(
      method: Method,
      request: PlayerStreamRequest
  ): IO[Response[IO]] =
    val headers = HeaderPolicy.upstreamRequestHeaders(
      extraHeaders = source.extraHeaders,
      request = request,
      userAgent = source.userAgent
    )

    val upstreamRequest = Request[IO](
      method = method,
      uri = source.uri,
      headers = headers
    )

    client
      .toHttpApp
      .run(upstreamRequest)
      .map(_.transformHeaders(HeaderPolicy.sanitizeResponse))
