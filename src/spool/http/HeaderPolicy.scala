package spool.http

import org.http4s.{Header, Headers}
import org.typelevel.ci.*

import spool.domain.PlayerStreamRequest

/**
 * Centralized HTTP header policy.
 *
 * Keeping this logic in one place makes it easy to add authentication headers,
 * cookies, or origin-specific tweaks without touching the streaming backends.
 */
object HeaderPolicy:
  private val HopByHop: Set[CIString] = Set(
    ci"Connection",
    ci"Keep-Alive",
    ci"Proxy-Authenticate",
    ci"Proxy-Authorization",
    ci"TE",
    ci"Trailer",
    ci"Transfer-Encoding",
    ci"Upgrade"
  )

  private val OverriddenRequestHeaders: Set[CIString] = Set(
    ci"Host",
    ci"Content-Length",
    ci"Accept",
    ci"Accept-Encoding",
    ci"User-Agent",
    ci"Range",
    ci"If-Range"
  )

  /** Copies only end-to-end response headers back to the player. */
  def sanitizeResponse(headers: Headers): Headers =
    Headers(headers.headers.filterNot(header => HopByHop.contains(header.name)))

  /**
   * Builds the upstream request headers from a fixed source and the player's
   * current range request.
   */
  def upstreamRequestHeaders(
      extraHeaders: Headers,
      request: PlayerStreamRequest,
      userAgent: String
  ): Headers =
    val base = extraHeaders.headers.filterNot(header =>
      HopByHop.contains(header.name) || OverriddenRequestHeaders.contains(header.name)
    )

    val overrides = List(
      Header.Raw(ci"Accept", "*/*"),
      Header.Raw(ci"Accept-Encoding", "identity"),
      Header.Raw(ci"User-Agent", userAgent)
    ) ++ request.range.map(value => Header.Raw(ci"Range", value)).toList ++
      request.ifRange.map(value => Header.Raw(ci"If-Range", value)).toList

    Headers(base ++ overrides)
