package spool.bridge

import org.http4s.Uri

/** Pure helpers for talking to an external torrent-to-HTTP bridge. */
object BridgeCommand:

  private val UrlLine = """(?i)^\s*URL\s*=\s*(\S+)\s*$""".r
  private val AnsiEscape = "\u001b\\[[0-9;]*[A-Za-z]".r

  /** Substitute an already shell-quoted magnet into the command template. */
  def render(template: String, magnet: String): String =
    template.replace("{magnet}", shellQuote(magnet))

  /** Quote one argument for /bin/sh without allowing command substitution. */
  def shellQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

  /**
   * Parse a bridge readiness line.
   *
   * The bridge contract is deliberately strict: logs belong on stderr, and
   * only a line of the form `URL=http://...` (or https) starts the proxy.
   */
  def parseUrl(line: String): Option[Uri] =
    val cleaned = AnsiEscape.replaceAllIn(line, "").trim
    UrlLine.findFirstMatchIn(cleaned).flatMap { matched =>
      Uri.fromString(matched.group(1)).toOption.filter { uri =>
        val isHttp = uri.scheme.exists(s =>
          s == Uri.Scheme.http || s == Uri.Scheme.https
        )
        isHttp && uri.host.nonEmpty
      }
    }
