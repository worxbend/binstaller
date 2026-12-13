package binstaller.core

import java.util.Objects
import upickle.default.*

/** One followed HTTP redirect from a response URL to the next request URL. */
final case class UrlRedirectHop(from: String, to: String, statusCode: Int)

/** Initial and final effective URLs observed at an HTTP boundary. */
final case class UrlProvenance(
    initialUrl: String,
    finalUrl: String,
    redirects: Vector[UrlRedirectHop]
):
  /** Whether the final URL differs from the request URL through a followed redirect. */
  def redirected: Boolean = (redirects != null && redirects.nonEmpty) || initialUrl != finalUrl

  /**
   * This provenance with the query string and fragment dropped from every redirect-side URL.
   *
   * CDNs sign redirect targets with expiring query parameters, so two fetches of one artifact never
   * agree on them. The initial URL is the one the manifest chose and stays exact.
   */
  def withoutRedirectQueries: UrlProvenance =
    if !redirected then this
    else
      val sanitizedRedirects =
        if redirects == null then null
        else
          redirects.zipWithIndex.map: (hop, index) =>
            if hop == null then null
            else
              hop.copy(
                from =
                  if index == 0 && hop.from == initialUrl then hop.from
                  else UrlProvenance.withoutQuery(hop.from),
                to = UrlProvenance.withoutQuery(hop.to)
              )
      copy(
        finalUrl = UrlProvenance.withoutQuery(finalUrl),
        redirects = sanitizedRedirects
      )

  override def toString: String =
    val sanitized                       = withoutRedirectQueries
    def safeText(value: String): String =
      if value == null then "null" else RenderSafety.terminalLine(value)
    val safeRedirects =
      if sanitized.redirects == null then "null"
      else
        sanitized.redirects
          .map: hop =>
            if hop == null then "null"
            else
              s"UrlRedirectHop(from=${safeText(hop.from)}, to=${safeText(hop.to)}, " +
                s"statusCode=${hop.statusCode})"
          .mkString("Vector(", ", ", ")")
    s"UrlProvenance(initialUrl=${safeText(sanitized.initialUrl)}, " +
      s"finalUrl=${safeText(sanitized.finalUrl)}, redirects=$safeRedirects)"

/** URL provenance constructors and rendering helpers. */
object UrlProvenance:
  /** Provenance for a response that did not follow redirects. */
  def direct(url: String): UrlProvenance = UrlProvenance(url, url, Vector.empty)

  /** Render a compact parenthetical suffix only when redirects occurred. */
  def redirectSuffix(
      provenance: Option[UrlProvenance],
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): String = requireProvenanceOption(provenance).filter(_.redirected) match
    case Some(value) =>
      val sanitized = value.withoutRedirectQueries
      s" (${RenderSafety.terminalLine(redirectSummary(sanitized), redactions)})"
    case None => ""

  /** Render detailed provenance lines only when redirects occurred. */
  def redirectDetailLines(
      label: String,
      provenance: Option[UrlProvenance],
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Vector[String] =
    val lines = redirectDetailPairs(label, provenance).map((name, value) => s"$name: $value")
    lines.map(RenderSafety.terminalLine(_, redactions))

  private[core] def redirectDetailPairs(
      label: String,
      provenance: Option[UrlProvenance]
  ): Vector[(String, String)] =
    val validLabel = Objects.requireNonNull(label, "label must not be null")
    requireProvenanceOption(provenance).filter(_.redirected) match
      case Some(value) =>
        val sanitized = value.withoutRedirectQueries
        Vector(
          s"$validLabel initial url" -> sanitized.initialUrl,
          s"$validLabel final url"   -> sanitized.finalUrl,
          s"$validLabel redirects"   -> redirectChain(sanitized)
        )
      case None => Vector.empty

  /** Render the redirect chain without applying terminal safety; callers scrub at the boundary. */
  def redirectChainForDisplay(provenance: UrlProvenance): String =
    val validProvenance = Objects.requireNonNull(provenance, "provenance must not be null")
    redirectChain(validProvenance.withoutRedirectQueries)

  given ReadWriter[UrlRedirectHop] =
    PersistedJson.strictReadWriter(macroRW[UrlRedirectHop], "URL redirect hop"): hop =>
      PersistedJson.requireField(hop.from, "from")
      PersistedJson.requireField(hop.to, "to")

  given ReadWriter[UrlProvenance] =
    PersistedJson.strictReadWriter(macroRW[UrlProvenance], "URL provenance"): provenance =>
      PersistedJson.requireField(provenance.initialUrl, "initialUrl")
      PersistedJson.requireField(provenance.finalUrl, "finalUrl")
      PersistedJson.requireVectorElements(provenance.redirects, "redirects")

  private def requireProvenanceOption(
      provenance: Option[UrlProvenance]
  ): Option[UrlProvenance] =
    val valid = Objects.requireNonNull(provenance, "provenance must not be null")
    valid match
      case Some(value) =>
        val _ = Objects.requireNonNull(value, "provenance must not contain null")
        valid
      case None => valid

  // Plain text cut, not URI parsing: lock files are hand-editable, so the value may not be a URI.
  private def withoutQuery(url: String): String =
    if url == null then null
    else url.takeWhile(character => character != '?' && character != '#')

  private def redirectSummary(provenance: UrlProvenance): String =
    s"final url: ${provenance.finalUrl}; redirects: ${redirectChain(provenance)}"

  private def redirectChain(provenance: UrlProvenance): String =
    if provenance.redirects == null || provenance.redirects.isEmpty then
      s"${provenance.initialUrl} -> ${provenance.finalUrl}"
    else
      provenance.redirects
        .map(hop => if hop == null then "null" else s"${hop.statusCode} ${hop.from} -> ${hop.to}")
        .mkString(", ")
