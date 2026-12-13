package binstaller.core

import java.util.ArrayDeque

private[core] object CommandFailureDetails:

  private val maxRenderedLines = 40
  private val defaultContext   = "command"
  private val nullPlaceholder  = "<null>"

  def render(error: CommandExecutionError): String =
    if error == null then render(defaultContext, null, null, None, CommandOutput.empty)
    else render(defaultContext, error.spec, error.message, error.exitCode, error.output)

  def render(
      context: String,
      spec: CommandSpec,
      message: String,
      exitCode: Option[Int],
      output: CommandOutput
  ): String =
    val safeContext = if context == null then defaultContext else context
    val safeInput   = CommandInput.forSpec(spec)
    val command     = renderArgv(if spec == null then null else spec.argv, safeInput)
    val cwd         =
      if spec == null || spec.cwd == null then nullPlaceholder
      else safeInput.redact(spec.cwd.toString)
    val env          = if spec == null then null else spec.env
    val safeExitCode = if exitCode == null then None else exitCode
    val safeMessage  = Option(safeInput.redact(message)).getOrElse("")
    val safeOutput   = if output == null then CommandOutput.empty else output
    val details      = Vector(s"  command: $command") ++
      Vector(s"  cwd: $cwd") ++
      renderEnv(env, safeInput) ++
      safeExitCode.map(code => s"  exit code: $code").toVector ++
      renderOutputTail("stdout", safeInput.redact(safeOutput.stdout)) ++
      renderOutputTail("stderr", safeInput.redact(safeOutput.stderr))
    (s"$safeContext: $command: $safeMessage" +: details).mkString("\n")

  private def renderArgv(argv: Vector[String], input: CommandInput): String =
    if argv == null then nullPlaceholder
    else
      argv
        .map(arg =>
          if arg == null then nullPlaceholder else ShellRendering.quote(input.redact(arg))
        )
        .mkString(" ")

  private def renderEnv(env: Map[String, String], input: CommandInput): Vector[String] =
    if env == null || env.isEmpty then Vector("  env: <empty>")
    else
      val rendered = RenderSafety.formatSortedEntries(env): (name, value) =>
        val safeName =
          if name == null then nullPlaceholder else RenderSafety.terminalLine(input.redact(name))
        s"$safeName=${RenderSafety.envValue(name, input.redact(value))}"
      Vector(s"  env: $rendered")

  private def renderOutputTail(label: String, text: String): Vector[String] =
    if text == null || text.isEmpty then Vector.empty
    else
      val (tail, totalNonBlank) = collectNonBlankTail(text)
      if totalNonBlank == 0 then Vector.empty
      else formatOutputTail(label, tail, totalNonBlank)

  private def collectNonBlankTail(text: String): (ArrayDeque[String], Int) =
    val tail          = ArrayDeque[String](maxRenderedLines)
    var totalNonBlank = 0
    text.linesIterator.foreach: line =>
      if !line.isBlank then
        totalNonBlank += 1
        if tail.size() == maxRenderedLines then
          val _ = tail.pollFirst()
        tail.addLast(line)
    (tail, totalNonBlank)

  private def formatOutputTail(
      label: String,
      tail: ArrayDeque[String],
      totalNonBlank: Int
  ): Vector[String] =
    val builder = Vector.newBuilder[String]
    if totalNonBlank > maxRenderedLines then
      val _ = builder +=
        s"  $label: ... omitted ${totalNonBlank - maxRenderedLines} earlier line(s)"
    val iter = tail.iterator()
    while iter.hasNext do
      val _ = builder += s"  $label: ${RenderSafety.display(iter.next())}"
    builder.result()
