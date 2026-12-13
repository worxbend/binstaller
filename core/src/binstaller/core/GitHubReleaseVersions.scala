package binstaller.core

import binstaller.config.Diagnostics
import binstaller.config.ToolName

import java.net.URI
import ox.flow.Flow
import scala.util.Failure
import scala.util.Success
import scala.util.Try

/** GitHub release metadata used to annotate `versions` output. */
private[core] object GitHubReleaseVersions:

  // Small bound: these are rate-limited GitHub API calls, not bulk transfers.
  private val maxParallelism = 4

  /** One status per plan tool; tools without a checkable GitHub release are Unknown. */
  def versionStatusByTool(
      plan: ResolvedPlan,
      httpTextClient: HttpTextClient
  ): Map[ToolName, NewerVersionStatus] =
    val releaseCandidates = candidates(plan)
    val candidatesByTool = releaseCandidates.map(candidate => candidate.toolName -> candidate).toMap
    val latestTags       = latestTagsByRepo(releaseCandidates, httpTextClient)
    plan.tools.map: tool =>
      val status = candidatesByTool.get(tool.name) match
        case Some(candidate) => latestStatus(candidate, latestTags.getOrElse(candidate.repo, None))
        case None            => NewerVersionStatus.Unknown
      tool.name -> status
    .toMap

  // One fetch per repo, not per tool: several tools can pin releases from the same repository.
  private def latestTagsByRepo(
      candidates: Vector[GitHubReleaseCandidate],
      httpTextClient: HttpTextClient
  ): Map[GitHubRepo, Option[String]] =
    val repos = candidates.map(_.repo).distinct
    if repos.isEmpty then Map.empty
    else
      Flow
        .fromIterable(repos)
        .mapPar(maxParallelism)(repo => repo -> latestTag(repo, httpTextClient).toOption)
        .runToList()
        .toMap

  private def candidates(
      plan: ResolvedPlan
  ): Vector[GitHubReleaseCandidate] = plan.tools.flatMap: tool =>
    for
      current <- concreteVersion(tool.version)
      repo    <- GitHubRepo.fromReleaseDownloadUrl(tool.download.url)
    yield GitHubReleaseCandidate(tool.name, repo, current)

  private def concreteVersion(version: ResolvedVersion): Option[String] = version match
    case ResolvedVersion.Concrete(value, _) if value.nonEmpty => Some(value)
    case ResolvedVersion.Concrete(_, _)                       => None
    case ResolvedVersion.DynamicLatestUrl(_)                  => None

  // A failed latest-release fetch (rate limit, network, malformed JSON) or an unorderable version
  // pair yields Unknown so callers can distinguish "could not check" from a genuine "up to date".
  private def latestStatus(
      candidate: GitHubReleaseCandidate,
      latestTag: Option[String]
  ): NewerVersionStatus = latestTag match
    case None      => NewerVersionStatus.Unknown
    case Some(tag) => VersionOrdering.compare(tag, candidate.current) match
        case VersionOrder.Greater                   => NewerVersionStatus.Available(tag)
        case VersionOrder.Equal | VersionOrder.Less => NewerVersionStatus.UpToDate
        case VersionOrder.Unknown                   => NewerVersionStatus.Unknown

  private[core] def latestTag(
      repo: GitHubRepo,
      httpTextClient: HttpTextClient
  ): Either[String, String] =
    val apiUrl  = repo.latestReleaseApiUrl
    val fetched = PortBoundary
      .invoke("HTTP text client", "text", HttpTextError(apiUrl, _))(
        httpTextClient.getText(apiUrl)
      )
      .left.map(error =>
        if error.message == null then "HTTP text client returned null error message"
        else error.message
      )
    fetched.flatMap(parseLatestTag)

  private def parseLatestTag(json: String): Either[String, String] =
    Try(PlanTemplates.trimHttpWhitespace(ujson.read(json)("tag_name").str)) match
      case Success(value) if value.isEmpty                        => Left("empty tag_name")
      case Success(value) if value.exists(Character.isISOControl) =>
        Left("tag_name contains control characters")
      case Success(value) => Right(value)
      case Failure(error) => Left(s"invalid GitHub release JSON: ${Diagnostics.describe(error)}")

private[core] final case class GitHubReleaseCandidate(
    toolName: ToolName,
    repo: GitHubRepo,
    current: String
)

private[core] final case class GitHubRepo(owner: String, name: String):
  def latestReleaseApiUrl: String = s"https://api.github.com/repos/$owner/$name/releases/latest"

private[core] object GitHubRepo:

  private val validSegment = "^[A-Za-z0-9._-]+$".r

  def fromReleaseDownloadUrl(url: String): Option[GitHubRepo] = Try(URI.create(url)) match
    case Success(uri) if Option(uri.getHost).exists(_.equalsIgnoreCase("github.com")) =>
      releaseDownloadPathSegments(uri).collect:
        case owner +: repo +: "releases" +: "download" +: _
            if isValidSegment(owner) && isValidSegment(repo) => GitHubRepo(owner, repo)
    case _ => None

  private def isValidSegment(segment: String): Boolean = segment.nonEmpty && segment != "." &&
    segment != ".." && validSegment.matches(segment)

  // Split getRawPath (not getPath) so percent-encoded traversal/query/fragment characters like
  // %2f, %3f, or %23 are never decoded and interpolated into api.github.com URLs.
  private def releaseDownloadPathSegments(uri: URI): Option[Vector[String]] =
    Option(uri.getRawPath).map:
      _.split('/').toVector.filter(_.nonEmpty)

