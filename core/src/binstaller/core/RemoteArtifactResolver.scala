package binstaller.core

import binstaller.config.ChecksumDiscoveryKind
import binstaller.config.ChecksumDiscoverySpec
import binstaller.config.ChecksumSpec
import binstaller.config.ValidationError

import scala.collection.mutable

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
      if TemplateInterpolator.variableNames(rawTemplate).contains("version") then
        Vector(ValidationError(
          path,
          "template references ${version}, but no concrete version is available"
        ))
      else Vector.empty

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
    else Vector.empty

  def httpsUrlErrors(value: String, path: String): Vector[ValidationError] =
    RuntimeUrl.httpsUri(value) match
      case Right(_)      => Vector.empty
      case Left(message) => Vector(ValidationError(path, message))

private[core] final class RemoteArtifactResolver(httpTextClient: HttpTextClient):
  // Per-resolution HTTP response and parsed checksum-index caches: multiple tools sharing one
  // SHA256SUMS or version URL fetch and index it once per plan resolution.
  private val textCache = mutable.HashMap.empty[String, Either[HttpTextError, HttpTextResponse]]
  private val checksumIndexCache = mutable.HashMap.empty[String, Sha256SumChecksumFile.Index]

  def resolveHttpTextVersion(
      name: String,
      url: String,
      vars: Map[String, String]
  ): ResolvedValue[ResolvedVersion] =
    val path        = s"spec.versions.$name.resolver.url"
    val resolvedUrl = TemplateInterpolator.interpolate(url, path, vars)
    // The https rule only applies to a cleanly interpolated URL; validating the raw template
    // would report a second, spurious error for the same field.
    val urlErrors =
      if resolvedUrl.errors.nonEmpty then Vector.empty
      else PlanTemplates.httpsUrlErrors(resolvedUrl.value, path)
    val fetched =
      if resolvedUrl.errors.nonEmpty || urlErrors.nonEmpty then
        ResolvedValue.valid(HttpTextResponse("", UrlProvenance.direct(resolvedUrl.value)))
      else
        fetchText(resolvedUrl.value) match
          case Right(response) => ResolvedValue.valid(response.copy(text = response.text.trim))
          case Left(error)     => ResolvedValue.invalid(
              HttpTextResponse(
                "",
                error.provenance.getOrElse(UrlProvenance.direct(resolvedUrl.value))
              ),
              path,
              s"http-text resolver failed: ${error.message}"
            )

    val requestErrors = resolvedUrl.errors ++ urlErrors ++ fetched.errors
    // An empty answer is its own error only when the request worked; after a failed request it
    // would restate that failure.
    val valueErrors =
      if requestErrors.nonEmpty then Vector.empty
      else PlanTemplates.concreteVersionErrors(fetched.value.text, path, name)

    ResolvedValue(
      ResolvedVersion.Concrete(fetched.value.text, Some(fetched.value.provenance)),
      requestErrors ++ valueErrors
    )

  def resolveDiscoveredChecksum(
      checksum: ChecksumSpec,
      discovery: ChecksumDiscoverySpec,
      downloadPath: String,
      template: TemplateContext,
      resolvedFilename: String
  ): ResolvedValue[Option[ResolvedChecksum]] =
    val sourcePath = s"$downloadPath.checksum.discover"
    val url        = template.resolve(
      discovery.url,
      s"$sourcePath.url",
      PlanTemplates.httpsUrlErrors
    )
    val file = discovery.file match
      case Some(rawFile) => template.resolve(
          rawFile,
          s"$sourcePath.file",
          nonEmptyDiscoveryFile
        )
      case None => ResolvedValue(
          resolvedFilename,
          nonEmptyDiscoveryFile(resolvedFilename, s"$sourcePath.file")
        )
    val requestErrors = url.errors ++ file.errors

    if requestErrors.nonEmpty then ResolvedValue(None, requestErrors)
    else
      fetchText(url.value) match
        case Right(response) =>
          parseChecksumFile(response, checksum, discovery, file.value, sourcePath)
        case Left(error) => ResolvedValue.invalid(
            None,
            s"$sourcePath.url",
            s"checksum discovery failed: ${error.message}"
          )

  private def fetchText(url: String): Either[HttpTextError, HttpTextResponse] =
    textCache.getOrElseUpdate(url, httpTextClient.getTextWithProvenance(url))

  private def nonEmptyDiscoveryFile(value: String, path: String): Vector[ValidationError] =
    if value.trim.nonEmpty then Vector.empty
    else Vector(ValidationError(path, "checksum discovery file must not be empty"))

  private def parseChecksumFile(
      response: HttpTextResponse,
      checksum: ChecksumSpec,
      discovery: ChecksumDiscoverySpec,
      file: String,
      sourcePath: String
  ): ResolvedValue[Option[ResolvedChecksum]] = discovery.kind match
    case ChecksumDiscoveryKind.Sha256Sum =>
      val parsedIndex = checksumIndexCache.getOrElseUpdate(
        response.provenance.initialUrl,
        Sha256SumChecksumFile.index(response.text)
      )
      parsedIndex.find(file) match
        case Sha256SumChecksumFile.Lookup.Found(value) => ResolvedValue.valid(Some(ResolvedChecksum(
            checksum.algorithm,
            value,
            ResolvedChecksumSource.Discovered(
              response.provenance.initialUrl,
              file,
              response.provenance
            )
          )))
        case Sha256SumChecksumFile.Lookup.NotFound => ResolvedValue.invalid(
            None,
            sourcePath,
            s"checksum discovery missing sha256sum entry for '$file'"
          )
        case Sha256SumChecksumFile.Lookup.Ambiguous(paths) => ResolvedValue.invalid(
            None,
            sourcePath,
            s"checksum discovery found multiple sha256sum entries matching '$file' " +
              s"(${paths.mkString(", ")}); set checksum.discover.file to the exact path"
          )
