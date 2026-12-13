package binstaller.config

import binstaller.config.YamlDecode.*

import scala.collection.immutable.VectorMap

private[config] object ManifestDecoder:

  private[config] val apiVersionEnum =
    YamlEnum(ApiVersion.values.toVector, ApiVersion.V1Alpha1, _.value)

  private[config] val manifestKindEnum =
    YamlEnum(ManifestKind.values.toVector, ManifestKind.BinaryDistributionProfile, _.value)

  private[config] val policyModeEnum =
    YamlEnum(PolicyMode.values.toVector, PolicyMode.Developer, _.value)

  private[config] val dynamicVersionKindEnum =
    YamlEnum(DynamicVersionKind.values.toVector, DynamicVersionKind.LatestUrl, _.value)

  private[config] val versionResolverKindEnum =
    YamlEnum(VersionResolverKind.values.toVector, VersionResolverKind.HttpText, _.value)

  private[config] val planKindEnum =
    YamlEnum(PlanKind.values.toVector, PlanKind.BinaryTool, _.value)

  def decode(value: YamlValue): DecodeResult[BinaryDistributionProfile] =
    DecodeResult.accumulateFrom(asMap(value, "$")): (root, acc) =>
      acc.reportIssues(unknownKeyErrors(root, "$", Set("apiVersion", "kind", "metadata", "spec")))
      val apiVersion = acc(requiredEnum(root, "apiVersion", "apiVersion", apiVersionEnum))
      val kind       = acc(requiredEnum(root, "kind", "kind", manifestKindEnum))
      val metadata   = acc(decodeMetadata(requiredMap(root, "metadata", "metadata")))
      val spec       = acc(decodeSpec(requiredMap(root, "spec", "spec")))
      BinaryDistributionProfile(
        apiVersion = apiVersion,
        kind = kind,
        metadata = metadata,
        spec = spec
      )

  private def decodeMetadata(input: DecodeResult[YamlMap]): DecodeResult[ManifestMetadata] =
    DecodeResult.accumulateFrom(input): (map, acc) =>
      acc.reportIssues(unknownKeyErrors(map, "metadata", Set("name", "labels", "annotations")))
      val name        = acc(requiredString(map, "name", "metadata.name"))
      val labels      = acc(optionalStringMap(map, "labels", "metadata.labels"))
      val annotations = acc(optionalStringMap(map, "annotations", "metadata.annotations"))
      ManifestMetadata(name, labels, annotations)

  private def decodeSpec(input: DecodeResult[YamlMap]): DecodeResult[ProfileSpec] =
    DecodeResult.accumulateFrom(input): (map, acc) =>
      acc.reportIssues(unknownKeyErrors(map, "spec", Set("policy", "vars", "versions", "plan")))
      val policy   = acc(decodePolicy(requiredMap(map, "policy", "spec.policy")))
      val vars     = acc(optionalStringMap(map, "vars", "spec.vars"))
      val versions = acc(decodeVersions(requiredMap(map, "versions", "spec.versions")))
      val plan     = acc(decodePlan(requiredList(map, "plan", "spec.plan")))
      ProfileSpec(policy, vars, versions, plan)

  private def decodePolicy(input: DecodeResult[YamlMap]): DecodeResult[InstallPolicy] =
    DecodeResult.accumulateFrom(input): (map, acc) =>
      acc.reportIssues(unknownKeyErrors(
        map,
        "spec.policy",
        Set(
          "mode",
          "continueOnError",
          "appsDir",
          "allowSudoSymlinks",
          "allowDynamicLatestUrls",
          "allowMissingChecksums",
          "stateFile"
        )
      ))
      val mode            = acc(optionalEnum(map, "mode", "spec.policy.mode", policyModeEnum))
      val continueOnError = acc(
        optionalBoolean(map, "continueOnError", "spec.policy.continueOnError", default = false)
          .map(PolicyOverride.fromBoolean)
      )
      val appsDir           = acc(requiredString(map, "appsDir", "spec.policy.appsDir"))
      val allowSudoSymlinks = acc(optionalBoolean(
        map,
        "allowSudoSymlinks",
        "spec.policy.allowSudoSymlinks",
        default = false
      ).map(PolicyOverride.fromBoolean))
      val allowDynamicLatestUrls = acc(optionalPolicyOverride(
        map,
        "allowDynamicLatestUrls",
        "spec.policy.allowDynamicLatestUrls"
      ))
      val allowMissingChecksums = acc(optionalPolicyOverride(
        map,
        "allowMissingChecksums",
        "spec.policy.allowMissingChecksums"
      ))
      val stateFile = acc(optionalString(map, "stateFile", "spec.policy.stateFile"))
      InstallPolicy(
        mode = mode,
        continueOnError = continueOnError,
        appsDir = appsDir,
        allowSudoSymlinks = allowSudoSymlinks,
        allowDynamicLatestUrls = allowDynamicLatestUrls,
        allowMissingChecksums = allowMissingChecksums,
        stateFile = stateFile
      )

  private def decodeVersions(input: DecodeResult[YamlMap])
      : DecodeResult[Map[String, VersionSource]] = DecodeResult.accumulateFrom(input): (map, acc) =>
    val entries = map.toVector.map:
      case (name, source) => name -> acc(decodeVersionSource(source, s"spec.versions.$name"))
    VectorMap.from(entries)

  private def decodeVersionSource(value: YamlValue, path: String): DecodeResult[VersionSource] =
    value match
      case YamlValue.Str(scalar) => DecodeResult.valid(VersionSource.Pinned(scalar))
      // YAML parses `1.2`/`3`/`true` as Double/Int/Boolean, silently dropping trailing zeros
      // (1.20 -> 1.2). Reject with a targeted message instead of the catch-all shape error so
      // authors are told to quote the version rather than being misled about the block shape.
      case YamlValue.Num(_) | YamlValue.Bool(_) => DecodeResult.invalid(
          VersionSource.Pinned(""),
          path,
          "version must be a quoted string; wrap numeric or boolean-looking versions in quotes " +
            "(e.g. \"1.20\")"
        )
      case YamlValue.Mapping(map) if map.contains("dynamic") =>
        DecodeResult.accumulate: acc =>
          acc.reportIssues(unknownKeyErrors(map, path, Set("dynamic")))
          acc(decodeDynamicVersion(requiredMap(map, "dynamic", s"$path.dynamic"), s"$path.dynamic"))
      case YamlValue.Mapping(map) if map.contains("resolver") =>
        DecodeResult.accumulate: acc =>
          acc.reportIssues(unknownKeyErrors(map, path, Set("resolver")))
          acc(decodeVersionResolver(
            requiredMap(map, "resolver", s"$path.resolver"),
            s"$path.resolver"
          ))
      case _ => DecodeResult.invalid(
          VersionSource.Pinned(""),
          path,
          "version source must be a pinned string, dynamic block, or resolver block"
        )

  private def decodeDynamicVersion(
      input: DecodeResult[YamlMap],
      path: String
  ): DecodeResult[VersionSource] = DecodeResult.accumulateFrom(input): (map, acc) =>
    acc.reportIssues(unknownKeyErrors(map, path, Set("type", "note")))
    val kind = acc(requiredEnum(map, "type", s"$path.type", dynamicVersionKindEnum))
    val note = acc(optionalString(map, "note", s"$path.note"))
    VersionSource.Dynamic(kind, note)

  private def decodeVersionResolver(
      input: DecodeResult[YamlMap],
      path: String
  ): DecodeResult[VersionSource] = DecodeResult.accumulateFrom(input): (map, acc) =>
    acc.reportIssues(unknownKeyErrors(map, path, Set("type", "url")))
    val kind = acc(requiredEnum(map, "type", s"$path.type", versionResolverKindEnum))
    val url  = acc(requiredString(map, "url", s"$path.url"))
    VersionSource.Resolver(kind, url)

  private def decodePlan(input: DecodeResult[Vector[YamlValue]]): DecodeResult[Vector[PlanEntry]] =
    DecodeResult.accumulateFrom(input): (list, acc) =>
      list.zipWithIndex.map:
        case (value, index) =>
          acc(decodePlanEntry(asMap(value, ManifestPath.planEntry(index)), index))

  private def decodePlanEntry(input: DecodeResult[YamlMap], index: Int): DecodeResult[PlanEntry] =
    val path = ManifestPath.planEntry(index)
    DecodeResult.accumulateFrom(input): (map, acc) =>
      acc.reportIssues(unknownKeyErrors(
        map,
        path,
        Set("name", "kind", "description", "when", "spec")
      ))
      val name        = acc(requiredToolName(map, "name", ManifestPath.planEntryName(index)))
      val kind        = acc(requiredEnum(map, "kind", s"$path.kind", planKindEnum))
      val description = acc(optionalString(map, "description", s"$path.description"))
      val when        = acc(optionalWhen(map, s"$path.when"))
      val spec        = acc(ToolSpecDecoder.decodeBinaryToolSpec(
        requiredMap(map, "spec", s"$path.spec"),
        path
      ))
      PlanEntry(
        name = name,
        kind = kind,
        description = description,
        when = when,
        spec = spec
      )

  private def optionalWhen(map: YamlMap, path: String): DecodeResult[Option[WhenClause]] =
    optionalBlock(map, "when", path, Set("os", "architecture")): (whenMap, acc) =>
      val os           = acc(optionalOs(whenMap, s"$path.os"))
      val architecture = acc(optionalString(whenMap, "architecture", s"$path.architecture"))
      WhenClause(os, architecture)

  private def optionalOs(map: YamlMap, path: String): DecodeResult[Option[OsClause]] =
    optionalBlock(map, "os", path, Set("family")): (osMap, acc) =>
      OsClause(acc(optionalString(osMap, "family", s"$path.family")))

  private def optionalPolicyOverride(
      map: YamlMap,
      key: String,
      path: String
  ): DecodeResult[Option[PolicyOverride]] = map.get(key) match
    case None                        => DecodeResult.valid(None)
    case Some(YamlValue.Bool(value)) => DecodeResult.valid(Some(PolicyOverride.fromBoolean(value)))
    case Some(_)                     => DecodeResult.invalid(None, path, "value must be a boolean")

  /**
   * Decode a tool name, rejecting an unsafe one here rather than downstream.
   *
   * Producing the sentinel on failure keeps decoding total, so the rest of the manifest's errors
   * are still accumulated and reported in the same pass.
   */
  private def requiredToolName(map: YamlMap, key: String, path: String): DecodeResult[ToolName] =
    val decoded = requiredString(map, key, path)
    if decoded.issues.nonEmpty then DecodeResult(ToolName.invalidSentinel, decoded.issues)
    else
      val raw = decoded.value
      ToolName.fromString(raw) match
        case Right(name)   => DecodeResult.valid(name)
        case Left(message) => DecodeResult.invalid(ToolName.invalidSentinel, path, message)
