package spool.bridge

import java.io.{BufferedReader, IOException, InputStreamReader}
import java.nio.charset.StandardCharsets
import java.util.concurrent.{TimeUnit, TimeoutException}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Resource}
import org.http4s.Uri

import spool.config.BridgeConfig
import spool.domain.MediaSource
import spool.logging.AppLogger

/**
 * Manages a torrent-to-HTTP bridge process (the bundled WebTorrent bridge by
 * default, or any `--bridge-cmd`).
 *
 * Spool stays torrent-agnostic: the bridge is any process that prints
 * `URL=http://...` on stdout once its local HTTP server is ready. The proxy
 * then streams from that URL exactly like a direct source.
 */
object TorrentBridge:

  def open(
      magnet: String,
      config: BridgeConfig,
      logger: AppLogger
  ): Resource[IO, MediaSource] =
    val checks =
      BundledBridge.checkTorrentFile(magnet) *>
        config.bundledScript.fold(IO.unit)(BundledBridge.preflight)
    for
      _ <- Resource.eval(checks)
      bridge <- Resource.make(start(magnet, config, logger))(stop(logger))
      uri <- Resource.eval(readUrl(bridge, config, logger))
    yield MediaSource(uri)

  private def start(
      magnet: String,
      config: BridgeConfig,
      logger: AppLogger
  ): IO[BridgeProcess] =
    logger.info(
      if config.bundledScript.isDefined then "starting bundled torrent bridge"
      else "starting external torrent bridge"
    ).attempt.void *>
      IO.blocking {
        val command = BridgeCommand.render(config.command, magnet)
        val builder = new ProcessBuilder("/bin/sh", "-c", command)
        builder.redirectError(ProcessBuilder.Redirect.INHERIT)
        builder.environment().put("SPOOL_MAGNET", magnet)
        val process = builder.start()
        try
          val output = new BufferedReader(
            new InputStreamReader(process.getInputStream, StandardCharsets.UTF_8)
          )
          BridgeProcess(process, output)
        catch
          case error: Throwable =>
            val _ = process.destroyForcibly()
            throw error
      }

  private def readUrl(
      bridge: BridgeProcess,
      config: BridgeConfig,
      logger: AppLogger
  ): IO[Uri] =
    val buffer = new StringBuilder

    def loop(): IO[Uri] =
      readAvailableLine(bridge.process, bridge.output, buffer).flatMap {
        case LineRead.Line(line) =>
          BridgeCommand.parseUrl(line) match
            case Some(uri) => IO.pure(uri)
            case None      => loop()
        case LineRead.Pending =>
          IO.sleep(PollInterval) *> loop()
        case LineRead.Eof =>
          IO.raiseError(
            new IOException(
              s"bridge exited before printing a valid URL= line (${exitDescription(bridge.process)})"
            )
          )
      }

    loop()
      .timeoutTo(
        config.startupTimeout,
        IO.raiseError(
          new TimeoutException(
            s"bridge did not print a URL= line within ${config.startupTimeout}"
          )
        )
      )
      .flatTap(uri =>
        logger
          .info(
            s"external torrent bridge ready: ${MediaSource(uri).safeDescription}"
          )
          .attempt
          .void
      )
      .flatTap(_ => drain(bridge.output))

  private def readAvailableLine(
      process: Process,
      output: BufferedReader,
      buffer: StringBuilder
  ): IO[LineRead] =
    IO.blocking {
      var result: LineRead = LineRead.Pending
      var reading = true
      var processed = 0

      while reading && processed < MaxReadPerPoll do
        if !output.ready() then
          if !process.isAlive then result = LineRead.Eof
          reading = false
        else
          val value = output.read()
          processed += 1
          if value == -1 then
            result = LineRead.Eof
            reading = false
          else if value == '\n' then
            result = LineRead.Line(buffer.toString.stripSuffix("\r"))
            buffer.setLength(0)
            reading = false
          else if buffer.length < MaxLineLength then
            buffer.append(value.toChar)

      result
    }

  private def drain(output: BufferedReader): IO[Unit] =
    IO.blocking {
      while output.readLine() != null do ()
    }.attempt.void.start.void

  private def stop(logger: AppLogger)(bridge: BridgeProcess): IO[Unit] =
    IO.blocking {
      val process = bridge.process
      val descendants = process.descendants().toList.asScala.toList
      try
        descendants.foreach(stopHandle)
        process.destroy()
        if !process.waitFor(StopGraceSeconds, TimeUnit.SECONDS) then
          descendants.foreach(forceStopHandle)
          val _ = process.destroyForcibly()
          val _ = process.waitFor(StopGraceSeconds, TimeUnit.SECONDS)
        ()
      finally
        try outputClose(bridge.output)
        catch case _: IOException => ()
    }.handleError { _ =>
      bridge.process.descendants().toList.asScala.foreach(forceStopHandle)
      val _ = bridge.process.destroyForcibly()
      ()
    }.attempt.void *>
      logger.info("external torrent bridge stopped").attempt.void

  private def stopHandle(handle: ProcessHandle): Unit =
    if handle.isAlive then
      val _ = handle.destroy()

  private def forceStopHandle(handle: ProcessHandle): Unit =
    if handle.isAlive then
      val _ = handle.destroyForcibly()

  private def outputClose(output: BufferedReader): Unit =
    output.close()

  private def exitDescription(process: Process): String =
    if process.isAlive then "bridge is still running"
    else s"bridge exit code ${process.exitValue()}"

  private val StopGraceSeconds = 2L
  private val PollInterval = 20.millis
  private val MaxLineLength = 64 * 1024
  private val MaxReadPerPoll = 8 * 1024

  private enum LineRead:
    case Line(value: String)
    case Pending
    case Eof

  private final case class BridgeProcess(
      process: Process,
      output: BufferedReader
  )
