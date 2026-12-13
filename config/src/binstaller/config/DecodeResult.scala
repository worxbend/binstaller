package binstaller.config

private[config] enum DecodeIssue:
  def error: ValidationError

  /** A decode failure that substituted a placeholder value at `error.path`. */
  case PlaceholderFailure(error: ValidationError)

  /** A decode failure that left no placeholder behind (e.g. an unknown field). */
  case NonPlaceholder(error: ValidationError)

private[config] final case class DecodeResult[+A](value: A, issues: Vector[DecodeIssue]):
  def errors: Vector[ValidationError] = issues.map(_.error)

  def failedPlaceholderPaths: Set[String] =
    val paths = Set.newBuilder[String]
    issues.foreach:
      case DecodeIssue.PlaceholderFailure(error) => val _ = paths += error.path
      case DecodeIssue.NonPlaceholder(_)         => ()
    paths.result()

  def map[B](f: A => B): DecodeResult[B] = DecodeResult(f(value), issues)

private[config] object DecodeResult:
  def valid[A](value: A): DecodeResult[A] = DecodeResult(value, Vector.empty)

  def invalid[A](value: A, path: String, message: String): DecodeResult[A] =
    DecodeResult(value, Vector(DecodeIssue.PlaceholderFailure(ValidationError(path, message))))

  /**
   * Collects sub-decode issues as a decoder walks its fields.
   *
   * A decoder gets each sub-value ONLY by handing its [[DecodeResult]] to [[apply]], which records
   * that result's issues and returns its value. This makes it impossible to read a sub-value while
   * forgetting to propagate its issues: there is no `.value` access that bypasses accumulation.
   * Issues are recorded in the exact order [[apply]] / [[report]] / [[reportIssues]] are called, so
   * a decoder body reproduces the previous hand-written `a.errors ++ b.errors ++ ...` order by
   * invoking them in that same left-to-right order.
   */
  final class Accumulator private[DecodeResult] ():
    private val collected = Vector.newBuilder[DecodeIssue]

    /** Record `dr`'s issues and return its value. */
    def apply[B](dr: DecodeResult[B]): B =
      val _ = collected ++= dr.issues
      dr.value

    /** Record placeholder-producing errors outside a sub-decode (e.g. shape or digest checks). */
    def report(errs: Vector[ValidationError]): Unit = errs.foreach: error =>
      val _ = collected += DecodeIssue.PlaceholderFailure(error)

    /** Record pre-classified issues produced outside a sub-decode (e.g. unknown-key checks). */
    def reportIssues(issues: Vector[DecodeIssue]): Unit =
      val _ = collected ++= issues

    private[DecodeResult] def collectedIssuesInOrder: Vector[DecodeIssue] = collected.result()

  /** Build a value while automatically accumulating every sub-decode issue the builder touches. */
  def accumulate[A](build: Accumulator => A): DecodeResult[A] =
    val accumulator = new Accumulator()
    val value       = build(accumulator)
    DecodeResult(value, accumulator.collectedIssuesInOrder)

  /**
   * Build a value from a decoded parent block, reporting only the parent's issues when it failed.
   *
   * A failed parent hands over an empty placeholder so that decoding stays total. The builder still
   * runs on it to produce a value, but every error it finds there is about a field the user never
   * wrote, and a list of those buries the one error that is real.
   */
  def accumulateFrom[A, B](parent: DecodeResult[A])(build: (A, Accumulator) => B): DecodeResult[B] =
    val built = accumulate(accumulator => build(parent.value, accumulator))
    if parent.issues.isEmpty then built else DecodeResult(built.value, parent.issues)
