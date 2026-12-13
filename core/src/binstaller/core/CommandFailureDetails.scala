package binstaller.core

private[core] object CommandFailureDetails:

  private val maxRenderedLines = 40

  def render(error: CommandExecutionError): String =
    if error == null then render("command", null, null, None, CommandOutput.empty)
    else render("command", error.spec, error.message, error.exitCode, error.output)

  def render(
      context: String,
      spec: CommandSpec,
      message: String,
      exitCode: Option[Int],
      output: CommandOutput
  ): String =
    val safeContext = if context == null then "command" else context
    val safeInput   = if spec == null || spec.input == null then CommandInput.Empty else spec.input
    val command     = renderArgv(if spec == null then null else spec.argv, safeInput)
    val cwd         =
      if spec == null || spec.cwd == null then "<null>"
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
    if argv == null then "<null>"
    else
      argv
        .map(arg => if arg == null then "<null>" else ShellRendering.quote(input.redact(arg)))
        .mkString(" ")

  private def renderEnv(env: Map[String, String], input: CommandInput): Vector[String] =
    if env == null || env.isEmpty then Vector("  env: <empty>")
    else
      val rendered = env.toVector
        .sortBy((name, _) => Option(name).getOrElse(""))
        .map: (name, value) =>
          val safeName =
            if name == null then "<null>" else RenderSafety.terminalLine(input.redact(name))
          s"$safeName=${RenderSafety.envValue(name, input.redact(value))}"
        .mkString(", ")
      Vector(s"  env: $rendered")

  private def renderOutputTail(label: String, text: String): Vector[String] =
    if text == null || text.isEmpty then Vector.empty
    else
      val lines   = text.linesIterator.toVector.filterNot(_.isBlank)
      val omitted =
        if lines.length > maxRenderedLines then
          Vector(s"  $label: ... omitted ${lines.length - maxRenderedLines} earlier line(s)")
        else Vector.empty
      omitted ++
        lines.takeRight(maxRenderedLines).map(line => s"  $label: ${RenderSafety.display(line)}")
