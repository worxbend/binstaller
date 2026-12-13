package binstaller.config

import scala.collection.immutable.VectorMap

private[config] enum YamlValue:
  case Mapping(entries: Map[String, YamlValue])
  case Sequence(items: Vector[YamlValue])
  case Str(value: String)
  case Bool(value: Boolean)
  case Num(value: Number)
  case Null
  case Other(value: Any)

private[config] object YamlDecode:
  type YamlMap = Map[String, YamlValue]

  def requiredMap(map: YamlMap, key: String, path: String): DecodeResult[YamlMap] =
    map.get(key) match
      case Some(value) => asMap(value, path)
      case None        => DecodeResult.invalid(Map.empty, path, "required map is missing")

  def requiredList(map: YamlMap, key: String, path: String): DecodeResult[Vector[YamlValue]] =
    map.get(key) match
      case Some(value) => asList(value, path)
      case None        => DecodeResult.invalid(Vector.empty, path, "required list is missing")

  def optionalList(map: YamlMap, key: String, path: String): DecodeResult[Vector[YamlValue]] =
    map.get(key) match
      case Some(value) => asList(value, path)
      case None        => DecodeResult.valid(Vector.empty)

  def optionalStringList(
      map: YamlMap,
      key: String,
      path: String
  ): DecodeResult[Vector[String]] =
    val list    = optionalList(map, key, path)
    val decoded = list.value.zipWithIndex.map:
      case (YamlValue.Str(value), _) => DecodeResult.valid(value)
      case (_, index) => DecodeResult.invalid("", s"$path[$index]", "value must be a string")
    DecodeResult(decoded.map(_.value), list.errors ++ decoded.flatMap(_.errors))

  def optionalStringMap(
      map: YamlMap,
      key: String,
      path: String
  ): DecodeResult[Map[String, String]] = map.get(key) match
    case None        => DecodeResult.valid(Map.empty)
    case Some(value) =>
      val child   = asMap(value, path)
      val decoded = child.value.toVector.map:
        case (childKey, YamlValue.Str(scalar)) => childKey -> DecodeResult.valid(scalar)
        case (childKey, _)                     => childKey ->
            DecodeResult.invalid("", s"$path.$childKey", "value must be a string")
      DecodeResult(
        VectorMap.from(decoded.map((childKey, result) => childKey -> result.value)),
        child.errors ++ decoded.flatMap((_, result) => result.errors)
      )

  def requiredString(map: YamlMap, key: String, path: String): DecodeResult[String] =
    map.get(key) match
      case Some(YamlValue.Str(value)) if value.trim.nonEmpty => DecodeResult.valid(value)
      case Some(YamlValue.Str(_))                            =>
        DecodeResult.invalid("", path, "required string must not be empty")
      case Some(_) => DecodeResult.invalid("", path, "required string must be a string")
      case None    => DecodeResult.invalid("", path, "required string is missing")

  def optionalString(
      map: YamlMap,
      key: String,
      path: String
  ): DecodeResult[Option[String]] = map.get(key) match
    case None                       => DecodeResult.valid(None)
    case Some(YamlValue.Str(value)) => DecodeResult.valid(Some(value))
    case Some(_)                    => DecodeResult.invalid(None, path, "value must be a string")

  def optionalBoolean(
      map: YamlMap,
      key: String,
      path: String,
      default: Boolean
  ): DecodeResult[Boolean] = map.get(key) match
    case None                        => DecodeResult.valid(default)
    case Some(YamlValue.Bool(value)) => DecodeResult.valid(value)
    case Some(_) => DecodeResult.invalid(default, path, "value must be a boolean")

  def asMap(value: YamlValue, path: String): DecodeResult[YamlMap] = value match
    case YamlValue.Mapping(map) => DecodeResult.valid(map)
    case _                      => DecodeResult.invalid(Map.empty, path, "value must be a map")

  def asList(value: YamlValue, path: String): DecodeResult[Vector[YamlValue]] = value match
    case YamlValue.Sequence(list) => DecodeResult.valid(list)
    case _ => DecodeResult.invalid(Vector.empty, path, "value must be a list")

  def enumValue[A](
      input: DecodeResult[String],
      path: String,
      values: Vector[A],
      fallback: A,
      render: A => String
  ): DecodeResult[A] =
    if input.errors.nonEmpty then DecodeResult(fallback, input.errors)
    else matchEnum(input.value, path, values, fallback, render)

  def optionalEnumValue[A](
      input: DecodeResult[Option[String]],
      path: String,
      values: Vector[A],
      fallback: A,
      render: A => String
  ): DecodeResult[A] =
    if input.errors.nonEmpty then DecodeResult(fallback, input.errors)
    else
      input.value match
        case None        => DecodeResult.valid(fallback)
        case Some(value) => matchEnum(value, path, values, fallback, render)

  private val unknownFieldPrefix = "unknown field "

  /** Whether `error` reports a key the schema does not have, rather than a failed value. */
  def isUnknownField(error: ValidationError): Boolean = error.message.startsWith(unknownFieldPrefix)

  def unknownKeyErrors(
      map: YamlMap,
      path: String,
      allowed: Set[String]
  ): Vector[ValidationError] = map.keySet.diff(allowed).toVector.sorted.map: key =>
    val fieldPath = if path == "$" then key else s"$path.$key"
    ValidationError(fieldPath, s"$unknownFieldPrefix'$key'")

  /**
   * Decode an optional nested block, rejecting unknown keys inside it.
   *
   * Every optional block in this manifest follows the same shape: absent means `None`; present
   * means it must be a map, its keys must all be recognised, and only then are its fields read.
   * Spelling that out per block is how a new block quietly acquires an unchecked key set — the
   * decoder still compiles and still works, it just silently accepts typos, which is the one thing
   * this file exists to prevent.
   */
  def optionalBlock[A](
      map: YamlMap,
      key: String,
      path: String,
      allowed: Set[String]
  )(decode: (YamlMap, DecodeResult.Accumulator) => A): DecodeResult[Option[A]] = map.get(key) match
    case None        => DecodeResult.valid(None)
    case Some(value) => DecodeResult.accumulateFrom(asMap(value, path)): (blockMap, acc) =>
        acc.report(unknownKeyErrors(blockMap, path, allowed))
        Some(decode(blockMap, acc))

  /**
   * Decode a list of uniform items, rejecting unknown keys inside each one.
   *
   * The item path (`<path>[<index>]`) is built once and handed to the caller, rather than being
   * re-interpolated for the item, its unknown-key report and each of its fields — which is where an
   * index or a label goes wrong without any test noticing, because the value still decodes and only
   * the path in the error message is off.
   */
  def decodeItems[A](
      input: DecodeResult[Vector[YamlValue]],
      path: String,
      allowed: Set[String]
  )(decodeItem: (YamlMap, String, DecodeResult.Accumulator) => A): DecodeResult[Vector[A]] =
    DecodeResult.accumulateFrom(input): (list, acc) =>
      list.zipWithIndex.map:
        case (value, index) =>
          val itemPath = s"$path[$index]"
          val decoded  = DecodeResult.accumulateFrom(asMap(value, itemPath)): (item, itemAcc) =>
            itemAcc.report(unknownKeyErrors(item, itemPath, allowed))
            decodeItem(item, itemPath, itemAcc)
          acc(decoded)

  private def matchEnum[A](
      value: String,
      path: String,
      values: Vector[A],
      fallback: A,
      render: A => String
  ): DecodeResult[A] = values.find(candidate => render(candidate) == value) match
    case Some(candidate) => DecodeResult.valid(candidate)
    case None            => DecodeResult(
        fallback,
        Vector(ValidationError(
          path,
          s"unsupported value '$value', expected one of ${values.map(render).mkString(", ")}"
        ))
      )
