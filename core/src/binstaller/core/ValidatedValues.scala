package binstaller.core

import binstaller.config.Diagnostics

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.nio.file.Path
import java.util.Locale
import scala.util.Try

/** Validated HTTPS URL used at the network boundary. */
final case class HttpsUrl private (value: String, uri: URI)

/** Smart constructors for validated [[HttpsUrl]] values. */
object HttpsUrl:

  /**
   * Parse and validate an HTTPS URL, rejecting non-HTTPS schemes, empty hosts, userinfo, and
   * private, local, link-local, multicast, or metadata targets.
   */
  def fromString(value: String): Either[String, HttpsUrl] =
    if value == null then Left("URL must not be null")
    else
      Try(URI.create(value)).toEither
        .left.map(error => s"invalid URL: ${Diagnostics.describe(error)}")
        .flatMap:
          case uri if !Option(uri.getScheme).exists(_.equalsIgnoreCase("https")) =>
            Left("URL must use https")
          case uri if Option(uri.getHost).forall(_.isEmpty) => Left("URL must include a host")
          case uri if uri.getUserInfo != null => Left("URL must not include user information")
          case uri => NetworkTargetGuard.validate(uri.getHost).map(_ => HttpsUrl(value, uri))

private[core] object NetworkTargetGuard:

  private val blockedNames = Set(
    "localhost",
    "localhost.localdomain",
    "metadata.google.internal"
  )

  def validate(host: String): Either[String, Unit] =
    // Trailing dots (FQDN root) still resolve to the same target, so strip them before static
    // name/literal checks or `localhost.` / `localhost..` would slip past them. Always lowercase
    // with Locale.ROOT so dotted/dotless-I locales (e.g. tr-TR) cannot bypass metadata blocklists.
    val normalized = stripTrailingDots(host.stripPrefix("[").stripSuffix("]"))
      .toLowerCase(Locale.ROOT)
    if normalized.isEmpty then Left("URL must include a host")
    else if blockedNames(normalized) || normalized.endsWith(".localhost") ||
      normalized.endsWith(".local")
    then Left("URL host must not target a local or metadata endpoint")
    else if isIpLiteralCandidate(normalized) then
      parseIpLiteral(normalized) match
        case None          => Left("URL host contains an invalid IP address")
        case Some(address) =>
          // Route the literal through the same predicate as resolved addresses so the static and
          // resolved checks cannot drift.
          if isBlockedAddress(address) then
            Left("URL host must not target a private, local, link-local, or multicast address")
          else Right(())
    else Right(())

  /**
   * Resolve the host immediately before a request as fail-closed defense-in-depth. The
   * authoritative rebinding guarantee comes from the installed
   * [[GuardedInetAddressResolverProvider]]: the HTTP client re-resolves independently, so this
   * pre-check alone cannot pin the connected address.
   *
   * `resolve` is injectable so tests can drive all three fail-closed branches without a live DNS
   * lookup; production uses the JDK resolver.
   */
  def validateResolved(
      host: String,
      resolve: String => Array[InetAddress] = InetAddress.getAllByName
  ): Either[String, Unit] = Try(resolve(host).toVector).toEither.left
    // Naming the host and the cause is the difference between a report a user can act on and
    // one that collapses an unknown host, a refused resolver and a timeout into the same line.
    .map(error => s"URL host '$host' could not be resolved: ${Diagnostics.describe(error)}")
    .flatMap: addresses =>
      if addresses.isEmpty then Left(s"URL host '$host' did not resolve to any address")
      else if addresses.exists(isBlockedAddress) then
        Left(s"URL host '$host' resolves to a private, local, link-local, or multicast address")
      else Right(())

  private def stripTrailingDots(value: String): String =
    var end = value.length
    while end > 0 && value.charAt(end - 1) == '.' do end -= 1
    value.substring(0, end)

  private def isIpLiteralCandidate(host: String): Boolean = host.contains(':') ||
    looksLikeIpv4Literal(host)

  private def looksLikeIpv4Literal(host: String): Boolean =
    if host.isEmpty then false
    else if host.forall(character => isAsciiDigit(character) || character == '.') then true
    else
      val parts = host.split("\\.", -1)
      parts.length >= 1 && parts.length <= 4 && parts.forall(isNumericIpv4Part)

  private def isNumericIpv4Part(part: String): Boolean = part.nonEmpty && (
    part.forall(isAsciiDigit) ||
      (part.startsWith("0x") && part.length > 2 && part.drop(2).forall(isAsciiHexDigit))
  )

  // Parse IP literals purely from bytes without calling InetAddress.getByName, which would
  // trigger a live DNS lookup on malformed digit-and-dot hosts like `999.999.999.999`.
  private def parseIpLiteral(host: String): Option[InetAddress] =
    val rawBytes =
      if host.contains(':') then parseIpv6Literal(host)
      else parseCanonicalIpv4(host)
    rawBytes.flatMap(bytes => Try(InetAddress.getByAddress(bytes)).toOption)

  private def parseCanonicalIpv4(host: String): Option[Array[Byte]] =
    val parts = host.split("\\.", -1)
    if parts.length != 4 then None
    else parseCanonicalIpv4Parts(parts)

  private def parseCanonicalIpv4Parts(parts: Array[String]): Option[Array[Byte]] =
    val bytes = Array.ofDim[Byte](4)
    var index = 0
    var valid = true
    while index < 4 && valid do
      val octet = parseIpv4Octet(parts(index))
      if octet < 0 then valid = false
      else bytes(index) = octet.toByte
      index += 1
    if valid then Some(bytes) else None

  private def parseIpv4Octet(part: String): Int =
    val len = part.length
    if len == 0 || len > 3 || (len > 1 && part.charAt(0) == '0') || !part.forall(isAsciiDigit) then
      -1
    else
      val value = part.toInt
      if value <= 255 then value else -1

  private def parseIpv6Literal(host: String): Option[Array[Byte]] =
    if host.isEmpty || host.contains('%') then None
    else
      val doubleColon = host.indexOf("::")
      if doubleColon < 0 then
        parseIpv6Groups(host, allowEmbeddedIpv4 = true).filter(_.length == 16)
      else if host.indexOf("::", doubleColon + 2) >= 0 then None
      else
        val leftPart  = host.substring(0, doubleColon)
        val rightPart = host.substring(doubleColon + 2)
        for
          left  <- parseIpv6Groups(leftPart, allowEmbeddedIpv4 = false)
          right <- parseIpv6Groups(rightPart, allowEmbeddedIpv4 = true)
          if left.length + right.length <= 14
        yield
          val result = Array.ofDim[Byte](16)
          System.arraycopy(left, 0, result, 0, left.length)
          System.arraycopy(right, 0, result, 16 - right.length, right.length)
          result

  private def parseIpv6Groups(section: String, allowEmbeddedIpv4: Boolean): Option[Array[Byte]] =
    if section.isEmpty then Some(Array.emptyByteArray)
    else
      val tokens = section.split(":", -1)
      val out    = new java.io.ByteArrayOutputStream(16)
      var index  = 0
      var valid  = true
      while index < tokens.length && valid do
        val canBeIpv4 = allowEmbeddedIpv4 && index == tokens.length - 1
        valid = writeIpv6Token(tokens(index), canBeIpv4, out)
        index += 1
      if valid then Some(out.toByteArray) else None

  private def writeIpv6Token(
      token: String,
      canBeIpv4: Boolean,
      out: java.io.ByteArrayOutputStream
  ): Boolean =
    if token.contains('.') then
      if !canBeIpv4 then false
      else
        parseCanonicalIpv4(token).exists: v4 =>
          out.write(v4, 0, 4)
          true
    else if token.isEmpty || token.length > 4 || !token.forall(isAsciiHexDigit) then false
    else
      val word = Integer.parseInt(token, 16)
      out.write((word >>> 8) & 0xff)
      out.write(word & 0xff)
      true

  private def isAsciiDigit(ch: Char): Boolean = ch >= '0' && ch <= '9'

  private def isAsciiHexDigit(ch: Char): Boolean = isAsciiDigit(ch) || (ch >= 'a' && ch <= 'f')

  /** Shared by the static literal path, the pre-request check, and the JVM-wide resolver guard. */
  private[core] def isBlockedAddress(resolved: InetAddress): Boolean =
    // A resolver can hand back an AAAA answer as an Inet6Address that embeds an IPv4 target
    // (::ffff:a.b.c.d). Rebuilding from the raw bytes yields the Inet4Address the kernel will
    // actually connect to, so the IPv4 predicates below see it.
    val address = InetAddress.getByAddress(resolved.getAddress)
    address.isAnyLocalAddress ||
    address.isLoopbackAddress || address.isLinkLocalAddress ||
    address.isSiteLocalAddress || address.isMulticastAddress ||
    isBlockedIpv4Special(address) || isBlockedIpv6Special(address)

  private def isBlockedIpv4Special(address: InetAddress): Boolean = address match
    case v4: Inet4Address =>
      val bytes = v4.getAddress()
      val b0    = bytes(0) & 0xff
      val b1    = bytes(1) & 0xff
      val b2    = bytes(2) & 0xff
      // 0.0.0.0/8 ("this network")
      b0 == 0 ||
      // 100.64.0.0/10 (carrier-grade NAT, RFC 6598)
      (b0 == 100 && (b1 & 0xc0) == 0x40) ||
      // 192.0.0.0/24 (IETF protocol assignments, RFC 6890)
      (b0 == 192 && b1 == 0 && b2 == 0) ||
      // 198.18.0.0/15 (benchmarking, RFC 2544)
      (b0 == 198 && (b1 & 0xfe) == 18) ||
      // 240.0.0.0/4 (reserved + 255.255.255.255 limited broadcast)
      (b0 & 0xf0) == 240
    case _ => false

  private val blockedIpv6Predicates: Vector[Array[Byte] => Boolean] = Vector(
    isUniqueLocal,
    isNat64WellKnown,
    isNat64Local,
    isSixToFour,
    isDeprecatedIpv4Compatible,
    isSiit,
    isTeredo,
    isDiscardOnly
  )

  private def isBlockedIpv6Special(address: InetAddress): Boolean = address match
    case v6: Inet6Address =>
      val bytes = v6.getAddress()
      blockedIpv6Predicates.exists(_(bytes))
    case _ => false

  private def ubyte(bytes: Array[Byte], index: Int): Int = bytes(index) & 0xff

  // fc00::/7 (unique-local, RFC 4193)
  private def isUniqueLocal(bytes: Array[Byte]): Boolean = (ubyte(bytes, 0) & 0xfe) == 0xfc

  private def isNat64Prefix(bytes: Array[Byte]): Boolean = ubyte(bytes, 0) == 0x00 &&
    ubyte(bytes, 1) == 0x64 && ubyte(bytes, 2) == 0xff && ubyte(bytes, 3) == 0x9b

  // 64:ff9b::/96 (NAT64 well-known prefix, RFC 6052)
  private def isNat64WellKnown(bytes: Array[Byte]): Boolean = isNat64Prefix(bytes) &&
    allZero(bytes, 4, 12)

  // 64:ff9b:1::/48 (NAT64 local-use prefix, RFC 8215)
  private def isNat64Local(bytes: Array[Byte]): Boolean = isNat64Prefix(bytes) && bytes(4) == 0 &&
    ubyte(bytes, 5) == 0x01

  // 2002::/16 (6to4, RFC 3056 — embeds arbitrary IPv4 in bytes 2..5)
  private def isSixToFour(bytes: Array[Byte]): Boolean = ubyte(bytes, 0) == 0x20 &&
    ubyte(bytes, 1) == 0x02

  // ::/96 (deprecated IPv4-compatible IPv6)
  private def isDeprecatedIpv4Compatible(bytes: Array[Byte]): Boolean = allZero(bytes, 0, 12)

  // ::ffff:0:0:0/96 (SIIT IPv4-translated, RFC 2765)
  private def isSiit(bytes: Array[Byte]): Boolean = allZero(bytes, 0, 8) &&
    ubyte(bytes, 8) == 0xff && ubyte(bytes, 9) == 0xff && allZero(bytes, 10, 12)

  // 2001::/32 (Teredo tunneling, RFC 4380)
  private def isTeredo(bytes: Array[Byte]): Boolean = ubyte(bytes, 0) == 0x20 &&
    ubyte(bytes, 1) == 0x01 && allZero(bytes, 2, 4)

  // 100::/64 (discard-only, RFC 6666)
  private def isDiscardOnly(bytes: Array[Byte]): Boolean = ubyte(bytes, 0) == 0x01 &&
    bytes(1) == 0 && allZero(bytes, 2, 8)

  private def allZero(bytes: Array[Byte], from: Int, until: Int): Boolean =
    var index = from
    while index < until && bytes(index) == 0 do index += 1
    index == until

/** A syntactically safe relative path that cannot traverse above its root. */
final case class RelativeInstallPath private (value: String, path: Path)

/** Smart constructors for validated [[RelativeInstallPath]] values. */
object RelativeInstallPath:

  /**
   * Validate and normalize a relative install path, rejecting empty values, control characters,
   * backslashes, drive prefixes, absolute paths, traversal segments, and (unless
   * `allowCurrentDirectory` is `true`) paths normalizing to `.`.
   */
  def fromString(
      value: String,
      allowCurrentDirectory: Boolean = false
  ): Either[String, RelativeInstallPath] = PathSyntaxRules.validate(value) match
    case Left(violation) => Left(violation.message)
    case Right(())       => Try(Path.of(value)).toEither
        .left.map(error => s"is invalid: ${Diagnostics.describe(error)}")
        .flatMap: path =>
          val normalized = path.normalize()
          if path.isAbsolute then Left("must be relative")
          // "." and every longer spelling of it, such as "./.", normalize to the empty path.
          else if normalized.toString.isEmpty && !allowCurrentDirectory then
            Left("must not be current directory")
          else Right(RelativeInstallPath(value, normalized))
