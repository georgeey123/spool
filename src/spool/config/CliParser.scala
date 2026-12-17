package spool.config

import java.nio.file.{InvalidPathException, Path}

import scala.concurrent.duration.*

import org.http4s.Uri

import spool.bridge.BundledBridge

enum CliAction:
  case ShowHelp
  case ShowVersion
  case Run(config: AppConfig)

object CliParser:
  val Version: String = "0.3.0"

  private final case class Parsed(
      url: Option[String] = None,
      torrent: Option[String] = None,
      mode: RunMode = RunMode.Proxy,
      port: Int = 0,
      openPlayer: Boolean = false,
      remuxFormat: RemuxFormat = RemuxFormat.Matroska,
      iinaCliPath: Path = AppConfig.DefaultIinaCliPath,
      bridgeCommand: Option[String] = None,
      bridgeTimeout: FiniteDuration = 120.seconds,
      bridgeTimeoutSet: Boolean = false,
      bridgeScript: Option[Path] = None,
      cache: TorrentCache = TorrentCache(),
      cacheSet: List[String] = Nil,
      fileIndex: Option[Int] = None
  ):
    /** Bundled-bridge-only options the user supplied, in CLI order. */
    def bundledOptions: List[String] =
      (cacheSet.reverse ++ fileIndex.map(_ => "--file-index") ++
        bridgeScript.map(_ => "--bridge-script")).distinct

  def parse(args: List[String]): Either[String, CliAction] =
    loop(args, Parsed())

  val usage: String =
    s"""Spool - stream a large remote video or torrent without filling the disk
      |
      |Usage:
      |  spool --url <URL> [options]
      |  spool --magnet <magnet|file.torrent|URL> [options]
      |  spool <URL | magnet | file.torrent> [options]
      |
      |Source:
      |  --url <URL>                 Direct HTTP(S) media URL
      |  --magnet, --torrent <id>    Magnet URI, .torrent file, or .torrent URL
      |
      |Torrent options (bundled bridge):
      |  --cache-size <MB>           Max disk used for torrent pieces (default: ${TorrentCache.DefaultSizeMb})
      |  --cache-dir <dir>           Where the piece cache lives (default: temp dir)
      |  --memory                    Keep the piece cache in RAM (zero disk)
      |  --file-index <n>            File inside the torrent (default: largest)
      |  --bridge-script <path>      Bundled bridge script (default: ${BundledBridge.DefaultScript})
      |  --bridge-timeout <seconds>  Bridge startup timeout (default: 120)
      |  --bridge-cmd <command>      Use a custom bridge instead; {magnet} placeholder
      |
      |Delivery:
      |  --mode proxy|remux          Delivery mode (default: proxy)
      |  --port <0-65535>            Local port (default: 0 = ephemeral)
      |  --open, --no-open           Launch IINA after startup (default: no)
      |  --remux-format mkv|mp4      Remux container (default: mkv)
      |  --iina <path>               Path to iina-cli
      |  --help, -h                  Show this help
      |  --version, -V               Show version
      |
      |Examples:
      |  scala-cli run . -- --url "https://example.com/video.mp4" --open
      |  scala-cli run . -- "https://example.com/video.avi" --mode remux --open
      |  scala-cli run . -- "magnet:?xt=urn:btih:..." --open
      |  scala-cli run . -- ~/Downloads/movie.torrent --cache-size 500 --open
      |""".stripMargin

  private def loop(
      remaining: List[String],
      acc: Parsed
  ): Either[String, CliAction] =
    remaining match
      case Nil => finalize(acc)
      case "--" :: rest => positionalOnly(rest, acc)
      case ("--help" | "-h") :: _ => Right(CliAction.ShowHelp)
      case ("--version" | "-V") :: _ => Right(CliAction.ShowVersion)
      case "--open" :: rest => loop(rest, acc.copy(openPlayer = true))
      case "--no-open" :: rest => loop(rest, acc.copy(openPlayer = false))
      case "--memory" :: rest =>
        loop(
          rest,
          acc.copy(
            cache = acc.cache.copy(memory = true),
            cacheSet = "--memory" :: acc.cacheSet
          )
        )
      case option :: rest if option.startsWith("--") =>
        option.split("=", 2).toList match
          case flag :: value :: Nil => withValue(flag, value, rest, acc)
          case _                    => withoutValue(option, rest, acc)
      case option :: _ if option.startsWith("-") && option != "-" =>
        Left(s"unknown option: $option")
      case value :: rest =>
        addPositional(value, acc).flatMap(parsed => loop(rest, parsed))

  private def positionalOnly(
      remaining: List[String],
      acc: Parsed
  ): Either[String, CliAction] =
    remaining match
      case Nil => finalize(acc)
      case value :: rest =>
        addPositional(value, acc).flatMap(parsed => positionalOnly(rest, parsed))

  private def addPositional(
      value: String,
      acc: Parsed
  ): Either[String, Parsed] =
    if acc.torrent.nonEmpty || acc.url.nonEmpty then
      Left(s"unexpected argument: $value")
    else if looksLikeTorrent(value) then Right(acc.copy(torrent = Some(value)))
    else Right(acc.copy(url = Some(value)))

  private def looksLikeTorrent(value: String): Boolean =
    value.startsWith("magnet:") || isTorrentFileName(value)

  private def isTorrentFileName(value: String): Boolean =
    val withoutQuery = value.takeWhile(c => c != '?' && c != '#')
    withoutQuery.toLowerCase.endsWith(".torrent")

  private def withoutValue(
      option: String,
      rest: List[String],
      acc: Parsed
  ): Either[String, CliAction] =
    option match
      case "--url" | "--magnet" | "--torrent" | "--bridge-cmd" |
          "--bridge-timeout" | "--bridge-script" | "--cache-size" |
          "--cache-dir" | "--file-index" | "--mode" | "--port" |
          "--remux-format" | "--iina" =>
        rest match
          case value :: tail => withValue(option, value, tail, acc)
          case Nil           => Left(s"missing value for $option")
      case _ => Left(s"unknown option: $option")

  private def withValue(
      option: String,
      value: String,
      rest: List[String],
      acc: Parsed
  ): Either[String, CliAction] =
    option match
      case "--url" => loop(rest, acc.copy(url = Some(value)))
      case "--magnet" | "--torrent" =>
        loop(rest, acc.copy(torrent = Some(value)))
      case "--bridge-cmd" => loop(rest, acc.copy(bridgeCommand = Some(value)))
      case "--bridge-timeout" =>
        parseBridgeTimeout(value).flatMap(timeout =>
          loop(
            rest,
            acc.copy(bridgeTimeout = timeout, bridgeTimeoutSet = true)
          )
        )
      case "--bridge-script" =>
        parsePath(value).flatMap(path =>
          loop(rest, acc.copy(bridgeScript = Some(path)))
        )
      case "--cache-size" =>
        parseCacheSize(value).flatMap(size =>
          loop(
            rest,
            acc.copy(
              cache = acc.cache.copy(sizeMb = size),
              cacheSet = option :: acc.cacheSet
            )
          )
        )
      case "--cache-dir" =>
        parsePath(value).flatMap(path =>
          loop(
            rest,
            acc.copy(
              cache = acc.cache.copy(dir = Some(path)),
              cacheSet = option :: acc.cacheSet
            )
          )
        )
      case "--file-index" =>
        parseFileIndex(value).flatMap(index =>
          loop(rest, acc.copy(fileIndex = Some(index)))
        )
      case "--mode" =>
        parseMode(value).flatMap(mode => loop(rest, acc.copy(mode = mode)))
      case "--port" =>
        parsePort(value).flatMap(port => loop(rest, acc.copy(port = port)))
      case "--remux-format" =>
        parseRemuxFormat(value)
          .flatMap(format => loop(rest, acc.copy(remuxFormat = format)))
      case "--iina" =>
        parsePath(value).flatMap(path => loop(rest, acc.copy(iinaCliPath = path)))
      case "--open" | "--no-open" | "--memory" =>
        Left(s"$option does not take a value")
      case _ => Left(s"unknown option: $option")

  private def finalize(acc: Parsed): Either[String, CliAction] =
    (acc.url, acc.torrent) match
      case (Some(_), Some(_)) =>
        Left("use either --url or --magnet, not both")
      case (None, None) =>
        Left("missing required --url or --magnet")
      case (Some(rawUrl), None) =>
        val torrentOnly =
          acc.bridgeCommand.map(_ => "--bridge-cmd").toList ++
            Option.when(acc.bridgeTimeoutSet)("--bridge-timeout").toList ++
            acc.bundledOptions
        torrentOnly.headOption match
          case Some(option) => Left(s"$option requires --magnet")
          case None =>
            validateSource(rawUrl).map(uri =>
              runConfig(acc, InputSource.Direct(uri))
            )
      case (None, Some(torrent)) =>
        validateTorrent(torrent).flatMap(_ => bridgeConfig(acc)).map(bridge =>
          runConfig(acc, InputSource.Torrent(torrent, bridge))
        )

  private def bridgeConfig(acc: Parsed): Either[String, BridgeConfig] =
    acc.bridgeCommand match
      case Some(command) if command.trim.isEmpty =>
        Left("--bridge-cmd must not be empty")
      case Some(command) =>
        acc.bundledOptions.headOption match
          case Some(option) =>
            Left(s"$option only applies to the bundled bridge; drop --bridge-cmd to use it")
          case None => Right(BridgeConfig(command, acc.bridgeTimeout))
      case None =>
        val script = acc.bridgeScript.getOrElse(BundledBridge.DefaultScript)
        Right(
          BridgeConfig(
            command = BundledBridge.command(script, acc.cache, acc.fileIndex),
            startupTimeout = acc.bridgeTimeout,
            bundledScript = Some(script)
          )
        )

  private def runConfig(acc: Parsed, input: InputSource): CliAction =
    CliAction.Run(
      AppConfig(
        input = input,
        mode = acc.mode,
        port = acc.port,
        openPlayer = acc.openPlayer,
        remuxFormat = acc.remuxFormat,
        iinaCliPath = acc.iinaCliPath
      )
    )

  private def validateSource(rawUrl: String): Either[String, Uri] =
    Uri.fromString(rawUrl).left.map(_.message).flatMap { uri =>
      val httpScheme = uri.scheme.exists(s =>
        s == Uri.Scheme.http || s == Uri.Scheme.https
      )
      if !httpScheme then Left("URL must use http or https")
      else if uri.host.isEmpty then Left("URL must include a host")
      else Right(uri)
    }

  private def validateTorrent(value: String): Either[String, Unit] =
    if value.startsWith("magnet:?") then Right(())
    else if isTorrentFileName(value) then Right(())
    else
      Left(
        "invalid torrent (expected a magnet:?... URI, a .torrent file, or a .torrent URL)"
      )

  private def parseMode(value: String): Either[String, RunMode] =
    value.toLowerCase match
      case "proxy" => Right(RunMode.Proxy)
      case "remux" => Right(RunMode.Remux)
      case other   => Left(s"invalid mode '$other' (expected proxy or remux)")

  private def parsePort(value: String): Either[String, Int] =
    value.toIntOption match
      case Some(port) if port >= 0 && port <= 65535 => Right(port)
      case _ => Left(s"invalid port '$value' (expected 0-65535)")

  private def parseBridgeTimeout(value: String): Either[String, FiniteDuration] =
    value.toLongOption match
      case Some(seconds) if seconds > 0 && seconds <= 86400 =>
        Right(seconds.seconds)
      case _ =>
        Left(s"invalid bridge timeout '$value' (expected 1-86400 seconds)")

  private def parseCacheSize(value: String): Either[String, Int] =
    value.toIntOption match
      case Some(mb) if mb >= 1 && mb <= TorrentCache.MaxSizeMb => Right(mb)
      case _ =>
        Left(s"invalid cache size '$value' (expected 1-${TorrentCache.MaxSizeMb} MB)")

  private def parseFileIndex(value: String): Either[String, Int] =
    value.toIntOption match
      case Some(index) if index >= 0 => Right(index)
      case _ =>
        Left(s"invalid file index '$value' (expected a non-negative integer)")

  private def parseRemuxFormat(value: String): Either[String, RemuxFormat] =
    value.toLowerCase match
      case "mkv" | "matroska" => Right(RemuxFormat.Matroska)
      case "mp4" | "fmp4"     => Right(RemuxFormat.Mp4)
      case other =>
        Left(s"invalid remux format '$other' (expected mkv or mp4)")

  private def parsePath(value: String): Either[String, Path] =
    try Right(Path.of(value))
    catch
      case _: InvalidPathException => Left(s"invalid path '$value'")
