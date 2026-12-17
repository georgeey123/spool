package spool.http

import cats.effect.IO
import org.http4s.HttpRoutes
import org.http4s.dsl.io.*
import org.http4s.{Request, Response, Status}

import spool.domain.PlayerStreamRequest
import spool.logging.AppLogger
import spool.streaming.StreamingBackend

/** All HTTP endpoints exposed to the local player. */
final class Routes(
    passThrough: StreamingBackend,
    remux: StreamingBackend,
    logger: AppLogger
):
  val http: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "health" =>
      Ok("ok\n")

    case GET -> Root =>
      Ok(
        """Spool
          |
          |GET /stream   zero-disk pass-through
          |GET /remux    ffmpeg stream-copy remux
          |GET /health   readiness
          |""".stripMargin
      )

    case req @ GET -> Root / "stream" =>
      stream(passThrough, req)

    case req @ HEAD -> Root / "stream" =>
      stream(passThrough, req)

    case req @ GET -> Root / "remux" =>
      stream(remux, req)

    case HEAD -> Root / "remux" =>
      IO.pure(Response[IO](Status.MethodNotAllowed).withEntity("GET only\n"))

    case _ -> Root / "stream" =>
      methodNotAllowed

    case _ -> Root / "remux" =>
      methodNotAllowed
  }

  private def stream(
      backend: StreamingBackend,
      request: Request[IO]
  ): IO[Response[IO]] =
    val playerRequest = PlayerStreamRequest.from(request)
    backend
      .open(request.method, playerRequest)
      .handleErrorWith { error =>
        logger.error(
          s"stream request failed: method=${request.method.name}, path=${request.uri.path.renderString}",
          error
        ) *> IO.pure(
          Response[IO](Status.BadGateway)
            .withEntity("stream failed; check the source URL and logs\n")
        )
      }

  private def methodNotAllowed: IO[Response[IO]] =
    IO.pure(
      Response[IO](Status.MethodNotAllowed)
        .withEntity("method not allowed\n")
    )
