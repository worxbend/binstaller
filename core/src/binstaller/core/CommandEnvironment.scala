package binstaller.core

import java.nio.file.Files
import java.nio.file.Path

private[binstaller] object CommandEnvironment:
  val trustedSystemPath: String = "/usr/bin:/bin:/usr/sbin:/sbin"

  def baselineFor(env: Map[String, String]): Map[String, String] =
    val path =
      if env == null then "/usr/bin:/bin"
      else env.get("PATH").filter(p => p != null && p.trim.nonEmpty).getOrElse("/usr/bin:/bin")
    Map("PATH" -> path)

  val baseline: Map[String, String] = baselineFor(sys.env)

  val sudoBaseline: Map[String, String] = Map("PATH" -> trustedSystemPath)

private[binstaller] object TrustedExecutables:
  val trustedSudoPaths: Vector[String] = Vector("/usr/bin/sudo", "/bin/sudo", "/usr/local/bin/sudo")

  def resolve(candidates: Vector[String], fallback: String): String = candidates
    .find: candidate =>
      val path = Path.of(candidate)
      Files.isRegularFile(path) && Files.isExecutable(path)
    .getOrElse(fallback)

  def resolveSudo(candidates: Vector[String] = trustedSudoPaths): String =
    resolve(candidates, "sudo")
