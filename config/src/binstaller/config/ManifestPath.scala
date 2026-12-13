package binstaller.config

/**
 * Display paths shared by the manifest decoder and the profile validator.
 *
 * The loader correlates decode errors with validation errors by path, so a path that both can
 * produce is built here once rather than interpolated in two places.
 */
private[config] object ManifestPath:
  def planEntry(index: Int): String     = s"spec.plan[$index]"
  def planEntryName(index: Int): String = s"${planEntry(index)}.name"

  /** Whether `path` is `ancestor` or a field below it. `$` is the document root. */
  def isAtOrUnder(path: String, ancestor: String): Boolean = ancestor == "$" || path == ancestor ||
    isStrictDescendant(path, ancestor)

  /** Whether any path in `ancestors` is `$`, equals `path`, or is an ancestor of `path`. */
  def hasAncestorIn(path: String, ancestors: Set[String]): Boolean =
    if ancestors.isEmpty then false
    else if ancestors.contains("$") || ancestors.contains(path) then true
    else hasStrictAncestorIn(path, ancestors)

  private def isStrictDescendant(path: String, ancestor: String): Boolean =
    path.length > ancestor.length &&
      path.startsWith(ancestor) &&
      isSegmentDelimiter(path.charAt(ancestor.length))

  private def hasStrictAncestorIn(path: String, ancestors: Set[String]): Boolean =
    var index = 0
    val len   = path.length
    var found = false
    while index < len && !found do
      if isSegmentDelimiter(path.charAt(index)) && ancestors.contains(path.substring(0, index)) then
        found = true
      index += 1
    found

  private def isSegmentDelimiter(ch: Char): Boolean = ch == '.' || ch == '['
