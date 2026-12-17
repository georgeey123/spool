package spool

import cats.effect.std.Console
import cats.effect.{ExitCode, IO, IOApp}

import spool.config.{CliAction, CliParser}
import spool.logging.AppLogger

object Main extends IOApp:

  override def run(args: List[String]): IO[ExitCode] =
    CliParser.parse(args) match
      case Left(error) =>
        Console[IO].errorln(error) *>
          Console[IO].errorln(CliParser.usage) *>
          IO.pure(ExitCode.Error)

      case Right(CliAction.ShowHelp) =>
        Console[IO].println(CliParser.usage).as(ExitCode.Success)

      case Right(CliAction.ShowVersion) =>
        Console[IO].println(s"Spool ${CliParser.Version}").as(ExitCode.Success)

      case Right(CliAction.Run(config)) =>
        AppLogger.create.flatMap { logger =>
          SpoolApp
            .run(config, logger)
            .handleErrorWith { error =>
              logger.error("fatal error", error).as(ExitCode.Error)
            }
        }
