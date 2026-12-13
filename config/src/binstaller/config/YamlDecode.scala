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

private[config] final case class YamlEnum[A](
    values: Vector[A],
    fallback: A,
    render: A => String
):
  val expectedValues: String = values.map(render).mkString(", ")

  def find(raw: String): Option[A] = values.find(candidate => render(candidate) == raw)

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
  ): DecodeResult[Vector[String]] = map.get(key) match
    case None                                             => DecodeResult.valid(Vector.empty)
    case Some(YamlValue.Sequence(items)) if items.isEmpty => DecodeResult.valid(Vector.empty)
    case Some(YamlValue.Sequence(items))                  =>
      val values = Vector.newBuilder[String]
      val issues = Vector.newBuilder[DecodeIssue]
      var index  = 0
      while index < items.length do
        items(index) match
          case YamlValue.Str(value) => val _ = values += value
          case _                    =>
            val _ = values += ""
            val _ = issues += nonStringIssue(s"$path[$index]")
        index += 1
      DecodeResult(values.result(), issues.result())
    case Some(_) => invalidList(path)

  def optionalStringMap(
      map: YamlMap,
      key: String,
      path: String
  ): DecodeResult[Map[String, String]] = map.get(key) match
    case None                                                => DecodeResult.valid(Map.empty)
    case Some(YamlValue.Mapping(entries)) if entries.isEmpty => DecodeResult.valid(Map.empty)
    case Some(YamlValue.Mapping(entries))                    =>
      val values = VectorMap.newBuilder[String, String]
      val issues = Vector.newBuilder[DecodeIssue]
      entries.foreach:
        case (childKey, YamlValue.Str(scalar)) => val _ = values += (childKey -> scalar)
        case (childKey, _)                     =>
          val _ = values += (childKey -> "")
          val _ = issues += nonStringIssue(s"$path.$childKey")
      DecodeResult(values.result(), issues.result())
    case Some(_) => invalidMap(path)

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
    case Some(_)                    => DecodeResult.invalid(None, path, stringValueMessage)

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
    case _                      => invalidMap(path)

  def asList(value: YamlValue, path: String): DecodeResult[Vector[YamlValue]] = value match
    case YamlValue.Sequence(list) => DecodeResult.valid(list)
    case _                        => invalidList(path)

  def requiredEnum[A](
      map: YamlMap,
      key: String,
      path: String,
      spec: YamlEnum[A]
  ): DecodeResult[A] =
    val input = requiredString(map, key, path)
    if input.issues.nonEmpty then DecodeResult(spec.fallback, input.issues)
    else matchEnum(input.value, path, spec)

  def optionalEnum[A](
      map: YamlMap,
      key: String,
      path: String,
      spec: YamlEnum[A]
  ): DecodeResult[A] =
    val input = optionalString(map, key, path)
    if input.issues.nonEmpty then DecodeResult(spec.fallback, input.issues)
    else
      input.value match
        case None        => DecodeResult.valid(spec.fallback)
        case Some(value) => matchEnum(value, path, spec)

  def unknownKeyErrors(
      map: YamlMap,
      path: String,
      allowed: Set[String]
  ): Vector[DecodeIssue] =
    if map.keysIterator.forall(allowed) then Vector.empty
    else
      map.keysIterator.filterNot(allowed).toVector.sorted.map: key =>
        val fieldPath = if path == "$" then key else s"$path.$key"
        DecodeIssue.NonPlaceholder(ValidationError(fieldPath, s"unknown field '$key'"))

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
        acc.reportIssues(unknownKeyErrors(blockMap, path, allowed))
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
            itemAcc.reportIssues(unknownKeyErrors(item, itemPath, allowed))
            decodeItem(item, itemPath, itemAcc)
          acc(decoded)

  private val stringValueMessage = "value must be a string"

  private def nonStringIssue(path: String): DecodeIssue =
    DecodeIssue.PlaceholderFailure(ValidationError(path, stringValueMessage))

  private def invalidMap(path: String): DecodeResult[Map[String, Nothing]] =
    DecodeResult.invalid(Map.empty, path, "value must be a map")

  private def invalidList(path: String): DecodeResult[Vector[Nothing]] =
    DecodeResult.invalid(Vector.empty, path, "value must be a list")

  private def matchEnum[A](
      value: String,
      path: String,
      spec: YamlEnum[A]
  ): DecodeResult[A] = spec.find(value) match
    case Some(candidate) => DecodeResult.valid(candidate)
    case None            => DecodeResult.invalid(
        spec.fallback,
        path,
        s"unsupported value '$value', expected one of ${spec.expectedValues}"
      )
