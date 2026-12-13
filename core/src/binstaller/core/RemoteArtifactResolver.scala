package binstaller.core

import binstaller.config.ChecksumAlgorithm
import binstaller.config.ChecksumDiscoveryKind
import binstaller.config.ChecksumDiscoverySpec
import binstaller.config.ValidationError

import scala.collection.mutable

private[core] final class RemoteArtifactResolver(httpTextClient: HttpTextClient):

  private final case class DiscoveryTarget(
      url: String,
      file: String,
      sourcePath: String,
      algorithm: ChecksumAlgorithm,
      kind: ChecksumDiscoveryKind
  )

  // Per-resolution HTTP response and parsed checksum-index caches: multiple tools sharing one
  // SHA256SUMS or version URL fetch and index it once per plan resolution.
  private val textCache = mutable.HashMap.empty[String, Either[HttpTextError, HttpTextResponse]]
  private val checksumIndexCache = mutable.HashMap.empty[String, Sha256SumChecksumFile.Index]

  // Cap rendered paths so a large or hostile checksum file cannot produce megabyte-long errors.
  private val maxAmbiguousPaths = 5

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
      else fetchVersionText(resolvedUrl.value, path)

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
      algorithm: ChecksumAlgorithm,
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
    resolveDiscoveryFile(discovery.file, sourcePath, template, resolvedFilename) match
      case None =>
        // download.filename already reported its own error; still surface discovery.url mistakes
        // without issuing a live HTTP request or a spurious missing-checksum diagnostic.
        ResolvedValue(None, url.errors)
      case Some(file) =>
        val requestErrors = url.errors ++ file.errors
        if requestErrors.nonEmpty then ResolvedValue(None, requestErrors)
        else
          val target = DiscoveryTarget(url.value, file.value, sourcePath, algorithm, discovery.kind)
          fetchChecksumFile(target)

  private def fetchVersionText(url: String, path: String): ResolvedValue[HttpTextResponse] =
    fetchText(url) match
      case Right(response) =>
        ResolvedValue.valid(response.copy(text = PlanTemplates.trimHttpWhitespace(response.text)))
      case Left(error) => ResolvedValue.invalid(
          HttpTextResponse("", error.provenance.getOrElse(UrlProvenance.direct(url))),
          path,
          s"http-text resolver failed: ${error.message}${UrlProvenance.redirectSuffix(error.provenance)}"
        )

  private def resolveDiscoveryFile(
      rawFile: Option[String],
      sourcePath: String,
      template: TemplateContext,
      resolvedFilename: ResolvedValue[String]
  ): Option[ResolvedValue[String]] = rawFile match
    case None if resolvedFilename.errors.nonEmpty => None
    case Some(value)                              => Some(
        template.resolve(value, s"$sourcePath.file", nonEmptyDiscoveryFile)
      )
    case None => Some(
        ResolvedValue(
          resolvedFilename.value,
          nonEmptyDiscoveryFile(resolvedFilename.value, s"$sourcePath.file")
        )
      )

  private def fetchChecksumFile(target: DiscoveryTarget): ResolvedValue[Option[ResolvedChecksum]] =
    fetchText(target.url) match
      case Right(response) => parseChecksumFile(target, response)
      case Left(error)     => ResolvedValue.invalid(
          None,
          s"${target.sourcePath}.url",
          s"checksum discovery failed: ${error.message}${UrlProvenance.redirectSuffix(error.provenance)}"
        )

  private def fetchText(url: String): Either[HttpTextError, HttpTextResponse] =
    textCache.getOrElseUpdate(
      url,
      normalizeTextResponse(
        url,
        PortBoundary.invoke("HTTP text client", "response", HttpTextError(url, _))(
          httpTextClient.getTextWithProvenance(url)
        )
      )
    )

  private def normalizeTextResponse(
      url: String,
      raw: Either[HttpTextError, HttpTextResponse]
  ): Either[HttpTextError, HttpTextResponse] = raw match
    case Left(error) => Left(HttpTextError(
        url = if error.url == null then url else error.url,
        message =
          if error.message == null then "HTTP text client returned null error message"
          else error.message,
        provenance = PortBoundary.normalizeOptionalProvenance(error.provenance)
      ))
    case Right(response) =>
      if response.text == null then Left(HttpTextError(url, "HTTP text client returned null text"))
      else if response.provenance == null then
        Left(HttpTextError(url, "HTTP text client returned null provenance"))
      else if !PortBoundary.isValidProvenance(response.provenance) then
        Left(HttpTextError(url, "HTTP text client returned invalid provenance"))
      else Right(response)

  private def nonEmptyDiscoveryFile(value: String, path: String): Vector[ValidationError] =
    if value.trim.nonEmpty then Vector.empty
    else Vector(ValidationError(path, "checksum discovery file must not be empty"))

  private def parseChecksumFile(
      target: DiscoveryTarget,
      response: HttpTextResponse
  ): ResolvedValue[Option[ResolvedChecksum]] = target.kind match
    case ChecksumDiscoveryKind.Sha256Sum =>
      val parsedIndex = checksumIndexCache.getOrElseUpdate(
        target.url,
        Sha256SumChecksumFile.index(response.text)
      )
      lookupChecksumResult(target, response.provenance, parsedIndex.find(target.file))

  private def lookupChecksumResult(
      target: DiscoveryTarget,
      provenance: UrlProvenance,
      lookup: Sha256SumChecksumFile.Lookup
  ): ResolvedValue[Option[ResolvedChecksum]] = lookup match
    case Sha256SumChecksumFile.Lookup.Found(value) => ResolvedValue.valid(Some(ResolvedChecksum(
        target.algorithm,
        value,
        ResolvedChecksumSource.Discovered(provenance.initialUrl, target.file, provenance)
      )))
    case Sha256SumChecksumFile.Lookup.NotFound => ResolvedValue.invalid(
        None,
        target.sourcePath,
        s"checksum discovery missing sha256sum entry for '${target.file}'"
      )
    case Sha256SumChecksumFile.Lookup.Conflicting(path) => ResolvedValue.invalid(
        None,
        target.sourcePath,
        s"checksum discovery found conflicting sha256sum digests for '$path'"
      )
    case Sha256SumChecksumFile.Lookup.Ambiguous(paths) =>
      val shown   = paths.take(maxAmbiguousPaths).mkString(", ")
      val extra   = paths.size - maxAmbiguousPaths
      val summary = if extra > 0 then s"$shown, and $extra more" else shown
      ResolvedValue.invalid(
        None,
        target.sourcePath,
        s"checksum discovery found multiple sha256sum entries matching '${target.file}' " +
          s"($summary); set checksum.discover.file to the exact path"
      )
