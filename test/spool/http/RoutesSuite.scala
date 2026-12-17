package spool.http

import cats.effect.{IO, Ref}
import munit.CatsEffectSuite
import org.http4s.{Header, Headers, Method, Request, Response, Status, Uri}
import org.typelevel.ci.*

import spool.domain.PlayerStreamRequest
import spool.logging.AppLogger
import spool.streaming.StreamingBackend

class RoutesSuite extends CatsEffectSuite:
  private val okBackend: StreamingBackend = new StreamingBackend:
    override def open(
        method: Method,
        request: PlayerStreamRequest
    ): IO[Response[IO]] =
      IO.pure(Response[IO](Status.Ok).withEntity("stream"))

  private val routes = new Routes(okBackend, okBackend, AppLogger.noop).http.orNotFound

  test("health returns ok") {
    for
      response <- routes.run(
        Request[IO](Method.GET, Uri.unsafeFromString("/health"))
      )
      body <- response.bodyText.compile.string
    yield
      assertEquals(response.status, Status.Ok)
      assertEquals(body, "ok\n")
  }

  test("stream forwards the range request to the backend") {
    Ref.of[IO, Option[PlayerStreamRequest]](None).flatMap { captured =>
      val backend = new StreamingBackend:
        override def open(
            method: Method,
            request: PlayerStreamRequest
        ): IO[Response[IO]] =
          captured.set(Some(request)).as(
            Response[IO](Status.PartialContent).withEntity("bytes")
          )

      val app = new Routes(backend, backend, AppLogger.noop).http.orNotFound
      val request = Request[IO](
        Method.GET,
        Uri.unsafeFromString("/stream"),
        headers = Headers(
          List(Header.Raw(ci"Range", "bytes=10-20"))
        )
      )

      for
        response <- app.run(request)
        seen <- captured.get
      yield
        assertEquals(response.status, Status.PartialContent)
        assertEquals(seen.flatMap(_.range), Some("bytes=10-20"))
    }
  }

  test("maps backend failures to 502") {
    val failing = new StreamingBackend:
      override def open(
          method: Method,
          request: PlayerStreamRequest
      ): IO[Response[IO]] =
        IO.raiseError(new RuntimeException("boom"))

    val app = new Routes(failing, failing, AppLogger.noop).http.orNotFound

    app
      .run(Request[IO](Method.GET, Uri.unsafeFromString("/stream")))
      .map(response => assertEquals(response.status, Status.BadGateway))
  }

  test("rejects writes on stream") {
    routes
      .run(Request[IO](Method.POST, Uri.unsafeFromString("/stream")))
      .map(response => assertEquals(response.status, Status.MethodNotAllowed))
  }
