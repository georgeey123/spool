package spool.streaming

import java.io.InputStream

import cats.effect.IO
import fs2.{Chunk, Stream}

/** Adapts a blocking `InputStream` from a child process into an fs2 stream. */
object ProcessStream:
  def fromInputStream(input: InputStream, chunkSize: Int): Stream[IO, Byte] =
    require(chunkSize > 0, "chunkSize must be positive")

    def readChunk: IO[Option[Array[Byte]]] =
      IO.blocking {
        val buffer = new Array[Byte](chunkSize)
        val read = input.read(buffer)
        if read < 0 then None
        else if read == 0 then Some(Array.emptyByteArray)
        else Some(buffer.take(read))
      }

    Stream
      .repeatEval(readChunk)
      .unNoneTerminate
      .flatMap(bytes => Stream.chunk(Chunk.array(bytes)))
      .onFinalize(IO.blocking(input.close()).attempt.void)
