package binstaller.core

import binstaller.config.ValidationError

import java.util.regex.Matcher
import scala.collection.mutable
import scala.util.matching.Regex

private[core] object TemplateInterpolator:
  private val Variable: Regex = "\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}".r
  // Anything that still opens a placeholder once every known variable is substituted.
  private val LeftoverPlaceholder: Regex = "\\$\\{[^}]*\\}?".r

  def interpolate(
      value: String,
      path: String,
      vars: Map[String, String]
  ): ResolvedValue[String] =
    // Only ${name} placeholders are recognized. Shell forms such as $(...) remain literal data.
    if value.indexOf("${") < 0 then ResolvedValue.valid(value)
    else interpolateWithPlaceholders(value, path, vars)

  private def interpolateWithPlaceholders(
      value: String,
      path: String,
      vars: Map[String, String]
  ): ResolvedValue[String] =
    val matcher                                  = Variable.pattern.matcher(value)
    var renderedBuilder: java.lang.StringBuilder = null
    var seenMissing: mutable.HashSet[String]     = null
    var missingErrors: mutable.Builder[ValidationError, Vector[ValidationError]] = null
    while matcher.find() do
      val name = matcher.group(1)
      vars.get(name) match
        case Some(replacement) =>
          if renderedBuilder == null then
            renderedBuilder = new java.lang.StringBuilder(value.length)
          val _ = matcher.appendReplacement(renderedBuilder, Matcher.quoteReplacement(replacement))
        case None =>
          if seenMissing == null then
            seenMissing = mutable.HashSet.empty[String]
            missingErrors = Vector.newBuilder[ValidationError]
          if seenMissing.add(name) then
            val _ = missingErrors += ValidationError(path, s"unresolved variable '$name'")
    val rendered =
      if renderedBuilder == null then value
      else
        val _ = matcher.appendTail(renderedBuilder)
        renderedBuilder.toString
    val errors =
      if missingErrors != null then missingErrors.result()
      else if rendered.indexOf("${") >= 0 then leftoverErrors(rendered, path)
      else Vector.empty
    ResolvedValue(rendered, errors)

  // Checked only when every referenced name resolved: an unresolved name stays in the output and
  // is already reported. What remains is a name the pattern cannot match, such as `${linux-arch}`,
  // or a variable whose own value was a template. Either would reach the filesystem verbatim.
  private def leftoverErrors(rendered: String, path: String): Vector[ValidationError] =
    LeftoverPlaceholder.findFirstIn(rendered).toVector.map: placeholder =>
      ValidationError(
        path,
        s"placeholder '$placeholder' was not resolved: variable names use letters, digits and " +
          "'_', and a spec.vars entry cannot reference another entry that is itself a template"
      )

private[core] final case class TemplateContext(
    vars: Map[String, String],
    version: ResolvedVersion
):

  def withVar(name: String, value: String): TemplateContext = copy(vars = vars + (name -> value))

  def resolve(
      raw: String,
      path: String,
      validate: (String, String) => Vector[ValidationError]
  ): ResolvedValue[String] = PlanTemplates.resolve(raw, path, vars, version, validate)

  def resolve(raw: String, path: String): ResolvedValue[String] =
    PlanTemplates.resolve(raw, path, vars, version)

private[core] object PlanTemplates:

  /**
   * Resolve one templated manifest field.
   *
   * Every templated field goes through the same three steps in the same order, and the order
   * matters: interpolate the raw value, complain if the RAW value referenced `$${version}` while no
   * concrete version exists, and — only when interpolation succeeded cleanly — validate the
   * RESOLVED value as a path or URL so a raw `${...}` placeholder never triggers a spurious
   * secondary error on the same field.
   */
  def resolve(
      raw: String,
      path: String,
      vars: Map[String, String],
      version: ResolvedVersion,
      validate: (String, String) => Vector[ValidationError]
  ): ResolvedValue[String] =
    val interpolated  = TemplateInterpolator.interpolate(raw, path, vars)
    val versionErrors = versionTemplateErrors(raw, path, version)
    val valueErrors   =
      if interpolated.errors.nonEmpty || versionErrors.nonEmpty then Vector.empty
      else validate(interpolated.value, path)
    ResolvedValue(interpolated.value, interpolated.errors ++ versionErrors ++ valueErrors)

  /** Resolve a templated field that carries no path or URL rule of its own. */
  def resolve(
      raw: String,
      path: String,
      vars: Map[String, String],
      version: ResolvedVersion
  ): ResolvedValue[String] = resolve(raw, path, vars, version, (_, _) => Vector.empty)

  def versionTemplateErrors(
      rawTemplate: String,
      path: String,
      version: ResolvedVersion
  ): Vector[ValidationError] = version match
    case ResolvedVersion.Concrete(resolved, _) if resolved.nonEmpty           => Vector.empty
    case ResolvedVersion.Concrete(_, _) | ResolvedVersion.DynamicLatestUrl(_) =>
      if rawTemplate.contains("${version}") then
        Vector(ValidationError(
          path,
          "template references ${version}, but no concrete version is available"
        ))
      else Vector.empty

  def resolvePinnedVersion(
      name: String,
      rawValue: String,
      vars: Map[String, String]
  ): ResolvedValue[String] =
    val path     = s"spec.versions.$name"
    val resolved = TemplateInterpolator.interpolate(rawValue, path, vars)
    val errors   =
      if resolved.errors.nonEmpty then resolved.errors
      else concreteVersionErrors(resolved.value, path, name)
    ResolvedValue(resolved.value, errors)

  def concreteVersionErrors(
      value: String,
      path: String,
      name: String
  ): Vector[ValidationError] =
    if value.isEmpty then
      Vector(ValidationError(path, s"version '$name' did not resolve to a concrete value"))
    // A version is printed in the plan and spliced into paths and URLs. One that carries a line
    // break or an escape sequence, as a hostile version endpoint can return, forges plan lines.
    else if value.exists(Character.isISOControl) then
      Vector(ValidationError(path, s"version '$name' resolved to a value with control characters"))
    else if value.trim.isEmpty then
      Vector(ValidationError(path, s"version '$name' did not resolve to a concrete value"))
    else if value != value.trim then
      Vector(ValidationError(path, s"version '$name' must not have leading or trailing whitespace"))
    else Vector.empty

  private def isHttpWhitespace(ch: Char): Boolean = ch == ' ' || ch == '\t' || ch == '\r' ||
    ch == '\n'

  def trimHttpWhitespace(value: String): String =
    var start = 0
    var end   = value.length
    while start < end && isHttpWhitespace(value.charAt(start)) do start += 1
    while end > start && isHttpWhitespace(value.charAt(end - 1)) do end -= 1
    if start == 0 && end == value.length then value
    else value.substring(start, end)

  def httpsUrlErrors(value: String, path: String): Vector[ValidationError] =
    RuntimeUrl.httpsUri(value) match
      case Right(_)      => Vector.empty
      case Left(message) => Vector(ValidationError(path, message))
