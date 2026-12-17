package spool

import cats.effect.{ExitCode, IO}
import com.comcast.ip4s.*
import org.http4s.client.middleware.FollowRedirect
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import scala.concurrent.duration.*

import spool.bridge.TorrentBridge
import spool.config.{AppConfig, InputSource, RunMode}
import spool.domain.MediaSource
import spool.http.Routes
import spool.logging.AppLogger
import spool.player.IinaPlayer
import spool.streaming.{PassThroughBackend, RemuxBackend}
import spool.upstream.HttpUpstreamGateway

object SpoolApp:
  def run(config: AppConfig, logger: AppLogger): IO[ExitCode] =
    config.input match
      case InputSource.Direct(uri) =>
        serve(MediaSource(uri), config, logger)
      case InputSource.Torrent(magnet, bridge) =>
        TorrentBridge.open(magnet, bridge, logger).use { source =>
          serve(source, config, logger)
        }

  private def serve(
      source: MediaSource,
      config: AppConfig,
      logger: AppLogger
  ): IO[ExitCode] =
    EmberClientBuilder
      .default[IO]
      .withIdleTimeInPool(60.seconds)
      .withIdleConnectionTime(60.seconds)
      .withMaxTotal(8)
      .build
      .use { rawClient =>
        val client = FollowRedirect[IO](maxRedirects = 10)(rawClient)
        val gateway = new HttpUpstreamGateway(client, source)
        val passThrough = new PassThroughBackend(gateway, logger)

        RemuxBackend
          .create(source, config.remuxFormat, "ffmpeg", logger)
          .flatMap { remux =>
            val routes = new Routes(passThrough, remux, logger).http

            Port.fromInt(config.port) match
              case None =>
                IO.raiseError(
                  new IllegalArgumentException(
                    s"invalid port: ${config.port} (expected 0-65535)"
                  )
                )
              case Some(port) =>
                EmberServerBuilder
                  .default[IO]
                  .withHost(ipv4"127.0.0.1")
                  .withPort(port)
                  .withHttpApp(routes.orNotFound)
                  .build
                  .use { server =>
                    val boundPort = server.address.getPort
                    val path = config.mode match
                      case RunMode.Proxy => "/stream"
                      case RunMode.Remux => "/remux"
                    val localUrl = s"http://127.0.0.1:$boundPort$path"

                    val startup = for
                      _ <- logger.info(
                        s"listening on $localUrl (source: ${source.safeDescription}, mode: ${config.mode})"
                      )
                      _ <-
                        if config.openPlayer then
                          launchPlayer(config, localUrl, logger)
                        else
                          logger.info(
                            s"player not launched; open this URL in IINA: $localUrl"
                          )
                    yield ()

                    startup *> IO.never[ExitCode]
                  }
          }
      }

  private def launchPlayer(
      config: AppConfig,
      localUrl: String,
      logger: AppLogger
  ): IO[Unit] =
    IinaPlayer
      .launch(config.iinaCliPath, localUrl, logger)
      .handleErrorWith { error =>
        logger.warn(
          s"could not launch IINA (${error.getMessage}); open manually: $localUrl"
        )
      }