private[core] enum VersionOrder:
  case Greater, Equal, Less, Unknown

private[core] object VersionOrdering:

  def compare(left: String, right: String): VersionOrder = (parse(left), parse(right)) match
    case (Some((leftNumbers, leftPre)), Some((rightNumbers, rightPre))) =>
      compareNumbers(leftNumbers, rightNumbers) match
        case VersionOrder.Equal => comparePrerelease(leftPre, rightPre)
        case order              => order
    case _ => VersionOrder.Unknown

  private def parse(value: String): Option[(Vector[BigInt], Option[Vector[String]])] =
    if value == null || value.isEmpty then None
    else
      val stripped =
        if value.charAt(0) == 'v' || value.charAt(0) == 'V' then value.substring(1)
        else value
      val (withoutBuild, buildValid) = stripped.indexOf('+') match
        case -1  => (stripped, true)
        case idx =>
          (stripped.substring(0, idx), parseIdentifiers(stripped.substring(idx + 1)).isDefined)
      if !buildValid then None
      else
        withoutBuild.indexOf('-') match
          case -1  => parseCoreNumbers(withoutBuild).map(_ -> None)
          case idx =>
            for
              numbers <- parseCoreNumbers(withoutBuild.substring(0, idx))
              pre     <- parseIdentifiers(withoutBuild.substring(idx + 1))
            yield numbers -> Some(pre)

  private def parseCoreNumbers(input: String): Option[Vector[BigInt]] = splitDotSegments(input)
    .filter(_.forall(_.forall(isAsciiDigit)))
    .map(_.map(BigInt(_)))

  private def parseIdentifiers(input: String): Option[Vector[String]] =
    splitDotSegments(input).filter(_.forall(_.forall(isIdentifierChar)))

  private def splitDotSegments(input: String): Option[Vector[String]] =
    if input.isEmpty then None
    else
      val segments = Vector.newBuilder[String]
      var start    = 0
      var valid    = true
      while valid && start <= input.length do
        val dot = input.indexOf('.', start)
        val end = if dot < 0 then input.length else dot
        if end == start then valid = false
        else
          val _ = segments += input.substring(start, end)
        start = if dot < 0 then input.length + 1 else dot + 1
      Option.when(valid)(segments.result())

  private def isAsciiDigit(ch: Char): Boolean = ch >= '0' && ch <= '9'

  private def isIdentifierChar(ch: Char): Boolean = isAsciiDigit(ch) || (ch >= 'A' && ch <= 'Z') ||
    (ch >= 'a' && ch <= 'z') || ch == '-'

  private def compareNumbers(left: Vector[BigInt], right: Vector[BigInt]): VersionOrder =
    val zero = BigInt(0)
    left.iterator
      .zipAll(right.iterator, zero, zero)
      .collectFirst:
        case (leftValue, rightValue) if leftValue > rightValue => VersionOrder.Greater
        case (leftValue, rightValue) if leftValue < rightValue => VersionOrder.Less
      .getOrElse(VersionOrder.Equal)

  private def comparePrerelease(
      left: Option[Vector[String]],
      right: Option[Vector[String]]
  ): VersionOrder = (left, right) match
    case (None, None)                    => VersionOrder.Equal
    case (None, Some(_))                 => VersionOrder.Greater
    case (Some(_), None)                 => VersionOrder.Less
    case (Some(leftIds), Some(rightIds)) => leftIds.iterator
        .map(Some(_))
        .zipAll(rightIds.iterator.map(Some(_)), None, None)
        .map:
          case (None, Some(_))               => VersionOrder.Less
          case (Some(_), None)               => VersionOrder.Greater
          case (Some(leftId), Some(rightId)) =>
            if leftId == rightId then VersionOrder.Equal
            else compareIdentifier(leftId, rightId)
          case (None, None) => VersionOrder.Equal
        .find(_ != VersionOrder.Equal)
        .getOrElse(VersionOrder.Equal)

  private def parseNumericIdentifier(id: String): Option[BigInt] =
    if id.nonEmpty && id.forall(isAsciiDigit) then Some(BigInt(id))
    else None

  private def compareIdentifier(left: String, right: String): VersionOrder =
    (parseNumericIdentifier(left), parseNumericIdentifier(right)) match
      case (Some(leftNumber), Some(rightNumber)) => compareOrdered(leftNumber.compare(rightNumber))
      case (Some(_), None)                       => VersionOrder.Less
      case (None, Some(_))                       => VersionOrder.Greater
      case (None, None)                          => compareOrdered(left.compareTo(right))

  private def compareOrdered(comparison: Int): VersionOrder =
    if comparison > 0 then VersionOrder.Greater
    else if comparison < 0 then VersionOrder.Less
    else VersionOrder.Equal
