package spool.bridge

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeoutException

import scala.concurrent.duration.*

import cats.effect.IO
import munit.CatsEffectSuite

import spool.config.BridgeConfig
import spool.logging.AppLogger

class TorrentBridgeSuite extends CatsEffectSuite:
  private val Magnet = "magnet:?xt=urn:btih:test"

  test("reads the ready URL and stops the bridge process on release") {
    val pidFile = Files.createTempFile("spool-bridge", ".pid")
    val url = "http://127.0.0.1:43123/stream"
    val pidVariable = "$$"
    val command =
      s"echo $pidVariable > ${BridgeCommand.shellQuote(pidFile.toString)}; " +
        s"echo '[bridge] loading'; echo URL=$url; exec sleep 30"

    val config = BridgeConfig(command, startupTimeout = 5.seconds)

    TorrentBridge
      .open(Magnet, config, AppLogger.noop)
      .use { source =>
        IO.blocking {
          assertEquals(source.uri.renderString, url)
          val pid = Files.readString(pidFile).trim.toLong
          assert(isAlive(pid), "bridge should be running while the resource is open")
        }
      }
      .flatMap { _ =>
        IO.blocking {
          val pid = Files.readString(pidFile).trim.toLong
          assert(!isAlive(pid), "bridge should be stopped after resource release")
        }
      }
      .guarantee(IO.blocking(Files.deleteIfExists(pidFile)).void)
  }

  test("fails when the bridge exits before printing a URL") {
    val config = BridgeConfig("echo not-a-url", startupTimeout = 5.seconds)
    interceptIO[IOException] {
      TorrentBridge.open(Magnet, config, AppLogger.noop).use_
    }
  }

  test("fails when the bridge startup times out") {
    val config = BridgeConfig("exec sleep 30", startupTimeout = 200.millis)
    interceptIO[TimeoutException] {
      TorrentBridge.open(Magnet, config, AppLogger.noop).use_
    }
  }

  private def isAlive(pid: Long): Boolean =
    ProcessHandle.of(pid).map(_.isAlive).orElse(false)
