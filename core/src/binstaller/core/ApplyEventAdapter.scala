package binstaller.core

import java.time.Duration

private[core] final case class RecordedToolSkip(
    line: String,
    transition: VersionTransition
)

private[core] object ApplyEventAdapter:

  def alreadyInstalledReason(tool: ResolvedTool): String =
    s"already installed (${ResolvedVersion.render(tool.version)}, checksum unchanged)"

  def recordSkippedTool(
      tool: ResolvedTool,
      rawReason: String,
      fileSystem: InstalledMetadataPort,
      redactions: SensitiveValueRedactions,
      stateFilePath: Option[String],
      eventContext: InstallerEventContext
  ): RecordedToolSkip =
    val reason = RenderSafety.display(rawReason, redactions)
    eventContext.emit(InstallerEvent.ToolSkipped(tool.name, reason, stateFilePath, _))
    val line       = RenderSafety.display(s"skipped ${tool.name}: $reason", redactions)
    val transition = VersionTransition.skipped(tool, fileSystem, redactions)
    RecordedToolSkip(line, transition)

  def verboseLines(
      tool: ResolvedTool,
      verboseOutput: VerboseOutput,
      redactions: SensitiveValueRedactions
  ): Vector[String] = verboseOutput match
    case VerboseOutput.Disabled => Vector.empty
    case VerboseOutput.Enabled  =>
      val downloadLine   = s"verbose ${tool.name}: download ${tool.download.url}"
      val extractionLine = tool.download.archive match
        case Some(archive) => Some(
            s"verbose ${tool.name}: extract ${archive.original.archiveType.value} ${tool.download.filename}"
          )
        case None => None
      RenderSafety.displayLines(Vector(downloadLine) ++ extractionLine.toVector, redactions)

  def terminalResult(
      result: Either[ToolInstallError, TerminalToolResult.Completed],
      redactions: SensitiveValueRedactions
  ): TerminalToolResult = result.fold(
    error =>
      TerminalToolResult.Failed(
        error.toolName,
        ToolInstallError.render(error, redactions)
      ),
    identity
  )

  def toolResultEvent(
      result: TerminalToolResult,
      redactions: SensitiveValueRedactions
  )(elapsedTime: Duration): InstallerEvent = result match
    case TerminalToolResult.Completed(toolName, installDir, _) => InstallerEvent.ToolResult(
        toolName,
        ToolResultStatus.Completed,
        Some(RenderSafety.display(installDir, redactions)),
        None,
        elapsedTime
      )
    case TerminalToolResult.Failed(toolName, message) => InstallerEvent.ToolResult(
        toolName,
        ToolResultStatus.Failed,
        None,
        Some(rootCauseSummary(message)),
        elapsedTime
      )

  def transitionForOutcome(
      tool: ResolvedTool,
      previousVersion: Option[String],
      outcome: Either[ToolInstallError, TerminalToolResult.Completed],
      redactions: SensitiveValueRedactions
  ): VersionTransition =
    val targetVersion = VersionTransition.targetVersion(tool, redactions)
    outcome match
      case Right(_) => VersionTransition.forCompleted(tool.name, previousVersion, targetVersion)
      case Left(_)  => VersionTransition(
          tool.name,
          previousVersion,
          targetVersion,
          VersionTransitionOutcome.Failed
        )

  def downloadProgressObserver(
      tool: ResolvedTool,
      eventContext: InstallerEventContext,
      redactions: SensitiveValueRedactions
  ): BinaryDownloadProgressObserver =
    if eventContext.observer eq InstallerEventObserver.none then BinaryDownloadProgressObserver.none
    else
      val version = Some(VersionTransition.targetVersion(tool, redactions))
      new BinaryDownloadProgressObserver:
        @volatile private var cachedUrl: Option[(String, String)] = None

        private def safeUrl(rawUrl: String): String = cachedUrl match
          case Some((lastRaw, lastSafe)) if lastRaw == rawUrl => lastSafe
          case _                                              =>
            val redacted = RenderSafety.display(rawUrl, redactions)
            cachedUrl = Some(rawUrl -> redacted)
            redacted

        def onProgress(progress: BinaryDownloadProgress): Unit =
          val (url, downloadedBytes, totalBytes, status) = progressSnapshot(progress)
          eventContext.emit(elapsedTime =>
            InstallerEvent.DownloadProgress(
              tool.name,
              safeUrl(url),
              downloadedBytes,
              totalBytes,
              status,
              elapsedTime,
              version
            )
          )

  /** The one thing that actually differs between the three download progress stages. */
  private def progressSnapshot(
      progress: BinaryDownloadProgress
  ): (String, Long, Option[Long], DownloadProgressStatus) = progress match
    case BinaryDownloadProgress.Started(url, totalBytes) =>
      (url, 0L, totalBytes, DownloadProgressStatus.Started)
    case BinaryDownloadProgress.Advanced(url, downloadedBytes, totalBytes) =>
      (url, downloadedBytes, totalBytes, DownloadProgressStatus.Advanced)
    case BinaryDownloadProgress.Finished(url, downloadedBytes, totalBytes) =>
      (url, downloadedBytes, totalBytes, DownloadProgressStatus.Finished)

  private def rootCauseSummary(message: String): String =
    message.linesIterator.nextOption().getOrElse(message)
