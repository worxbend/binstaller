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

  private val valid: Either[Violation, Unit] = Right(())

  private val flagNonTrim: Int   = 1 << 0
  private val flagControl: Int   = 1 << 1
  private val flagBackslash: Int = 1 << 2
  private val flagTraversal: Int = 1 << 3

  /** The first syntax violation in `value`, or `Right(())` when the syntax is clean. */
  def validate(value: String): Either[Violation, Unit] =
    if value == null then Left(Violation.Empty)
    else validateNonNull(value)

  private def validateNonNull(value: String): Either[Violation, Unit] =
    val len      = value.length
    var flags    = 0
    var segStart = 0
    var index    = 0
    while index < len do
      val ch = value.charAt(index)
      flags |= charFlag(ch)
      if ch == '/' then
        if isTraversalSegment(value, segStart, index) then flags |= flagTraversal
        segStart = index + 1
      index += 1
    if isTraversalSegment(value, segStart, len) then flags |= flagTraversal
    classifyViolation(value, flags)

  private def charFlag(ch: Char): Int =
    val nonTrim = if ch > ' ' then flagNonTrim else 0
    val hazard  =
      if Character.isISOControl(ch) then flagControl
      else if ch == '\\' then flagBackslash
      else 0
    nonTrim | hazard

  private def classifyViolation(value: String, flags: Int): Either[Violation, Unit] =
    if (flags & flagNonTrim) == 0 then Left(Violation.Empty)
    else if (flags & flagControl) != 0 then Left(Violation.ControlCharacters)
    else if (flags & flagBackslash) != 0 then Left(Violation.Backslashes)
    else if isDrivePrefixed(value) then Left(Violation.DrivePrefixed)
    else if (flags & flagTraversal) != 0 then Left(Violation.TraversalSegments)
    else valid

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

  private def isTraversalSegment(value: String, start: Int, end: Int): Boolean = end - start == 2 &&
    value.charAt(start) == '.' && value.charAt(start + 1) == '.'
