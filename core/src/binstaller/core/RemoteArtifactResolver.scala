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

  // Cap rendered paths so a large or hostile checksum file cannot produce megabyte-long errors.
  private val maxAmbiguousPaths = 5

  def resolveDiscoveredChecksum(
      checksum: ChecksumSpec,
      discovery: ChecksumDiscoverySpec,
      downloadPath: String,
      template: TemplateContext,
      resolvedFilename: ResolvedValue[String]
  ): ResolvedValue[Option[ResolvedChecksum]] =
    val sourcePath = s"$downloadPath.checksum.discover"
    val url        = template.resolve(
      discovery.url,
      s"$sourcePath.url",
      PlanTemplates.httpsUrlErrors
    )
    discovery.file match
      case None if resolvedFilename.errors.nonEmpty =>
        // download.filename already reported its own error; still surface discovery.url mistakes
        // without issuing a live HTTP request or a spurious missing-checksum diagnostic.
        ResolvedValue(None, url.errors)
      case maybeRawFile =>
        val file = maybeRawFile match
          case Some(rawFile) => template.resolve(
              rawFile,
              s"$sourcePath.file",
              nonEmptyDiscoveryFile
            )
          case None => ResolvedValue(
              resolvedFilename.value,
              nonEmptyDiscoveryFile(resolvedFilename.value, s"$sourcePath.file")
            )
        val requestErrors = url.errors ++ file.errors

        if requestErrors.nonEmpty then ResolvedValue(None, requestErrors)
        else
          fetchText(url.value) match
            case Right(response) =>
              parseChecksumFile(url.value, response, checksum, discovery, file.value, sourcePath)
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
      requestedUrl: String,
      response: HttpTextResponse,
      checksum: ChecksumSpec,
      discovery: ChecksumDiscoverySpec,
      file: String,
      sourcePath: String
  ): ResolvedValue[Option[ResolvedChecksum]] = discovery.kind match
    case ChecksumDiscoveryKind.Sha256Sum =>
      val parsedIndex = checksumIndexCache.getOrElseUpdate(
        requestedUrl,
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
        case Sha256SumChecksumFile.Lookup.Conflicting(path) => ResolvedValue.invalid(
            None,
            sourcePath,
            s"checksum discovery found conflicting sha256sum digests for '$path'"
          )
        case Sha256SumChecksumFile.Lookup.Ambiguous(paths) =>
          val shown   = paths.take(maxAmbiguousPaths).mkString(", ")
          val extra   = paths.size - maxAmbiguousPaths
          val summary = if extra > 0 then s"$shown, and $extra more" else shown
          ResolvedValue.invalid(
            None,
            sourcePath,
            s"checksum discovery found multiple sha256sum entries matching '$file' " +
              s"($summary); set checksum.discover.file to the exact path"
          )
