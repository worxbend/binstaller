package binstaller.core

import utest.*

import java.net.InetAddress
import scala.jdk.CollectionConverters.*

/** URL and DNS-target guards: what counts as a safe host to connect to. */
object NetworkGuardTest extends TestSuite with CoreTestSupport:

  val tests: Tests = Tests:
    test("https url validation accepts uppercase scheme and public hosts"):
      assert(HttpsUrl.fromString("HTTPS://example.com/tool.tar.gz").isRight)
      assert(HttpsUrl.fromString("https://example.com/tool.tar.gz").isRight)

    test("https url validation rejects non-https and userinfo-bearing urls"):
      assert(HttpsUrl.fromString("http://example.com/tool").isLeft)
      assert(HttpsUrl.fromString("https://user:pass@example.com/tool").isLeft)

    test("network target guard rejects loopback link-local and metadata hosts"):
      val blocked = Vector(
        "localhost",
        "localhost.",
        "sub.localhost",
        "service.local",
        "127.0.0.1",
        "0.0.0.0",
        "0.1.2.3",
        "100.64.0.1",
        "100.127.255.1",
        "169.254.169.254",
        "10.0.0.5",
        "192.168.1.10",
        "metadata.google.internal",
        "[::1]",
        "[fc00::1]",
        "[fd12:3456:789a::1]"
      )
      blocked.foreach: host =>
        assert(NetworkTargetGuard.validate(host).isLeft)

    test("network target guard allows ordinary public hosts and ip literals"):
      assert(NetworkTargetGuard.validate("example.com").isRight)
      assert(NetworkTargetGuard.validate("8.8.8.8").isRight)
      assert(NetworkTargetGuard.validate("101.64.0.1").isRight)

    test("validateResolved fails closed and names the host on every branch"):
      // The resolver is injected rather than looked up for real: a live lookup of an .invalid host
      // is slow behind a long-timeout resolver and outright wrong behind a captive portal, which
      // answers every name and would turn this into a false pass.
      val threw = NetworkTargetGuard.validateResolved(
        "unknown.example",
        _ => throw java.net.UnknownHostException("no such host")
      )
      assert(threw.left.exists(message =>
        message.contains("unknown.example") && message.contains("no such host")
      ))

      val empty = NetworkTargetGuard.validateResolved("empty.example", _ => Array.empty)
      assert(empty.left.exists(_.contains("did not resolve to any address")))

      val private_ = NetworkTargetGuard.validateResolved(
        "rebind.example",
        _ => Array(InetAddress.getByName("10.0.0.5"))
      )
      assert(private_.left.exists(_.contains("private, local, link-local, or multicast")))

    test("resolved-address guards block IPv4-mapped IPv6 answers"):
      // A resolver returns an AAAA answer as an Inet6Address even when it embeds an IPv4 target,
      // and the kernel then connects to that IPv4 address.
      def mappedIpv6(ipv4: Int*): InetAddress =
        val bytes = Array.fill[Byte](10)(0) ++ Array[Byte](-1, -1) ++ ipv4.map(_.toByte)
        java.net.Inet6Address.getByAddress(null, bytes, 0)

      Vector(mappedIpv6(127, 0, 0, 1), mappedIpv6(169, 254, 169, 254), mappedIpv6(10, 0, 0, 5))
        .foreach: mapped =>
          assert(NetworkTargetGuard.validateResolved("rebind.example", _ => Array(mapped)).isLeft)
          val guarded = scala.util.Try(
            GuardedInetAddressResolverProvider
              .guard("rebind.example", java.util.stream.Stream.of(mapped))
              .iterator().asScala.toVector
          )
          assert(guarded.failed.toOption.exists(_.isInstanceOf[java.net.UnknownHostException]))

    test("guarded resolver drops blocked addresses and fails closed when none remain"):
      val privateAddr = InetAddress.getByName("10.0.0.5")
      val publicAddr  = InetAddress.getByName("8.8.8.8")
      val filtered    = GuardedInetAddressResolverProvider
        .guard("mixed.example", java.util.stream.Stream.of(publicAddr, privateAddr))
        .iterator()
        .asScala
        .toVector
      assert(filtered == Vector(publicAddr))
      val rebindOnly = scala.util.Try(
        GuardedInetAddressResolverProvider
          .guard("rebind.example", java.util.stream.Stream.of(privateAddr))
          .iterator()
          .asScala
          .toVector
      )
      assert(rebindOnly.failed.toOption.exists(_.isInstanceOf[java.net.UnknownHostException]))

    test("network target guard resists Turkish locale case-folding bypasses"):
      val previous        = java.util.Locale.getDefault
      val previousDisplay = java.util.Locale.getDefault(java.util.Locale.Category.DISPLAY)
      val previousFormat  = java.util.Locale.getDefault(java.util.Locale.Category.FORMAT)
      try
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
        assert(HttpsUrl.fromString("https://METADATA.GOOGLE.INTERNAL/computeMetadata/v1/").isLeft)
        assert(HttpsUrl.fromString("https://LOCALHOST.LOCALDOMAIN/tool").isLeft)
        assert(HostPlatform.normalizeOs("LINUX") == "linux")
        assert(HostPlatform.normalizeArchitecture("MIPS64") == "mips64")
      finally
        java.util.Locale.setDefault(previous)
        java.util.Locale.setDefault(java.util.Locale.Category.DISPLAY, previousDisplay)
        java.util.Locale.setDefault(java.util.Locale.Category.FORMAT, previousFormat)

    test("network target guard blocks NAT64, 6to4, IPv4-compatible, Teredo, and reserved ranges"):
      val blockedLiterals = Vector(
        "localhost..",
        "240.0.0.1",
        "255.255.255.255",
        "198.18.0.1",
        "198.19.255.254",
        "192.0.0.1",
        "[64:ff9b::169.254.169.254]",
        "[64:ff9b:1::1]",
        "[2002:7f00:0001::1]",
        "[::169.254.169.254]",
        "[::ffff:0:169.254.169.254]",
        "[::ffff:0:0:0]",
        "[2001:0000::1]",
        "[100::1]"
      )
      blockedLiterals.foreach: host =>
        assert(NetworkTargetGuard.validate(host).isLeft)

      // Public IPv6 remains allowed.
      assert(NetworkTargetGuard.validate("[2606:4700:4700::1111]").isRight)

    test("network target guard rejects malformed and non-canonical IP literals statically"):
      val invalidLiterals = Vector(
        "999.999.999.999",
        "0177.0.0.1",
        "0x7f000001",
        "2130706433",
        "127.1",
        "0x7f.0.0.1",
        "[fe80::1%eth0]",
        "[::1::2]"
      )
      invalidLiterals.foreach: host =>
        assert(NetworkTargetGuard.validate(host) == Left("URL host contains an invalid IP address"))
