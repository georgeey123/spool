package spool.domain

import munit.FunSuite

class ByteRangeSuite extends FunSuite:
  test("parses a closed range") {
    assertEquals(
      ByteRange.parse("bytes=0-99"),
      Some(ByteRange.Closed(0, 99))
    )
  }

  test("parses an open-ended range") {
    assertEquals(
      ByteRange.parse("bytes=1024-"),
      Some(ByteRange.OpenEnded(1024))
    )
  }

  test("parses a suffix range") {
    assertEquals(
      ByteRange.parse("bytes=-512"),
      Some(ByteRange.Suffix(512))
    )
  }

  test("is case-insensitive about the unit") {
    assertEquals(
      ByteRange.parse("BYTES=10-20"),
      Some(ByteRange.Closed(10, 20))
    )
  }

  test("rejects multiple ranges") {
    assertEquals(ByteRange.parse("bytes=0-9,20-29"), None)
  }

  test("rejects inverted ranges") {
    assertEquals(ByteRange.parse("bytes=20-10"), None)
  }

  test("rejects malformed values") {
    assertEquals(ByteRange.parse("items=0-9"), None)
    assertEquals(ByteRange.parse("bytes=a-b"), None)
    assertEquals(ByteRange.parse("bytes=-"), None)
    assertEquals(ByteRange.parse("bytes=0"), None)
  }

  test("renders ranges") {
    assertEquals(ByteRange.render(ByteRange.Closed(5, 9)), "bytes=5-9")
    assertEquals(ByteRange.render(ByteRange.OpenEnded(5)), "bytes=5-")
    assertEquals(ByteRange.render(ByteRange.Suffix(5)), "bytes=-5")
  }
