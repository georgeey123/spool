package spool.config

import java.nio.file.Path

import scala.concurrent.duration.*

import org.http4s.Uri

enum RunMode:
  case Proxy, Remux

enum RemuxFormat:
  case Matroska, Mp4

/**
 * How to start the torrent-to-HTTP bridge.
 *
 * `command` is always a complete `/bin/sh` template with a `{magnet}`
 * placeholder. When the user does not pass `--bridge-cmd`, the CLI builds it
 * for the bundled WebTorrent bridge and sets `bundledScript`, so startup can
 * check that the script and its dependencies are installed.
 */
final case class BridgeConfig(
    command: String,
    startupTimeout: FiniteDuration = 120.seconds,
    bundledScript: Option[Path] = None
)

/** Settings for the bundled bridge's bounded piece cache. */
final case class TorrentCache(
    sizeMb: Int = TorrentCache.DefaultSizeMb,
    dir: Option[Path] = None,
    memory: Boolean = false
)

object TorrentCache:
  val DefaultSizeMb: Int = 300
  val MaxSizeMb: Int = 1024 * 1024

enum InputSource:
  case Direct(uri: Uri)
  /** `magnet` is a magnet URI, a `.torrent` file path, or a `.torrent` URL. */
  case Torrent(magnet: String, bridge: BridgeConfig)

final case class AppConfig(
    input: InputSource,
    mode: RunMode = RunMode.Proxy,
    port: Int = 0,
    openPlayer: Boolean = false,
    remuxFormat: RemuxFormat = RemuxFormat.Matroska,
    iinaCliPath: Path = AppConfig.DefaultIinaCliPath
)

object AppConfig:
  val DefaultIinaCliPath: Path =
    Path.of("/Applications/IINA.app/Contents/MacOS/iina-cli")
