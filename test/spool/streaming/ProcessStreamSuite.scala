package spool.streaming

import java.io.ByteArrayInputStream

import munit.CatsEffectSuite

class ProcessStreamSuite extends CatsEffectSuite:
  test("streams every byte and closes the input stream") {
    val data = Array.tabulate[Byte](100_000)(index => index.toByte)
    var closed = false

    val input = new ByteArrayInputStream(data):
      override def close(): Unit =
        closed = true
        super.close()

    ProcessStream
      .fromInputStream(input, chunkSize = 4096)
      .compile
      .to(Array)
      .map { output =>
        assertEquals(output.toSeq, data.toSeq)
        assert(closed)
      }
  }
