package binstaller.core

/**
 * Values that must be redacted when raw runtime data reaches output surfaces.
 *
 * Non-case class with a private constructor so no generated `copy` method can bypass the
 * invariants: `values` is always non-empty, deduplicated, and sorted longest-first (when one secret
 * is a prefix of another, redacting the shorter one first would leave the tail of the longer one
 * visible). The companion [[SensitiveValueRedactions.apply]] enforces the order for every
 * construction path.
 */
final class SensitiveValueRedactions private (val values: Vector[String]):

  /** Replace every configured sensitive value with `<redacted>`. */
  def redact(value: String): String =
    if value == null || values.isEmpty then value
    else
      values.foldLeft(value): (current, secret) =>
        current.replace(secret, RenderSafety.redactedPlaceholder)

  override def equals(other: Any): Boolean = other match
    case that: SensitiveValueRedactions => values == that.values
    case _                              => false

  override def hashCode(): Int = values.hashCode()

  override def toString: String = s"SensitiveValueRedactions(${values.size} redacted)"

/** Redaction policy constructors. */
object SensitiveValueRedactions:
  /** Redaction policy that does not hide any values. */
  val empty: SensitiveValueRedactions = SensitiveValueRedactions(Vector.empty)

  /** Build a redaction policy, filtering empties and sorting longest-first for overlap safety. */
  def apply(values: Vector[String]): SensitiveValueRedactions =
    val sanitized =
      if values == null then Vector.empty
      else values.filter(value => value != null && value.nonEmpty)
    new SensitiveValueRedactions(sanitized.distinct.sortBy(value => -value.length))

  /** Extractor matching [[SensitiveValueRedactions.values]] for pattern-matching compatibility. */
  def unapply(redactions: SensitiveValueRedactions): Some[Vector[String]] = Some(redactions.values)

  /**
   * Derive sensitive values from environment-like variables by inspecting variable names.
   *
   * Note: in production this is always empty, because `RuntimeTemplateEnvironment.allowed` admits
   * only non-secret names (HOME/USER/XDG_*), none of which are sensitive-named. It is real
   * defense-in-depth only for callers that inject their own runtime variables (and if the allowlist
   * ever grows to include a secret-named var). Control-character scrubbing in
   * [[RenderSafety.display]] is unconditional and independent of this list — that is the always-on
   * protection.
   */
  def fromRuntimeVariables(values: Map[String, String]): SensitiveValueRedactions =
    if values == null then empty
    else
      val redactedValues = values.toVector.collect:
        case (name, value)
            if name != null && value != null && isSensitiveName(name) && value.length >= 4 => value
      SensitiveValueRedactions(redactedValues)

  private val sensitiveNameFragments: Vector[String] = Vector(
    "TOKEN",
    "SECRET",
    "PASSWORD",
    "PASS",
    "API_KEY",
    "ACCESS_KEY",
    "PRIVATE_KEY",
    "CREDENTIAL",
    "AUTHORIZATION",
    "BEARER",
    "SESSION",
    "COOKIE"
  )

  private[core] def isSensitiveName(name: String): Boolean =
    if name == null then false
    else
      val upper = name.toUpperCase(java.util.Locale.ROOT)
      sensitiveNameFragments.exists(upper.contains)

/** Display-safety helpers for terminal text, diagnostics, and env rendering. */
object RenderSafety:

  private[core] val redactedPlaceholder: String = "<redacted>"

  /** Redact sensitive values and replace terminal-control characters in a display string. */
  def display(
      value: String,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): String = sanitize(value, redactions, allowNewline = true)

  /** Apply [[display]] to each line. */
  def displayLines(
      lines: Vector[String],
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): Vector[String] =
    if lines == null then Vector.empty
    else lines.map(display(_, redactions))

  /** Render a single terminal row by removing embedded line breaks and tabs. */
  def terminalLine(
      value: String,
      redactions: SensitiveValueRedactions = SensitiveValueRedactions.empty
  ): String = sanitize(value, redactions, allowNewline = false)

  private val safeEnvNames: Set[String] = Set(
    "PATH",
    "HOME",
    "LANG",
    "SHELL",
    "TERM",
    "TMPDIR",
    "USER",
    "LC_ALL",
    "LC_COLLATE",
    "LC_CTYPE",
    "LC_MESSAGES",
    "LC_MONETARY",
    "LC_NUMERIC",
    "LC_TIME",
    "LC_ADDRESS",
    "LC_IDENTIFICATION",
    "LC_MEASUREMENT",
    "LC_NAME",
    "LC_PAPER",
    "LC_TELEPHONE"
  )

  /** Render an environment value for diagnostics without exposing likely secrets. */
  def envValue(name: String, value: String): String =
    if name != null && safeEnvNames(name) then terminalLine(value)
    else redactedPlaceholder

  private[core] def formatSortedEntries(
      entries: Map[String, String]
  )(renderEntry: (String, String) => String): String =
    if entries == null then ""
    else
      entries.toVector
        .sortBy((name, _) => Option(name).getOrElse(""))
        .map((name, value) => renderEntry(name, value))
        .mkString(", ")

  private[core] def formatSortedMap(
      entries: Map[String, String]
  )(renderEntry: (String, String) => String): String =
    if entries == null then "null"
    else s"Map(${formatSortedEntries(entries)(renderEntry)})"

  private def sanitize(
      value: String,
      redactions: SensitiveValueRedactions,
      allowNewline: Boolean
  ): String =
    if value == null then ""
    else
      val effectiveRedactions =
        if redactions == null then SensitiveValueRedactions.empty else redactions
      scrubControls(effectiveRedactions.redact(value), allowNewline)

  private def scrubControls(value: String, allowNewline: Boolean): String =
    val length = value.length
    var index  = 0
    while index < length && scrubChar(value.charAt(index), allowNewline) == value.charAt(index) do
      index += 1
    if index == length then value
    else
      val builder = new java.lang.StringBuilder(length)
      if index > 0 then
        val _ = builder.append(value, 0, index)
      while index < length do
        val _ = builder.append(scrubChar(value.charAt(index), allowNewline))
        index += 1
      builder.toString

  // C0, DEL, C1 (a terminal reads U+009B as CSI, same as ESC [), Unicode bidi overrides/isolates
  // (CWE-1007 Trojan Source spoofing), and Unicode line/paragraph separators (U+2028/U+2029).
  private def scrubChar(ch: Char, allowNewline: Boolean): Char =
    if ch == '\n' then if allowNewline then '\n' else ' '
    else if ch == '\t' then ' '
    else if Character.isISOControl(ch) || isUnsafeFormatControl(ch) then '?'
    else ch

  private def isUnsafeFormatControl(ch: Char): Boolean = ch == '\u061c' ||
    (ch >= '\u200e' && ch <= '\u200f') ||
    (ch >= '\u2028' && ch <= '\u202e') ||
    (ch >= '\u2066' && ch <= '\u2069')
