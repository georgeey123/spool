package spool.bridge

import java.nio.file.{Files, Path}

import cats.effect.IO

import spool.config.TorrentCache

/**
 * The WebTorrent bridge shipped in `bridge/`.
 *
 * It streams with a bounded rolling piece cache, so a torrent much larger than
 * the free disk space can be watched end to end.
 */
object BundledBridge:
  val DefaultScript: Path = Path.of("bridge", "webtorrent-bridge.mjs")

  /** Build the `/bin/sh` template for the bundled bridge. Pure. */
  def command(
      script: Path,
      cache: TorrentCache,
      fileIndex: Option[Int],
      node: String = "node"
  ): String =
    val q = BridgeCommand.shellQuote
    val required = List(
      q(node),
      q(script.toString),
      "--magnet {magnet}",
      s"--cache-size ${cache.sizeMb}"
    )
    val optional =
      Option.when(cache.memory)("--memory").toList ++
        cache.dir.map(dir => s"--cache-dir ${q(dir.toString)}") ++
        fileIndex.map(index => s"--index $index")
    (required ++ optional).mkString(" ")

  /** Fail fast with install guidance instead of a bare bridge exit code. */
  def preflight(script: Path): IO[Unit] =
    IO.blocking {
      val absolute = script.toAbsolutePath.normalize
      if !Files.isRegularFile(absolute) then
        throw new IllegalStateException(
          s"bundled torrent bridge not found at $absolute; run from the spool " +
            "folder or pass --bridge-script <path>"
        )
      val modules = absolute.getParent.resolve("node_modules").resolve("webtorrent")
      if !Files.isDirectory(modules) then
        throw new IllegalStateException(
          s"torrent bridge dependencies are missing; run: npm --prefix ${absolute.getParent} install"
        )
    }

  /** A local `.torrent` path must exist before the bridge is started. */
  def checkTorrentFile(input: String): IO[Unit] =
    if input.startsWith("magnet:") || input.matches("(?i)^https?://.*") then IO.unit
    else
      IO.blocking {
        if !Files.isRegularFile(Path.of(input)) then
          throw new IllegalArgumentException(s"torrent file not found: $input")
      }
