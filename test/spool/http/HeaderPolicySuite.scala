package spool.http

import munit.FunSuite
import org.http4s.{Header, Headers}
import org.typelevel.ci.*

import spool.domain.PlayerStreamRequest

class HeaderPolicySuite extends FunSuite:
  test("removes hop-by-hop response headers") {
    val response = Headers(
      List(
        Header.Raw(ci"Content-Type", "video/mp4"),
        Header.Raw(ci"Content-Length", "123"),
        Header.Raw(ci"Connection", "keep-alive"),
        Header.Raw(ci"Transfer-Encoding", "chunked")
      )
    )

    val sanitized = HeaderPolicy.sanitizeResponse(response)

    assertEquals(sanitized.get(ci"Connection"), None)
    assertEquals(sanitized.get(ci"Transfer-Encoding"), None)
    assertEquals(sanitized.get(ci"Content-Type").map(_.head.value), Some("video/mp4"))
    assertEquals(sanitized.get(ci"Content-Length").map(_.head.value), Some("123"))
  }

  test("adds range, if-range, identity encoding, and user agent") {
    val request = PlayerStreamRequest(
      range = Some("bytes=10-20"),
      ifRange = Some("\"etag\"")
    )

    val headers = HeaderPolicy.upstreamRequestHeaders(
      extraHeaders = Headers.empty,
      request = request,
      userAgent = "test-agent"
    )

    assertEquals(headers.get(ci"Range").map(_.head.value), Some("bytes=10-20"))
    assertEquals(headers.get(ci"If-Range").map(_.head.value), Some("\"etag\""))
    assertEquals(headers.get(ci"Accept-Encoding").map(_.head.value), Some("identity"))
    assertEquals(headers.get(ci"User-Agent").map(_.head.value), Some("test-agent"))
  }

  test("overrides conflicts from extra headers") {
    val extra = Headers(
      List(
        Header.Raw(ci"Range", "bytes=0-1"),
        Header.Raw(ci"Host", "wrong.example"),
        Header.Raw(ci"User-Agent", "wrong-agent"),
        Header.Raw(ci"X-Custom", "kept")
      )
    )

    val headers = HeaderPolicy.upstreamRequestHeaders(
      extraHeaders = extra,
      request = PlayerStreamRequest(Some("bytes=5-10"), None),
      userAgent = "real-agent"
    )

    assertEquals(headers.get(ci"Range").map(_.head.value), Some("bytes=5-10"))
    assertEquals(headers.get(ci"Host"), None)
    assertEquals(headers.get(ci"User-Agent").map(_.head.value), Some("real-agent"))
    assertEquals(headers.get(ci"X-Custom").map(_.head.value), Some("kept"))
  }
