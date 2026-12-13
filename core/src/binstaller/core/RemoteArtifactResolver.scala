package binstaller.core

import binstaller.config.ChecksumDiscoveryKind
import binstaller.config.ChecksumDiscoverySpec
import binstaller.config.ChecksumSpec
import binstaller.config.Diagnostics
import binstaller.config.ValidationError

import scala.collection.mutable
import scala.util.control.NonFatal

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
          case Right(response) => ResolvedValue.valid(
              response.copy(text = PlanTemplates.trimHttpWhitespace(response.text))
            )
          case Left(error) => ResolvedValue.invalid(
              HttpTextResponse(
                "",
                error.provenance.getOrElse(UrlProvenance.direct(resolvedUrl.value))
              ),
              path,
              s"http-text resolver failed: ${error.message}${UrlProvenance.redirectSuffix(error.provenance)}"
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
                s"checksum discovery failed: ${error.message}${UrlProvenance.redirectSuffix(error.provenance)}"
              )

  private def fetchText(url: String): Either[HttpTextError, HttpTextResponse] =
    textCache.getOrElseUpdate(
      url,
      normalizeTextResponse(
        url,
        try httpTextClient.getTextWithProvenance(url)
        catch case NonFatal(error) => Left(HttpTextError(url, Diagnostics.describe(error)))
      )
    )

  private def normalizeTextResponse(
      url: String,
      raw: Either[HttpTextError, HttpTextResponse]
  ): Either[HttpTextError, HttpTextResponse] = raw match
    case null        => Left(HttpTextError(url, "HTTP text client returned null"))
    case Right(null) => Left(HttpTextError(url, "HTTP text client returned null response"))
    case Left(null)  => Left(HttpTextError(url, "HTTP text client returned null error"))
    case other       => other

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
