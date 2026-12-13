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
