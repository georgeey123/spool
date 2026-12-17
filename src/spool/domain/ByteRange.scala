package spool.domain

/** A single byte range parsed from an HTTP `Range: bytes=...` header. */
enum ByteRange:
  case Closed(start: Long, end: Long)
  case OpenEnded(start: Long)
  case Suffix(length: Long)

object ByteRange:
  private val Prefix = "bytes="

  /**
   * Parses the first range of a `Range` header.
   *
   * Multi-range requests are intentionally not parsed in v1. The raw header is
   * still forwarded upstream, but this method returns `None` for them so future
   * cache/seek layers can explicitly decide how to handle multipart ranges.
   */
  def parse(headerValue: String): Option[ByteRange] =
    val trimmed = headerValue.trim
    if !trimmed.regionMatches(true, 0, Prefix, 0, Prefix.length) then None
    else
      val spec = trimmed.substring(Prefix.length).trim
      if spec.contains(',') then None else parseSingle(spec)

  def render(range: ByteRange): String =
    range match
      case ByteRange.Closed(start, end) => s"bytes=$start-$end"
      case ByteRange.OpenEnded(start)   => s"bytes=$start-"
      case ByteRange.Suffix(length)     => s"bytes=-$length"

  private def parseSingle(spec: String): Option[ByteRange] =
    spec.split("-", -1).toList match
      case start :: end :: Nil =>
        (start.trim, end.trim) match
          case ("", "") => None
          case ("", suffix) =>
            parseLong(suffix).filter(_ > 0).map(ByteRange.Suffix.apply)
          case (from, "") =>
            parseLong(from).map(ByteRange.OpenEnded.apply)
          case (from, to) =>
            for
              start <- parseLong(from)
              end <- parseLong(to)
              if start <= end
            yield ByteRange.Closed(start, end)
      case _ => None

  private def parseLong(value: String): Option[Long] =
    value.toLongOption.filter(_ >= 0)
