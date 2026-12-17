package spool.logging

import cats.effect.IO
import org.typelevel.log4cats.slf4j.Slf4jLogger

/** Small logging seam so services stay testable without a real backend. */
trait AppLogger:
  def info(message: => String): IO[Unit]
  def warn(message: => String): IO[Unit]
  def error(message: => String): IO[Unit]
  def error(message: => String, cause: Throwable): IO[Unit]

object AppLogger:
  def create: IO[AppLogger] =
    Slf4jLogger.create[IO].map { logger =>
      new AppLogger:
        override def info(message: => String): IO[Unit] =
          logger.info(message)

        override def warn(message: => String): IO[Unit] =
          logger.warn(message)

        override def error(message: => String): IO[Unit] =
          logger.error(message)

        override def error(message: => String, cause: Throwable): IO[Unit] =
          logger.error(cause)(message)
    }

  val noop: AppLogger = new AppLogger:
    override def info(message: => String): IO[Unit] = IO.unit
    override def warn(message: => String): IO[Unit] = IO.unit
    override def error(message: => String): IO[Unit] = IO.unit
    override def error(message: => String, cause: Throwable): IO[Unit] = IO.unit
