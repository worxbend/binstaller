package binstaller.core

/** The one place every path boundary checks path syntax, reported as a typed violation. */
private[core] object PathSyntaxRules:

  /** Syntactic path violations shared by every path boundary, in reporting order. */
  enum Violation:
    case Empty, ControlCharacters, Backslashes, DrivePrefixed, TraversalSegments

    /** Message fragment as consumed unprefixed by `RelativeInstallPath`. */
    def message: String = this match
      case Empty             => "must not be empty"
      case ControlCharacters => "must not contain control characters"
      case Backslashes       => "must not contain backslashes"
      case DrivePrefixed     => "must not be drive-prefixed"
      case TraversalSegments => "must not contain traversal segments"

  /** The first syntax violation in `value`, or `Right(())` when the syntax is clean. */
  def validate(value: String): Either[Violation, Unit] =
    if value == null || value.trim.isEmpty then Left(Violation.Empty)
    else if value.exists(Character.isISOControl) then Left(Violation.ControlCharacters)
    else if value.contains('\\') then Left(Violation.Backslashes)
    else if isDrivePrefixed(value) then Left(Violation.DrivePrefixed)
    else if hasTraversalSegment(value) then Left(Violation.TraversalSegments)
    else Right(())

  /**
   * Whether `value` is already a canonical relative POSIX path (no leading/trailing slash, no empty
   * `//` segments, and no `.` segments).
   */
  def isNormalizedRelativePosix(value: String): Boolean =
    val len = value.length
    if len == 0 || value.charAt(0) == '/' || value.charAt(len - 1) == '/' then false
    else
      var start = 0
      var clean = true
      while start < len && clean do
        var end = value.indexOf('/', start)
        if end < 0 then end = len
        val segLen = end - start
        if segLen == 0 || (segLen == 1 && value.charAt(start) == '.') then clean = false
        start = end + 1
      clean

  private def isDrivePrefixed(value: String): Boolean = value.length >= 2 &&
    value.charAt(1) == ':' && {
      val first = value.charAt(0)
      (first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z')
    }

  // Zero-allocation '/'-delimited segment scan: control characters (including NUL) and backslashes
  // are already rejected before this runs.
  private def hasTraversalSegment(value: String): Boolean =
    val len   = value.length
    var start = 0
    var found = false
    while start < len && !found do
      var end = value.indexOf('/', start)
      if end < 0 then end = len
      if end - start == 2 && value.charAt(start) == '.' && value.charAt(start + 1) == '.' then
        found = true
      start = end + 1
    found
