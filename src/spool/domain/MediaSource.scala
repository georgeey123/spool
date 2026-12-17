package spool.domain

import org.http4s.{Headers, Uri}

/**
 * A fixed remote media location.
 *
 * `extraHeaders` is intentionally present even though v1 only supports plain
 * direct URLs: adding cookies, a referer, or a custom user agent later should
 * not require changing the streaming backends.
 */
final case class MediaSource(
    uri: Uri,
    userAgent: String,
    extraHeaders: Headers
):
  /** A log-safe description that never includes query parameters or tokens. */
  def safeDescription: String =
    val scheme = uri.scheme.fold("http")(_.value)
    val host = uri.host.fold("<unknown-host>")(_.value)
    val port = uri.port.fold("")(p => s":$p")
    s"$scheme://$host$port"

object MediaSource:
  val DefaultUserAgent: String = "Spool/0.3 (macOS)"

  def apply(uri: Uri): MediaSource =
    MediaSource(uri, DefaultUserAgent, Headers.empty)
