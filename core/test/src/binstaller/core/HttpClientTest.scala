package binstaller.core

import binstaller.config.Sha256Digest
import utest.*

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import ox.forkCancellable
import ox.unsupervised
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** The JDK HTTP clients: redirect provenance, redirect refusal, body limits, and artifact files. */
object HttpClientTest extends TestSuite with CoreTestSupport:

  val tests: Tests = Tests:
    test("JDK http-text client records direct no-redirect provenance"):
      val response = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/stable.txt",
        responseStatusCode = 200,
        responseBody = ByteArrayInputStream("v1.0.0".getBytes(StandardCharsets.UTF_8))
      )
      val client = JdkHttpTextClient(StaticHttpClient(response), _ => Right(()))

      val result = client.getTextWithProvenance("https://example.invalid/stable.txt")

      result match
        case Right(value) =>
          assert(value.text == "v1.0.0")
          assert(value.provenance.initialUrl == "https://example.invalid/stable.txt")
          assert(value.provenance.finalUrl == "https://example.invalid/stable.txt")
          assert(value.provenance.redirects.isEmpty)
        case Left(error) => abort(s"expected text response, got $error")

    test("JDK http-text client records multiple redirects"):
      val first = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/stable.txt",
        responseStatusCode = 302,
        responseBody = ByteArrayInputStream(Array.emptyByteArray),
        responseHeaders =
          Map("Location" -> Vector("https://cdn.example.invalid/releases/stable.txt"))
      )
      val second = FakeHttpResponse[InputStream](
        responseUri = "https://cdn.example.invalid/releases/stable.txt",
        responseStatusCode = 301,
        responseBody = ByteArrayInputStream(Array.emptyByteArray),
        responseHeaders =
          Map("Location" -> Vector("https://mirror.example.invalid/releases/stable.txt"))
      )
      val finalResponse = FakeHttpResponse[InputStream](
        responseUri = "https://mirror.example.invalid/releases/stable.txt",
        responseStatusCode = 200,
        responseBody = ByteArrayInputStream("v1.0.1".getBytes(StandardCharsets.UTF_8))
      )
      val client =
        JdkHttpTextClient(RoutingHttpClient(first, second, finalResponse), _ => Right(()))

      val result = client.getTextWithProvenance("https://example.invalid/stable.txt")

      result match
        case Right(value) =>
          assert(value.text == "v1.0.1")
          assert(value.provenance.initialUrl == "https://example.invalid/stable.txt")
          assert(value.provenance.finalUrl == "https://mirror.example.invalid/releases/stable.txt")
          assert(value.provenance.redirects.map(_.statusCode) == Vector(302, 301))
          assert(value.provenance.redirects.map(_.from) ==
            Vector(
              "https://example.invalid/stable.txt",
              "https://cdn.example.invalid/releases/stable.txt"
            ))
          assert(value.provenance.redirects.map(_.to) ==
            Vector(
              "https://cdn.example.invalid/releases/stable.txt",
              "https://mirror.example.invalid/releases/stable.txt"
            ))
        case Left(error) => abort(s"expected text response, got $error")

    test("HTTP clients follow a redirect, guarding each hop host and closing the hop body"):
      val hopBody   = CloseTrackingInputStream(Array.emptyByteArray)
      val transport = RoutingHttpClient(
        FakeHttpResponse[InputStream](
          responseUri = "https://example.invalid/stable.txt",
          responseStatusCode = 302,
          responseBody = hopBody,
          responseHeaders = Map("Location" -> Vector("https://cdn.example.invalid/stable.txt"))
        ),
        FakeHttpResponse[InputStream](
          responseUri = "https://cdn.example.invalid/stable.txt",
          responseStatusCode = 200,
          responseBody = ByteArrayInputStream("v1.0.1".getBytes(StandardCharsets.UTF_8))
        )
      )
      var guardedHosts = Vector.empty[String]
      val client       = JdkHttpTextClient(
        transport,
        host =>
          guardedHosts = guardedHosts :+ host
          Right(())
      )

      val result = client.getTextWithProvenance("https://example.invalid/stable.txt")

      assert(result ==
        Right(HttpTextResponse(
          "v1.0.1",
          UrlProvenance(
            "https://example.invalid/stable.txt",
            "https://cdn.example.invalid/stable.txt",
            Vector(UrlRedirectHop(
              "https://example.invalid/stable.txt",
              "https://cdn.example.invalid/stable.txt",
              302
            ))
          )
        )))
      assert(guardedHosts == Vector("example.invalid", "cdn.example.invalid"))
      assert(transport.requestedUrls ==
        Vector("https://example.invalid/stable.txt", "https://cdn.example.invalid/stable.txt"))
      assert(hopBody.isClosed)

    test("HTTP clients reject local redirect targets before following them"):
      val redirect = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/stable.txt",
        responseStatusCode = 302,
        responseBody = ByteArrayInputStream(Array.emptyByteArray),
        responseHeaders = Map("Location" -> Vector("https://169.254.169.254/latest/meta-data"))
      )
      val client = JdkHttpTextClient(StaticHttpClient(redirect), _ => Right(()))

      val result = client.getTextWithProvenance("https://example.invalid/stable.txt")

      assert(result.left.exists(_.message.contains("unsafe redirect target")))

    test("HTTP clients stop following redirects once the budget is exhausted"):
      val body     = CloseTrackingInputStream(Array.emptyByteArray)
      val redirect = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/stable.txt",
        responseStatusCode = 302,
        responseBody = body,
        responseHeaders = Map("Location" -> Vector("https://example.invalid/next.txt"))
      )
      val client = JdkHttpTextClient(StaticHttpClient(redirect), _ => Right(()))

      val result = client.getTextWithProvenance("https://example.invalid/stable.txt")

      assert(result.left.exists(_.message.contains("HTTP redirect limit exceeded (10)")))
      assert(body.isClosed)

    test("HTTP clients fail a redirect that carries no Location header"):
      val body     = CloseTrackingInputStream(Array.emptyByteArray)
      val redirect = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/stable.txt",
        responseStatusCode = 302,
        responseBody = body
      )
      val client = JdkHttpTextClient(StaticHttpClient(redirect), _ => Right(()))

      val result = client.getTextWithProvenance("https://example.invalid/stable.txt")

      assert(result.left.exists(_.message.contains("HTTP 302 redirect is missing Location")))
      assert(body.isClosed)

    test("HTTP clients fail a redirect whose Location header is blank"):
      val body     = CloseTrackingInputStream(Array.emptyByteArray)
      val redirect = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/stable.txt",
        responseStatusCode = 307,
        responseBody = body,
        responseHeaders = Map("Location" -> Vector("   "))
      )
      val client = JdkHttpTextClient(StaticHttpClient(redirect), _ => Right(()))

      val result = client.getTextWithProvenance("https://example.invalid/stable.txt")

      assert(result.left.exists(_.message.contains("HTTP 307 redirect is missing Location")))
      assert(body.isClosed)

    test("HTTP clients fail a redirect whose Location header is malformed"):
      val body     = CloseTrackingInputStream(Array.emptyByteArray)
      val redirect = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/stable.txt",
        responseStatusCode = 301,
        responseBody = body,
        responseHeaders = Map("Location" -> Vector("https://exa mple.invalid/next.txt"))
      )
      val client = JdkHttpTextClient(StaticHttpClient(redirect), _ => Right(()))

      val result = client.getTextWithProvenance("https://example.invalid/stable.txt")

      assert(result.left.exists(_.message.contains("invalid redirect Location")))
      assert(body.isClosed)

    test("HTTP clients fail closed on a rejecting host guard before issuing any request"):
      val transport = StaticHttpClient(FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/stable.txt",
        responseStatusCode = 200,
        responseBody = ByteArrayInputStream("v1.0.0".getBytes(StandardCharsets.UTF_8))
      ))
      val guard: String => Either[String, Unit] = _ => Left("host guard rejected example.invalid")
      val text                                  = JdkHttpTextClient(transport, guard)
      val binary                                = JdkBinaryDownloadClient(
        transport,
        hostGuard = guard,
        artifactFiles = ScopedArtifacts("core-http-guard").files
      )
      val metadata = JdkBinaryMetadataClient(transport, hostGuard = guard)

      assert(text.getTextWithProvenance("https://example.invalid/stable.txt")
        .left.exists(_.message.contains("host guard rejected example.invalid")))
      assert(binary.downloadWithProvenance("https://example.invalid/alpha")
        .left.exists(_.message.contains("host guard rejected example.invalid")))
      assert(metadata.metadata("https://example.invalid/alpha")
        .left.exists(_.message.contains("host guard rejected example.invalid")))
      assert(transport.requestCount == 0)

    test("JDK binary download client records direct no-redirect provenance"):
      val response = FakeHttpResponse[ByteArrayInputStream](
        responseUri = "https://example.invalid/alpha",
        responseStatusCode = 200,
        responseBody = ByteArrayInputStream("alpha".getBytes(StandardCharsets.UTF_8)),
        responseHeaders = Map("Content-Length" -> Vector("5"))
      )
      val client = JdkBinaryDownloadClient(
        StaticHttpClient(response),
        hostGuard = _ => Right(()),
        artifactFiles = ScopedArtifacts("core-http-direct").files
      )

      val result = client.downloadWithProvenance("https://example.invalid/alpha")

      result match
        case Right(value) =>
          assert(String(value.bytes, StandardCharsets.UTF_8) == "alpha")
          assert(value.provenance == UrlProvenance.direct("https://example.invalid/alpha"))
        case Left(error) => abort(s"expected binary response, got $error")

    test("JDK binary download client records redirects and emits final URL progress"):
      val first = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/alpha",
        responseStatusCode = 302,
        responseBody = ByteArrayInputStream(Array.emptyByteArray),
        responseHeaders = Map("Location" -> Vector("https://cdn.example.invalid/alpha"))
      )
      val finalResponse = FakeHttpResponse[InputStream](
        responseUri = "https://cdn.example.invalid/alpha",
        responseStatusCode = 200,
        responseBody = ByteArrayInputStream("alpha".getBytes(StandardCharsets.UTF_8)),
        responseHeaders = Map("Content-Length" -> Vector("5"))
      )
      val progress = RecordingBinaryDownloadProgressObserver()
      val client   = JdkBinaryDownloadClient(
        RoutingHttpClient(first, finalResponse),
        hostGuard = _ => Right(()),
        artifactFiles = ScopedArtifacts("core-http-redirect").files
      )

      val result = client.downloadWithProvenance("https://example.invalid/alpha", progress)

      result match
        case Right(value) =>
          assert(String(value.bytes, StandardCharsets.UTF_8) == "alpha")
          assert(value.provenance.initialUrl == "https://example.invalid/alpha")
          assert(value.provenance.finalUrl == "https://cdn.example.invalid/alpha")
          assert(value.provenance.redirects ==
            Vector(UrlRedirectHop(
              "https://example.invalid/alpha",
              "https://cdn.example.invalid/alpha",
              302
            )))
          assert(progress.urls.distinct == Vector("https://cdn.example.invalid/alpha"))
        case Left(error) => abort(s"expected binary response, got $error")

    test("bounded body writer rejects oversized content length before buffering"):
      val result = BoundedBinaryBodyReader.write(
        "https://example.invalid/alpha",
        ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)),
        ByteArrayOutputStream(),
        Some(11L),
        BinaryDownloadLimits(maxBytes = 10L, bodyTimeout = Duration.ofSeconds(5)),
        BinaryDownloadProgressObserver.none
      )

      assert(result.left.exists(_.message.contains("exceeds max allowed 10 bytes")))

    test("bounded body writer stops downloads that exceed max size without content length"):
      val result = BoundedBinaryBodyReader.write(
        "https://example.invalid/alpha",
        ByteArrayInputStream("oversized-body".getBytes(StandardCharsets.UTF_8)),
        ByteArrayOutputStream(),
        None,
        BinaryDownloadLimits(maxBytes = 4L, bodyTimeout = Duration.ofSeconds(5)),
        BinaryDownloadProgressObserver.none
      )

      assert(result.left.exists(_.message.contains("exceeds max allowed 4 bytes")))

    test("bounded body writer fails when body read exceeds deadline"):
      var now    = 0L
      val result = BoundedBinaryBodyReader.write(
        "https://example.invalid/alpha",
        ByteArrayInputStream("abcdef".getBytes(StandardCharsets.UTF_8)),
        ByteArrayOutputStream(),
        None,
        BinaryDownloadLimits(maxBytes = 1024L, bodyTimeout = Duration.ofNanos(1)),
        BinaryDownloadProgressObserver.none,
        nowNanos = () =>
          now = now + 2L
          now
      )

      assert(result.left.exists(_.message.contains("download body timed out")))

    test("lock inspection and install download report the same digest and size"):
      val bytes = "alpha".getBytes(StandardCharsets.UTF_8)

      val inspected = Sha256.digestStream(ByteArrayInputStream(bytes), maxBytes = 5L)
      val installed = boundedWrite(bytes, maxBytes = 5L)

      assert(inspected.map((digest, size) => digest.value -> size) ==
        Right(Sha256.digest(bytes) -> 5L))
      assert(installed == inspected)

    test("lock inspection and install download report an oversized body with the same message"):
      val bytes = "alpha".getBytes(StandardCharsets.UTF_8)

      val inspected = Sha256.digestStream(ByteArrayInputStream(bytes), maxBytes = 4L)
      val installed = boundedWrite(bytes, maxBytes = 4L)

      assert(inspected == Left("download size 5 exceeds max allowed 4 bytes"))
      assert(installed == inspected)

    test("binary client times out a stalled body and closes it"):
      val artifacts = ScopedArtifacts("core-http-timeout")
      val body      = InterruptibleStalledInputStream()
      val response  = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/alpha",
        responseStatusCode = 200,
        responseBody = body
      )
      val client = JdkBinaryDownloadClient(
        StaticHttpClient(response),
        limits = BinaryDownloadLimits(1024L, Duration.ofMillis(50)),
        hostGuard = _ => Right(()),
        artifactFiles = artifacts.files
      )

      val startedAt = System.nanoTime()
      val result    = client.downloadArtifactWithProvenance("https://example.invalid/alpha")

      assert(result.left.exists(_.message.contains("download body timed out")))
      assert(body.isClosed)
      assert(artifacts.allDiscarded)
      assert(System.nanoTime() - startedAt < Duration.ofSeconds(2).toNanos)

    test("text client times out a stalled body and closes it"):
      val body     = InterruptibleStalledInputStream()
      val response = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/stable.txt",
        responseStatusCode = 200,
        responseBody = body
      )
      val client = JdkHttpTextClient(
        StaticHttpClient(response),
        hostGuard = _ => Right(()),
        bodyTimeout = Duration.ofMillis(50)
      )

      val startedAt = System.nanoTime()
      val result    = client.getText("https://example.invalid/stable.txt")

      assert(result.left.exists(_.message.contains("body timed out")))
      assert(body.isClosed)
      assert(System.nanoTime() - startedAt < Duration.ofSeconds(2).toNanos)

    test("metadata client times out a stalled body and closes it"):
      val body     = InterruptibleStalledInputStream()
      val response = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/alpha",
        responseStatusCode = 200,
        responseBody = body
      )
      val client = JdkBinaryMetadataClient(
        StaticHttpClient(response),
        hostGuard = _ => Right(()),
        limits = BinaryDownloadLimits.default.copy(bodyTimeout = Duration.ofMillis(50))
      )

      val startedAt = System.nanoTime()
      val result    = client.metadata("https://example.invalid/alpha")

      assert(result.left.exists(_.message.contains("body timed out")))
      assert(body.isClosed)
      assert(System.nanoTime() - startedAt < Duration.ofSeconds(2).toNanos)

    test("cancelling a binary body read closes it and discards the temporary file"):
      val artifacts = ScopedArtifacts("core-http-cancel")
      val body      = InterruptibleStalledInputStream()
      val response  = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/alpha",
        responseStatusCode = 200,
        responseBody = body
      )
      val client = JdkBinaryDownloadClient(
        StaticHttpClient(response),
        limits = BinaryDownloadLimits(1024L, Duration.ofSeconds(30)),
        hostGuard = _ => Right(()),
        artifactFiles = artifacts.files
      )

      val cancelled = unsupervised:
        val running = forkCancellable(
          client.downloadArtifactWithProvenance("https://example.invalid/alpha")
        )
        assert(body.awaitRead())
        running.cancel()

      assert(cancelled.left.exists(_.isInstanceOf[InterruptedException]))
      assert(body.isClosed)
      assert(artifacts.allDiscarded)

    test("response close failures remain typed and discard a completed binary artifact"):
      val artifacts = ScopedArtifacts("core-http-close")
      def response  = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/alpha",
        responseStatusCode = 200,
        responseBody = new ByteArrayInputStream("alpha".getBytes(StandardCharsets.UTF_8)):
          override def close(): Unit = throw java.io.IOException("response close failed")
      )
      val binary = JdkBinaryDownloadClient(
        StaticHttpClient(response),
        hostGuard = _ => Right(()),
        artifactFiles = artifacts.files
      )
      val text     = JdkHttpTextClient(StaticHttpClient(response), hostGuard = _ => Right(()))
      val metadata = JdkBinaryMetadataClient(StaticHttpClient(response), hostGuard = _ => Right(()))

      assert(binary.downloadArtifactWithProvenance("https://example.invalid/alpha")
        .left.exists(_.message.contains("response close failed")))
      assert(text.getText("https://example.invalid/alpha")
        .left.exists(_.message.contains("response close failed")))
      assert(metadata.metadata("https://example.invalid/alpha")
        .left.exists(_.message.contains("response close failed")))
      assert(artifacts.allDiscarded)

    test("HTTP failures retain their status when closing a rejected response fails"):
      def response = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/alpha",
        responseStatusCode = 503,
        responseBody = new ByteArrayInputStream(Array.emptyByteArray):
          override def close(): Unit = throw java.io.IOException("response close failed")
      )
      val binary = JdkBinaryDownloadClient(
        StaticHttpClient(response),
        hostGuard = _ => Right(()),
        artifactFiles = ScopedArtifacts("core-http-status").files
      )
      val text     = JdkHttpTextClient(StaticHttpClient(response), hostGuard = _ => Right(()))
      val metadata = JdkBinaryMetadataClient(StaticHttpClient(response), hostGuard = _ => Right(()))

      val failures = Vector(
        binary.downloadArtifactWithProvenance("https://example.invalid/alpha")
          .left.toOption.map(error => error.message -> error.provenance),
        text.getText("https://example.invalid/alpha")
          .left.toOption.map(error => error.message -> error.provenance),
        metadata.metadata("https://example.invalid/alpha")
          .left.toOption.map(error => error.message -> error.provenance)
      )
      assert(failures.forall(_.contains(
        "HTTP 503" -> Some(UrlProvenance.direct("https://example.invalid/alpha"))
      )))

    test("binary client closes the response body when temporary allocation fails"):
      val body     = CloseTrackingInputStream("alpha".getBytes(StandardCharsets.UTF_8))
      val response = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/alpha",
        responseStatusCode = 200,
        responseBody = body
      )
      val missingDirectory = tempDirectory("core-http-allocation").resolve("missing")
      val client           = JdkBinaryDownloadClient(
        StaticHttpClient(response),
        hostGuard = _ => Right(()),
        artifactFiles = DownloadArtifactFiles(missingDirectory, _ => (), () => Instant.now())
      )

      val result = client.downloadArtifactWithProvenance("https://example.invalid/alpha")

      assert(result.left.exists(_.message.contains(missingDirectory.toString)))
      assert(body.isClosed)

    test("download artifact files reclaim stale artifacts and keep young or foreign files"):
      val directory = tempDirectory("core-download-sweep")
      val now       = Instant.parse("2026-01-01T12:00:00Z")

      def aged(name: String, age: Duration): Path = Files.setLastModifiedTime(
        Files.createFile(directory.resolve(name)),
        FileTime.from(now.minus(age))
      )

      val stale   = aged("binstaller-download-stale.artifact", Duration.ofHours(2))
      val young   = aged("binstaller-download-young.artifact", Duration.ofMinutes(59))
      val foreign = aged("another-tool-download.artifact", Duration.ofHours(2))
      val files   = DownloadArtifactFiles(directory, _ => (), () => now)

      val created = files.create()

      assert(!Files.exists(stale))
      assert(Files.exists(young))
      assert(Files.exists(foreign))
      assert(Files.exists(created))

    test("the default download client sweeps and exit-deletes artifacts in the system temp dir"):
      val client = JdkBinaryDownloadClient(StaticHttpClient(FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/alpha",
        responseStatusCode = 200,
        responseBody = ByteArrayInputStream(Array.emptyByteArray)
      )))

      assert(client.artifactFiles.directory == Path.of(System.getProperty("java.io.tmpdir")))
      assert(client.artifactFiles.deleteAtExit eq DownloadArtifactFiles.exitDeletion)

    test("download artifact files register each new artifact for deletion at exit"):
      val directory  = tempDirectory("core-download-exit")
      var registered = Vector.empty[Path]
      val files      = DownloadArtifactFiles(
        directory,
        artifact => registered = registered :+ artifact,
        () => Instant.now()
      )

      val created = files.create()

      assert(registered == Vector(created))
      assert(created.getParent == directory)

    test("malformed or overflowing Content-Length does not throw and closes body"):
      Vector("not-a-number", "999999999999999999999999999999").foreach: badHeader =>
        val body     = CloseTrackingInputStream("alpha".getBytes(StandardCharsets.UTF_8))
        val response = FakeHttpResponse[InputStream](
          responseUri = "https://example.invalid/alpha",
          responseStatusCode = 200,
          responseBody = body,
          responseHeaders = Map("Content-Length" -> Vector(badHeader))
        )
        val client = JdkBinaryDownloadClient(
          StaticHttpClient(response),
          hostGuard = _ => Right(()),
          artifactFiles = ScopedArtifacts("core-http-bad-cl").files
        )

        val result = client.downloadWithProvenance("https://example.invalid/alpha")

        assert(result.exists(res => String(res.bytes, StandardCharsets.UTF_8) == "alpha"))
        assert(body.isClosed)

    test("oversized Content-Length rejects without allocating a temp file and closes body"):
      val body     = CloseTrackingInputStream("alpha".getBytes(StandardCharsets.UTF_8))
      val response = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/alpha",
        responseStatusCode = 200,
        responseBody = body,
        responseHeaders = Map("Content-Length" -> Vector("100"))
      )
      var created = 0
      val files   = DownloadArtifactFiles(
        tempDirectory("core-http-oversized-cl"),
        _ => created += 1,
        () => Instant.now()
      )
      val client = JdkBinaryDownloadClient(
        StaticHttpClient(response),
        limits = BinaryDownloadLimits(maxBytes = 10L, bodyTimeout = Duration.ofSeconds(5)),
        hostGuard = _ => Right(()),
        artifactFiles = files
      )

      val result = client.downloadArtifactWithProvenance("https://example.invalid/alpha")

      assert(result.left.exists(_.message.contains("exceeds max allowed 10 bytes")))
      assert(created == 0)
      assert(body.isClosed)

    test("bounded body writer deadline check is wrap-safe across Long.MaxValue nanoTime rollover"):
      var tick = Long.MaxValue - 5L
      val ok   = BoundedBinaryBodyReader.write(
        "https://example.invalid/alpha",
        ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)),
        ByteArrayOutputStream(),
        None,
        BinaryDownloadLimits(maxBytes = 1024L, bodyTimeout = Duration.ofNanos(20)),
        BinaryDownloadProgressObserver.none,
        nowNanos = () =>
          val current = tick
          tick = tick + 4L
          current
      )
      assert(ok.isRight)

      var slowTick = Long.MaxValue - 5L
      val timedOut = BoundedBinaryBodyReader.write(
        "https://example.invalid/alpha",
        ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)),
        ByteArrayOutputStream(),
        None,
        BinaryDownloadLimits(maxBytes = 1024L, bodyTimeout = Duration.ofNanos(10)),
        BinaryDownloadProgressObserver.none,
        nowNanos = () =>
          val current = slowTick
          slowTick = slowTick + 15L
          current
      )
      assert(timedOut.left.exists(_.message.contains("download body timed out")))

    test("throwing body.close does not mask timeout, size-cap failure, or valid redirect"):
      val artifacts   = ScopedArtifacts("core-http-close-mask")
      val stalledBody = new InterruptibleStalledInputStream:
        override def close(): Unit =
          super.close()
          throw java.io.IOException("close failed after timeout")
      val timeoutClient = JdkBinaryDownloadClient(
        StaticHttpClient(FakeHttpResponse[InputStream](
          responseUri = "https://example.invalid/alpha",
          responseStatusCode = 200,
          responseBody = stalledBody
        )),
        limits = BinaryDownloadLimits(1024L, Duration.ofMillis(50)),
        hostGuard = _ => Right(()),
        artifactFiles = artifacts.files
      )
      assert(timeoutClient.downloadArtifactWithProvenance("https://example.invalid/alpha")
        .left.exists(_.message.contains("download body timed out")))
      assert(stalledBody.isClosed)

      val oversizedBody =
        new ByteArrayInputStream("0123456789abcdef".getBytes(StandardCharsets.UTF_8)):
          override def close(): Unit = throw java.io.IOException("close failed after oversize")
      val sizeClient = JdkBinaryDownloadClient(
        StaticHttpClient(FakeHttpResponse[InputStream](
          responseUri = "https://example.invalid/alpha",
          responseStatusCode = 200,
          responseBody = oversizedBody
        )),
        limits = BinaryDownloadLimits(4L, Duration.ofSeconds(5)),
        hostGuard = _ => Right(()),
        artifactFiles = ScopedArtifacts("core-http-close-size").files
      )
      assert(sizeClient.downloadArtifactWithProvenance("https://example.invalid/alpha")
        .left.exists(_.message.contains("exceeds max allowed 4 bytes")))

      val redirectHop = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/start",
        responseStatusCode = 302,
        responseBody = new ByteArrayInputStream(Array.emptyByteArray):
          override def close(): Unit = throw java.io.IOException("redirect hop close failed")
        ,
        responseHeaders = Map("Location" -> Vector("https://cdn.example.invalid/final"))
      )
      val finalOk = FakeHttpResponse[InputStream](
        responseUri = "https://cdn.example.invalid/final",
        responseStatusCode = 200,
        responseBody = ByteArrayInputStream("ok".getBytes(StandardCharsets.UTF_8))
      )
      val textClient = JdkHttpTextClient(RoutingHttpClient(redirectHop, finalOk), _ => Right(()))
      assert(textClient.getText("https://example.invalid/start") == Right("ok"))

    test(
      "DownloadArtifactFiles cleans up temp file when deleteAtExit throws and deregisters on discard"
    ):
      val dir   = tempDirectory("core-download-shutdown-race")
      val files = DownloadArtifactFiles(
        dir,
        _ => throw IllegalStateException("Shutdown in progress"),
        () => Instant.now()
      )
      val threw = scala.util.Try(files.create()).failed.toOption
      assert(threw.exists(_.isInstanceOf[IllegalStateException]))
      assert(Using.resource(Files.list(dir))(_.iterator().asScala.isEmpty))

      val before   = DownloadArtifactFiles.registeredExitDeletionCount
      val realFile = Files.createTempFile(dir, "binstaller-download-", ".artifact")
      try
        DownloadArtifactFiles.exitDeletion(realFile)
        assert(DownloadArtifactFiles.registeredExitDeletionCount == before + 1)
        BinaryDownloadArtifact(
          realFile,
          UrlProvenance.direct("https://example.invalid/alpha"),
          Sha256Digest.trusted("a" * 64),
          0L
        ).discard()
        assert(DownloadArtifactFiles.registeredExitDeletionCount == before)
        assert(!Files.exists(realFile))
      finally DownloadArtifactFiles.discard(realFile)

    test("JDK metadata and text clients fast-reject oversized Content-Length without reading body"):
      val readCalled = AtomicBoolean(false)
      final class UnreadCloseTrackingStream extends InputStream:
        private val closed       = AtomicBoolean(false)
        def isClosed: Boolean    = closed.get()
        override def read(): Int =
          readCalled.set(true)
          throw IllegalStateException("body should not be read when Content-Length exceeds cap")
        override def read(b: Array[Byte], off: Int, len: Int): Int =
          readCalled.set(true)
          throw IllegalStateException("body should not be read when Content-Length exceeds cap")
        override def close(): Unit = closed.set(true)

      val metadataBody     = UnreadCloseTrackingStream()
      val metadataResponse = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/huge.bin",
        responseStatusCode = 200,
        responseBody = metadataBody,
        responseHeaders =
          Map("Content-Length" -> Vector((BinaryDownloadLimits.default.maxBytes + 1L).toString))
      )
      val metadataClient =
        JdkBinaryMetadataClient(StaticHttpClient(metadataResponse), _ => Right(()))
      metadataClient.metadata("https://example.invalid/huge.bin") match
        case Left(error) =>
          assert(error.message.contains("exceeds max allowed"))
          assert(!readCalled.get())
          assert(metadataBody.isClosed)
        case Right(value) => abort(s"expected metadata size rejection, got $value")

      val textBody     = UnreadCloseTrackingStream()
      val textResponse = FakeHttpResponse[InputStream](
        responseUri = "https://example.invalid/huge.txt",
        responseStatusCode = 200,
        responseBody = textBody,
        responseHeaders = Map("Content-Length" -> Vector((5L * 1024L * 1024L).toString))
      )
      val textClient = JdkHttpTextClient(StaticHttpClient(textResponse), _ => Right(()))
      textClient.getTextWithProvenance("https://example.invalid/huge.txt") match
        case Left(error) =>
          assert(error.message.contains("exceeds max allowed"))
          assert(!readCalled.get())
          assert(textBody.isClosed)
        case Right(value) => abort(s"expected text size rejection, got $value")

    test(
      "BinaryDownloadLimits.validated and HTTP body timeout edge cases never throw unchecked exceptions"
    ):
      assert(BinaryDownloadLimits.validated(0L, Duration.ofSeconds(1)).isLeft)
      assert(BinaryDownloadLimits.validated(10L, null).isLeft)
      assert(BinaryDownloadLimits.validated(10L, Duration.ZERO).isLeft)
      assert(BinaryDownloadLimits.validated(10L, Duration.ofSeconds(-1)).isLeft)
      assert(BinaryDownloadLimits.validated(10L, Duration.ofSeconds(Long.MaxValue)).isLeft)
      assert(BinaryDownloadLimits.validated(10L, Duration.ofSeconds(1)).isRight)

      // Null bodyTimeout returns typed Left without NPE, client allocation, or sending a request.
      val nullBody = CloseTrackingInputStream("ok".getBytes(StandardCharsets.UTF_8))
      val nullHttp =
        StaticHttpClient(FakeHttpResponse[InputStream]("https://example.invalid/a", 200, nullBody))
      val nullClient = JdkBinaryDownloadClient(
        nullHttp,
        limits = BinaryDownloadLimits(1024L, null),
        hostGuard = _ => Right(())
      )
      assert(nullClient.downloadArtifactWithProvenance("https://example.invalid/a").isLeft)
      assert(nullHttp.requestCount == 0)
      assert(!nullBody.isClosed)

      // Zero and negative timeouts fail fast with zero HTTP sends, allocations, or temp files.
      Vector(Duration.ZERO, Duration.ofMillis(-10)).foreach: badTimeout =>
        var created = 0
        val files   = DownloadArtifactFiles(
          tempDirectory("core-http-nonpos-timeout"),
          _ => created += 1,
          () => Instant.now()
        )
        val body = CloseTrackingInputStream("ok".getBytes(StandardCharsets.UTF_8))
        val http =
          StaticHttpClient(FakeHttpResponse[InputStream]("https://example.invalid/a", 200, body))
        val client = JdkBinaryDownloadClient(
          http,
          limits = BinaryDownloadLimits(1024L, badTimeout),
          hostGuard = _ => Right(()),
          artifactFiles = files
        )
        assert(client.downloadArtifactWithProvenance(
          "https://example.invalid/a"
        ).left.exists(_.message.contains("timed out")))
        assert(http.requestCount == 0)
        assert(!body.isClosed)
        assert(created == 0)

      // Overflowing Duration (>292 years) clamps cleanly without ArithmeticException.
      val hugeArtifacts = ScopedArtifacts("core-http-huge-timeout")
      val hugeClient    = JdkBinaryDownloadClient(
        StaticHttpClient(FakeHttpResponse[InputStream](
          "https://example.invalid/a",
          200,
          ByteArrayInputStream("ok".getBytes(StandardCharsets.UTF_8))
        )),
        limits = BinaryDownloadLimits(1024L, Duration.ofSeconds(Long.MaxValue)),
        hostGuard = _ => Right(()),
        artifactFiles = hugeArtifacts.files
      )
      val hugeRes = hugeClient.downloadArtifactWithProvenance("https://example.invalid/a")
      try assert(hugeRes.isRight)
      finally hugeRes.foreach(_.discard())
      assert(hugeArtifacts.allDiscarded)

    test(
      "RuntimeHttpBody.readWithDeadline unblocks non-interruptible InputStream on timeout and cancellation"
    ):
      class NonInterruptibleBlockingStream extends InputStream:
        private val closed       = CountDownLatch(1)
        private val reading      = CountDownLatch(1)
        def awaitRead(): Boolean = reading.await(2, TimeUnit.SECONDS)
        def isClosed: Boolean    = closed.getCount == 0L
        override def read(): Int =
          reading.countDown()
          while closed.getCount > 0L do
            try closed.await()
            catch case _: InterruptedException => ()
          throw new java.io.IOException("stream closed")
        override def close(): Unit = closed.countDown()

      // 1) Timeout closes stream and returns Left promptly.
      val timeoutStream = NonInterruptibleBlockingStream()
      val t0            = System.nanoTime()
      val timeoutRes    = RuntimeHttpBody.readWithDeadline(
        timeoutStream,
        Duration.ofMillis(50),
        "timed-out"
      ): input =>
        val _ = input.read()
        Right("unexpected")
      assert(timeoutRes == Left("timed-out"))
      assert(timeoutStream.isClosed)
      assert(System.nanoTime() - t0 < Duration.ofSeconds(2).toNanos)

      // 2) Parent cancellation closes stream and returns promptly.
      val cancelStream = NonInterruptibleBlockingStream()
      val t1           = System.nanoTime()
      val cancelled    = unsupervised:
        val running = forkCancellable:
          RuntimeHttpBody.readWithDeadline(
            cancelStream,
            Duration.ofSeconds(30),
            "timed-out"
          ): input =>
            val _ = input.read()
            Right("unexpected")
        assert(cancelStream.awaitRead())
        running.cancel()
      assert(cancelled.left.exists(_.isInstanceOf[InterruptedException]))
      assert(cancelStream.isClosed)
      assert(System.nanoTime() - t1 < Duration.ofSeconds(2).toNanos)

    test("BinaryDownloadProgress.Finished is not emitted when body.close() throws"):
      val artifacts        = ScopedArtifacts("core-http-close-no-finished")
      val failingCloseBody = new ByteArrayInputStream("payload".getBytes(StandardCharsets.UTF_8)):
        override def close(): Unit = throw new java.io.IOException("truncated stream")
      val observed = scala.collection.mutable.ArrayBuffer.empty[BinaryDownloadProgress]
      val observer: BinaryDownloadProgressObserver = event => observed.append(event)
      val client                                   = JdkBinaryDownloadClient(
        StaticHttpClient(FakeHttpResponse[InputStream](
          "https://example.invalid/alpha",
          200,
          failingCloseBody
        )),
        limits = BinaryDownloadLimits(1024L, Duration.ofSeconds(5)),
        hostGuard = _ => Right(()),
        artifactFiles = artifacts.files
      )
      val res = client.downloadArtifactWithProvenance("https://example.invalid/alpha", observer)
      assert(res.left.exists(_.message.contains("truncated stream")))
      assert(artifacts.allDiscarded)
      assert(!observed.exists(_.isInstanceOf[BinaryDownloadProgress.Finished]))

    test("RuntimeHttpClient preserves redirect UrlProvenance on post-redirect failures"):
      val hop1Url          = "https://example.invalid/start"
      val hop2Url          = "https://cdn.example.invalid/asset"
      val redirectResponse = FakeHttpResponse[InputStream](
        hop1Url,
        302,
        ByteArrayInputStream(Array.emptyByteArray),
        Map("Location" -> Vector(hop2Url))
      )

      // 1) Hop-2 hostGuard rejection preserves redirect provenance.
      val hostBlockedClient = JdkBinaryDownloadClient(
        RoutingHttpClient(redirectResponse),
        hostGuard =
          host => if host == "cdn.example.invalid" then Left("blocked private host") else Right(())
      )
      val hostBlocked = hostBlockedClient.downloadArtifactWithProvenance(hop1Url)
      assert(hostBlocked.left.exists: err =>
        err.message.contains("blocked private host") &&
          err.provenance.exists(p =>
            p.initialUrl == hop1Url && p.finalUrl == hop2Url && p.redirects.size == 1
          ))

      // 2) Hop-2 unsafe redirect preserves redirect provenance.
      val unsafeHop2 = FakeHttpResponse[InputStream](
        hop2Url,
        302,
        ByteArrayInputStream(Array.emptyByteArray),
        Map("Location" -> Vector("http://insecure.example.invalid/file"))
      )
      val unsafeClient = JdkBinaryDownloadClient(
        RoutingHttpClient(redirectResponse, unsafeHop2),
        hostGuard = _ => Right(())
      )
      val unsafeRes = unsafeClient.downloadArtifactWithProvenance(hop1Url)
      assert(unsafeRes.left.exists: err =>
        err.message.contains("unsafe redirect target") &&
          err.provenance.exists(p => p.finalUrl == hop2Url && p.redirects.size == 1))

      // 3) Hop-2 transport exception preserves redirect provenance (RoutingHttpClient throws
      // IOException on unmapped hop2Url).
      val transportClient = JdkBinaryDownloadClient(
        RoutingHttpClient(redirectResponse),
        hostGuard = _ => Right(())
      )
      val transportRes = transportClient.downloadArtifactWithProvenance(hop1Url)
      assert(transportRes.left.exists: err =>
        err.message.contains("unexpected request") &&
          err.provenance.exists(p => p.finalUrl == hop2Url && p.redirects.size == 1))

    test("JdkBinaryMetadataClient enforces custom BinaryDownloadLimits"):
      val response = FakeHttpResponse[InputStream](
        "https://example.invalid/alpha",
        200,
        ByteArrayInputStream("0123456789abcdef".getBytes(StandardCharsets.UTF_8))
      )
      val tight = JdkBinaryMetadataClient(
        StaticHttpClient(response),
        hostGuard = _ => Right(()),
        limits = BinaryDownloadLimits(maxBytes = 8L, bodyTimeout = Duration.ofSeconds(5))
      )
      assert(tight.metadata(
        "https://example.invalid/alpha"
      ).left.exists(_.message.contains("exceeds max allowed 8 bytes")))

    test(
      "DownloadArtifactFiles.ExitDeletionRegistry serializes concurrent hook installation and propagates failures"
    ):
      val entered   = CountDownLatch(1)
      val release   = CountDownLatch(1)
      val hookCalls = java.util.concurrent.atomic.AtomicInteger(0)
      val registry  = DownloadArtifactFiles.ExitDeletionRegistry: _ =>
        val call = hookCalls.incrementAndGet()
        if call == 1 then
          entered.countDown()
          assert(release.await(2, TimeUnit.SECONDS))
        throw new IllegalStateException("Shutdown in progress")

      val p1            = Path.of("/tmp/fake-artifact-1")
      val p2            = Path.of("/tmp/fake-artifact-2")
      val secondStarted = CountDownLatch(1)
      Using.resource(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()): executor =>
        try
          val f1 = executor.submit(() => scala.util.Try(registry.register(p1)))
          assert(entered.await(2, TimeUnit.SECONDS))
          val f2 = executor.submit(() =>
            secondStarted.countDown()
            scala.util.Try(registry.register(p2))
          )
          // Second caller must wait until first hook attempt completes, never bypassing registration.
          assert(secondStarted.await(2, TimeUnit.SECONDS))
          Thread.sleep(50L)
          assert(!f2.isDone)
          release.countDown()
          assert(
            f1.get(
              2,
              TimeUnit.SECONDS
            ).failed.toOption.exists(_.isInstanceOf[IllegalStateException])
          )
          assert(
            f2.get(
              2,
              TimeUnit.SECONDS
            ).failed.toOption.exists(_.isInstanceOf[IllegalStateException])
          )
          assert(hookCalls.get() == 2)
          assert(registry.registeredCount == 0)
        finally release.countDown()

    test("BoundedBinaryBodyReader coalesces Advanced progress events by byte and time thresholds"):
      // 40 chunks of 16 KiB = 640 KiB total. With constant clock, only chunk 1 (immediate),
      // chunk 17 (+256 KiB), and chunk 33 (+512 KiB) should emit Advanced.
      val chunkSize   = 16 * 1024
      val chunkCount  = 40
      val chunkStream = new InputStream:
        private var remainingChunks                                = chunkCount
        override def read(): Int                                   = -1
        override def read(b: Array[Byte], off: Int, len: Int): Int =
          if remainingChunks <= 0 then -1
          else
            remainingChunks -= 1
            val toWrite = math.min(len, chunkSize)
            java.util.Arrays.fill(b, off, off + toWrite, 'x'.toByte)
            toWrite
      val events = scala.collection.mutable.ArrayBuffer.empty[BinaryDownloadProgress]
      var now    = 1_000_000_000L
      val res    = BoundedBinaryBodyReader.write(
        "https://example.invalid/large",
        chunkStream,
        ByteArrayOutputStream(),
        Some((chunkSize * chunkCount).toLong),
        BinaryDownloadLimits(maxBytes = 2L * 1024L * 1024L, bodyTimeout = Duration.ofSeconds(30)),
        event => { val _ = events += event },
        nowNanos = () => now
      )
      assert(res.isRight)
      val advanced = events.collect { case a: BinaryDownloadProgress.Advanced => a.downloadedBytes }
      assert(events.headOption.exists(_.isInstanceOf[BinaryDownloadProgress.Started]))
      assert(events.lastOption.exists(_.isInstanceOf[BinaryDownloadProgress.Finished]))
      assert(advanced == Vector(
        chunkSize.toLong,
        chunkSize.toLong + 256L * 1024L,
        chunkSize.toLong + 512L * 1024L
      ))

      // When >= 50 ms elapses between tiny chunks, coalescing also emits by time.
      val tinyStream = new InputStream:
        private var remaining                                      = 3
        override def read(): Int                                   = -1
        override def read(b: Array[Byte], off: Int, len: Int): Int =
          if remaining <= 0 then -1
          else
            remaining -= 1
            b(off) = 'a'.toByte
            1
      val timedEvents = scala.collection.mutable.ArrayBuffer.empty[BinaryDownloadProgress]
      val stepNanos   = Duration.ofMillis(60).toNanos
      val timedRes    = BoundedBinaryBodyReader.write(
        "https://example.invalid/slow",
        tinyStream,
        ByteArrayOutputStream(),
        Some(3L),
        BinaryDownloadLimits(maxBytes = 1024L, bodyTimeout = Duration.ofSeconds(30)),
        event => { val _ = timedEvents += event },
        nowNanos = () =>
          now += stepNanos
          now
      )
      assert(timedRes.isRight)
      assert(timedEvents.collect { case a: BinaryDownloadProgress.Advanced => a.downloadedBytes } ==
        Vector(1L, 2L, 3L))

    test("JdkBinaryDownloadClient strips signed CDN redirect query tokens from progress events"):
      val initialUrl = "https://example.invalid/release/alpha"
      val signedUrl  =
        "https://objects.example.invalid/alpha.bin?X-Amz-Signature=secret-sig&sig=sas-tok"
      val redirectResponse = FakeHttpResponse[InputStream](
        initialUrl,
        302,
        ByteArrayInputStream(Array.emptyByteArray),
        Map("Location" -> Vector(signedUrl))
      )
      val payloadResponse = FakeHttpResponse[InputStream](
        signedUrl,
        200,
        ByteArrayInputStream("payload".getBytes(StandardCharsets.UTF_8)),
        Map("Content-Length" -> Vector("7"))
      )
      val artifacts = ScopedArtifacts("http-progress-strip-query")
      val client    = JdkBinaryDownloadClient(
        RoutingHttpClient(redirectResponse, payloadResponse),
        BinaryDownloadLimits.default,
        hostGuard = _ => Right(()),
        artifactFiles = artifacts.files
      )
      val events = scala.collection.mutable.ArrayBuffer.empty[BinaryDownloadProgress]
      val res    = client.downloadArtifactWithProvenance(
        initialUrl,
        progress => { val _ = events += progress }
      )
      res match
        case Right(artifact) =>
          try
            assert(events.nonEmpty)
            val urls = events.map:
              case BinaryDownloadProgress.Started(u, _)     => u
              case BinaryDownloadProgress.Advanced(u, _, _) => u
              case BinaryDownloadProgress.Finished(u, _, _) => u
            assert(urls.forall(_ == "https://objects.example.invalid/alpha.bin"))
            assert(!urls.exists(_.contains("X-Amz-Signature")))
            assert(!urls.exists(_.contains("sas-tok")))
          finally artifact.close()
        case Left(error) => abort(s"expected successful download, got $error")

    test(
      "BinaryInstaller.use and DirectBinaryInstaller.useDefault lazily allocate HttpClient and fail closed after scope exit"
    ):
      val tempRoot = tempDirectory("http-lazy-managed")
      val yaml     = s"""apiVersion: binstaller.io/v1alpha1
                        |kind: BinaryDistributionProfile
                        |metadata:
                        |  name: offline-lazy
                        |spec:
                        |  policy:
                        |    appsDir: "$tempRoot/apps"
                        |  vars: {}
                        |  versions:
                        |    alpha: "1.0.0"
                        |  plan:
                        |    - name: alpha
                        |      kind: binary-tool
                        |      spec:
                        |        versionRef: alpha
                        |        installDir: "$tempRoot/apps/alpha"
                        |        download:
                        |          url: https://example.invalid/alpha
                        |          filename: alpha
                        |          checksum:
                        |            algorithm: sha256
                        |            value: ${"a" * 64}
                        |        executables:
                        |          - path: bin/alpha
                        |""".stripMargin
      val allocations  = java.util.concurrent.atomic.AtomicInteger(0)
      val customConfig = BinaryInstallerConfig.default
        .withResolutionOptions(ResolutionOptions(Map.empty, HostPlatform("linux", "amd64")))
        .withDownloadLimits(BinaryDownloadLimits(
          maxBytes = 1024L,
          bodyTimeout = Duration.ofSeconds(5)
        ))
      assert(customConfig.downloadLimits.maxBytes == 1024L)
      assert(BinaryInstallerConfig.default.downloadLimits == BinaryDownloadLimits.default)

      val planned = BinaryInstaller.useWithHttpClientFactory(
        customConfig,
        () =>
          val _ = allocations.incrementAndGet()
          StaticHttpClient(FakeHttpResponse[InputStream](
            "https://example.invalid/unused",
            200,
            ByteArrayInputStream(Array.emptyByteArray)
          ))
      ): installer =>
        installer.plan(PlanRequest(ProfileInput.Yaml(yaml)))
      assert(planned.isRight)
      assert(allocations.get() == 0)

      // Post-scope use of a retained LazyManagedHttpClient fails closed as a typed Left.
      val managed = LazyManagedHttpClient(() =>
        val _ = allocations.incrementAndGet()
        StaticHttpClient(FakeHttpResponse[InputStream](
          "https://example.invalid/alpha",
          200,
          ByteArrayInputStream("ok".getBytes(StandardCharsets.UTF_8))
        ))
      )
      assert(!managed.isInitialized)
      managed.close()
      assert(allocations.get() == 0)
      val postCloseClient = JdkHttpTextClient.lazyClient(
        () => managed.acquire(),
        hostGuard = _ => Right(())
      )
      val postCloseResult = postCloseClient.getTextWithProvenance("https://example.invalid/alpha")
      assert(postCloseResult.left.exists(_.message.contains("HTTP client scope has been closed")))
      assert(allocations.get() == 0)

      // DirectBinaryInstaller.useWithHttpClientFactory also allocates zero HttpClients when unused.
      val directResult = DirectBinaryInstaller.useWithHttpClientFactory(
        SudoCredentialProvider.unavailable,
        () =>
          val _ = allocations.incrementAndGet()
          RuntimeHttpClient.create()
      ): _ =>
        "unused"
      assert(directResult == "unused")
      assert(allocations.get() == 0)

    test(
      "RuntimeHttpClient enforces a cumulative redirect deadline across hops instead of resetting per hop"
    ):
      val hop1      = "https://example.invalid/hop1"
      val hop2      = "https://example.invalid/hop2"
      val hop3      = "https://example.invalid/hop3"
      val redirect1 = FakeHttpResponse[InputStream](
        hop1,
        302,
        ByteArrayInputStream(Array.emptyByteArray),
        Map("Location" -> Vector(hop2))
      )
      val redirect2 = FakeHttpResponse[InputStream](
        hop2,
        302,
        ByteArrayInputStream(Array.emptyByteArray),
        Map("Location" -> Vector(hop3))
      )
      val finalOk = FakeHttpResponse[InputStream](
        hop3,
        200,
        ByteArrayInputStream("done".getBytes(StandardCharsets.UTF_8))
      )
      var nowNanos              = 1_000_000_000L
      val tickNanos: () => Long = () =>
        val current = nowNanos
        // Advance 300ms on each clock query so two hops exceed a 500ms cumulative deadline.
        nowNanos += Duration.ofMillis(300).toNanos
        current
      val result = RuntimeHttpClient.withSuccessfulStream[String, String](
        () => RoutingHttpClient(redirect1, redirect2, finalOk),
        hop1,
        hostGuard = _ => Right(()),
        error = (message, _) => message,
        timeout = Duration.ofMillis(500),
        nanoTime = tickNanos
      )(_ => Right("ok"))
      assert(result == Left("HTTP request timed out after 500ms"))

    test(
      "RuntimeHttpBody keeps onTimeout lazy on happy paths and formats sub-second timeouts accurately"
    ):
      var timeoutEvaluations = 0
      val response           = FakeHttpResponse[InputStream](
        "https://example.invalid/alpha",
        200,
        ByteArrayInputStream("ok".getBytes(StandardCharsets.UTF_8))
      )
      val ok = RuntimeHttpBody.readBoundedWithDeadline[String, String](
        response,
        maxBytes = 1024L,
        bodyTimeout = Duration.ofMillis(500),
        onOversized = n => s"oversized $n",
        onTimeout = {
          timeoutEvaluations += 1
          "timed out"
        },
        onFailure = _.getMessage
      )((in, _) => Right(String(in.readAllBytes(), StandardCharsets.UTF_8)))
      assert(ok == Right("ok"))
      assert(timeoutEvaluations == 0)

      assert(TimeoutDuration.format(Duration.ofSeconds(30)) == "30s")
      assert(TimeoutDuration.format(Duration.ofMinutes(30)) == "1800s")
      assert(TimeoutDuration.format(Duration.ofMillis(500)) == "500ms")
      assert(TimeoutDuration.format(Duration.ofMillis(1500)) == "1500ms")
      assert(TimeoutDuration.format(Duration.ofNanos(250)) == "250ns")
      assert(TimeoutDuration.format(Duration.ZERO) == "0s")
      assert(
        TimeoutDuration.format(Duration.ofSeconds(Long.MaxValue, 1)) ==
          s"${Long.MaxValue}s"
      )
      assert(TimeoutDuration.clampPositiveNanos(null) == 0L)
      assert(TimeoutDuration.clampPositiveNanos(Duration.ZERO) == 0L)
      assert(TimeoutDuration.clampPositiveNanos(Duration.ofSeconds(-1)) == 0L)
      assert(TimeoutDuration.clampPositiveNanos(Duration.ofSeconds(Long.MaxValue)) == Long.MaxValue)

    test(
      "lazy HTTP client factories defer HttpClient allocation until URL and host guards succeed"
    ):
      val allocations = java.util.concurrent.atomic.AtomicInteger(0)
      val provider    = () =>
        val _ = allocations.incrementAndGet()
        StaticHttpClient(FakeHttpResponse[InputStream](
          "https://example.invalid/unused",
          200,
          ByteArrayInputStream(Array.emptyByteArray)
        ))
      val blockedHostGuard: String => Either[String, Unit] = host =>
        if host == "localhost" then Left("refused private host: localhost") else Right(())

      val textClient = JdkHttpTextClient.lazyClient(provider, hostGuard = blockedHostGuard)
      val metaClient = JdkBinaryMetadataClient.lazyClient(provider, hostGuard = blockedHostGuard)
      val dlClient   = JdkBinaryDownloadClient.lazyClient(provider, hostGuard = blockedHostGuard)

      for badUrl <- Vector(null, "http://example.invalid/a", "not a url", "https://localhost/a") do
        assert(textClient.getTextWithProvenance(badUrl).isLeft)
        assert(metaClient.metadata(badUrl).isLeft)
        assert(dlClient.downloadArtifactWithProvenance(badUrl).isLeft)

      assert(allocations.get() == 0)

    test("DownloadArtifactFiles throttles stale sweeps per instance until staleAfter elapses"):
      val directory = tempDirectory("core-download-throttle")
      var clock     = Instant.parse("2026-01-01T12:00:00Z")

      def createStale(name: String): Path = Files.setLastModifiedTime(
        Files.createFile(directory.resolve(name)),
        FileTime.from(clock.minus(Duration.ofHours(2)))
      )

      val firstStale = createStale("binstaller-download-stale-1.artifact")
      val files      = DownloadArtifactFiles(directory, _ => (), () => clock)
      val _          = files.create()
      assert(!Files.exists(firstStale))

      // A stale file appearing within the same staleAfter window is NOT swept on immediate create().
      val secondStale = createStale("binstaller-download-stale-2.artifact")
      clock = clock.plus(Duration.ofMinutes(10))
      val _ = files.create()
      assert(Files.exists(secondStale))

      // Once clock advances >= staleAfter from the first sweep, the next create() sweeps again.
      clock = Instant.parse("2026-01-01T13:00:00Z")
      val _ = files.create()
      assert(!Files.exists(secondStale))

    test(
      "HTTP clients validate limits and timeouts before instantiating HttpClient or invoking hostGuard"
    ):
      val allocations                                 = java.util.concurrent.atomic.AtomicInteger(0)
      val hostChecks                                  = java.util.concurrent.atomic.AtomicInteger(0)
      val neverClient: () => java.net.http.HttpClient = () =>
        val _ = allocations.incrementAndGet()
        throw new java.lang.AssertionError("HttpClient must not be allocated on invalid limits")
      val neverHostGuard: String => Either[String, Unit] = _ =>
        val _ = hostChecks.incrementAndGet()
        throw new java.lang.AssertionError("hostGuard must not be called on invalid limits")

      Vector(
        null,
        BinaryDownloadLimits(0L, Duration.ofSeconds(1)),
        BinaryDownloadLimits(10L, null),
        BinaryDownloadLimits(10L, Duration.ZERO),
        BinaryDownloadLimits(10L, Duration.ofMillis(-10))
      )
        .foreach: badLimits =>
          val dl = JdkBinaryDownloadClient.lazyClient(
            neverClient,
            limits = badLimits,
            hostGuard = neverHostGuard
          )
          assert(dl.downloadArtifactWithProvenance("https://example.invalid/a").isLeft)
          val meta = JdkBinaryMetadataClient.lazyClient(
            neverClient,
            hostGuard = neverHostGuard,
            limits = badLimits
          )
          assert(meta.metadata("https://example.invalid/a").isLeft)

      val text = JdkHttpTextClient.lazyClient(
        neverClient,
        hostGuard = neverHostGuard,
        bodyTimeout = null
      )
      assert(text.getTextWithProvenance("https://example.invalid/a") ==
        Left(HttpTextError(
          "https://example.invalid/a",
          "text response body timeout must not be null",
          None
        )))
      Vector(Duration.ZERO, Duration.ofMillis(-10)).foreach: badTimeout =>
        val badText = JdkHttpTextClient.lazyClient(
          neverClient,
          hostGuard = neverHostGuard,
          bodyTimeout = badTimeout
        )
        assert(
          badText.getTextWithProvenance("https://example.invalid/a")
            .left.exists(_.message.contains("timed out"))
        )
      assert(allocations.get() == 0)
      assert(hostChecks.get() == 0)

    test(
      "RedirectSession.follow fails fast without sending HTTP request when hostGuard DNS exhausts deadline"
    ):
      var nowNanos    = 1_000_000_000L
      val clientCalls = java.util.concurrent.atomic.AtomicInteger(0)
      val result      = RuntimeHttpClient.withSuccessfulStream[String, String](
        clientProvider = () =>
          val _ = clientCalls.incrementAndGet()
          throw new java.lang.AssertionError(
            "clientProvider must not run after DNS exhausts deadline"
          )
        ,
        url = "https://example.invalid/slow-dns",
        hostGuard = _ =>
          // Simulate DNS resolution consuming 2 seconds against a 500ms cumulative budget.
          nowNanos += Duration.ofSeconds(2).toNanos
          Right(())
        ,
        error = (message, _) => message,
        timeout = Duration.ofMillis(500),
        nanoTime = () => nowNanos
      )(_ => Right("unexpected"))
      assert(result.left.exists(_.contains("timed out")))
      assert(clientCalls.get() == 0)

    test(
      "LazyManagedHttpClient.close bounds graceful shutdown and falls back to shutdownNow on stall or interrupt"
    ):
      class StallingHttpClient(awaitBehavior: Duration => Boolean) extends java.net.http.HttpClient:
        val shutdownCalls    = java.util.concurrent.atomic.AtomicInteger(0)
        val shutdownNowCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val awaitTimeoutSeen = new java.util.concurrent.atomic.AtomicReference[Duration](null)

        override def shutdown(): Unit =
          val _ = shutdownCalls.incrementAndGet()

        override def shutdownNow(): Unit =
          val _ = shutdownNowCalls.incrementAndGet()

        override def awaitTermination(duration: Duration): Boolean =
          awaitTimeoutSeen.set(duration)
          awaitBehavior(duration)

        override def cookieHandler(): java.util.Optional[java.net.CookieHandler] =
          java.util.Optional.empty()
        override def connectTimeout(): java.util.Optional[Duration] = java.util.Optional.empty()
        override def followRedirects(): java.net.http.HttpClient.Redirect =
          java.net.http.HttpClient.Redirect.NEVER
        override def proxy(): java.util.Optional[java.net.ProxySelector] =
          java.util.Optional.empty()
        override def sslContext(): javax.net.ssl.SSLContext = javax.net.ssl.SSLContext.getDefault
        override def sslParameters(): javax.net.ssl.SSLParameters = javax.net.ssl.SSLParameters()
        override def authenticator(): java.util.Optional[java.net.Authenticator] =
          java.util.Optional.empty()
        override def version(): java.net.http.HttpClient.Version =
          java.net.http.HttpClient.Version.HTTP_1_1
        override def executor(): java.util.Optional[java.util.concurrent.Executor] =
          java.util.Optional.empty()
        override def send[A](
            request: java.net.http.HttpRequest,
            handler: java.net.http.HttpResponse.BodyHandler[A]
        ): java.net.http.HttpResponse[A] = throw new UnsupportedOperationException()
        override def sendAsync[A](
            request: java.net.http.HttpRequest,
            handler: java.net.http.HttpResponse.BodyHandler[A]
        ): java.util.concurrent.CompletableFuture[java.net.http.HttpResponse[A]] =
          throw new UnsupportedOperationException()
        override def sendAsync[A](
            request: java.net.http.HttpRequest,
            handler: java.net.http.HttpResponse.BodyHandler[A],
            push: java.net.http.HttpResponse.PushPromiseHandler[A]
        ): java.util.concurrent.CompletableFuture[java.net.http.HttpResponse[A]] =
          throw new UnsupportedOperationException()

      // 1) Stalled peer (awaitTermination returns false) falls back to shutdownNow().
      val stalled = StallingHttpClient(_ => false)
      val grace   = Duration.ofMillis(15)
      val managed = LazyManagedHttpClient(() => stalled, closeGraceTimeout = grace)
      val _       = managed.acquire()
      managed.close()
      assert(stalled.shutdownCalls.get() == 1)
      assert(stalled.awaitTimeoutSeen.get() == grace)
      assert(stalled.shutdownNowCalls.get() == 1)

      // 2) InterruptedException during awaitTermination restores interrupt status and calls shutdownNow().
      val interruptedClient = StallingHttpClient(_ => throw new InterruptedException("closing"))
      val managedInt = LazyManagedHttpClient(() => interruptedClient, closeGraceTimeout = grace)
      val _          = managedInt.acquire()
      try
        managedInt.close()
        assert(Thread.currentThread().isInterrupted)
        assert(interruptedClient.shutdownNowCalls.get() == 1)
      finally
        val _ = Thread.interrupted()

    test(
      "binary and text HTTP body read loops stop promptly on thread interruption even for non-closing streams"
    ):
      // A stream that ignores close() and produces endless bytes without throwing on interrupt
      // (LockSupport.parkNanos returns immediately on interrupt while preserving the interrupt
      // flag, faithfully modeling buffered non-interruptible streams).
      class NonClosingInfiniteStream extends InputStream:
        private val firstRead         = CountDownLatch(1)
        private val reads             = AtomicInteger(0)
        def readCount: Int            = reads.get()
        def awaitFirstRead(): Boolean = firstRead.await(5, TimeUnit.SECONDS)
        override def read(): Int      =
          val _ = reads.incrementAndGet()
          firstRead.countDown()
          LockSupport.parkNanos(5_000_000L)
          'a'.toInt
        override def read(b: Array[Byte], off: Int, len: Int): Int =
          val _ = reads.incrementAndGet()
          firstRead.countDown()
          val count = len.min(1024)
          java.util.Arrays.fill(b, off, off + count, 'a'.toByte)
          LockSupport.parkNanos(5_000_000L)
          count
        override def close(): Unit = ()

      // 1) Binary download timeout cancellation stops promptly well below the 512 MiB cap.
      val dlStream    = NonClosingInfiniteStream()
      val dlArtifacts = ScopedArtifacts("core-http-nonclosing-dl")
      val dlClient    = JdkBinaryDownloadClient(
        StaticHttpClient(FakeHttpResponse[InputStream](
          "https://example.invalid/infinite-bin",
          200,
          dlStream
        )),
        limits = BinaryDownloadLimits(512L * 1024L * 1024L, Duration.ofMillis(50)),
        hostGuard = _ => Right(()),
        artifactFiles = dlArtifacts.files
      )
      val dlStart = System.nanoTime()
      val dlRes   = dlClient.downloadArtifactWithProvenance("https://example.invalid/infinite-bin")
      val dlMs    = Duration.ofNanos(System.nanoTime() - dlStart).toMillis
      assert(dlRes.left.exists(_.message.contains("timed out")))
      assert(dlMs < 5000L)
      assert(dlStream.readCount > 0 && dlStream.readCount < 500)
      assert(dlArtifacts.allDiscarded)

      // 2) External thread interruption with a long body timeout exercises the cooperative
      // `Thread.currentThread().isInterrupted` loop check in BoundedBinaryBodyReader (without
      // `isPastDeadline` masking it); removing the check spins to the 4 MiB cap (4097 reads).
      val dlIntStream    = NonClosingInfiniteStream()
      val dlIntArtifacts = ScopedArtifacts("core-http-nonclosing-dl-interrupt")
      val dlIntClient    = JdkBinaryDownloadClient(
        StaticHttpClient(FakeHttpResponse[InputStream](
          "https://example.invalid/infinite-bin-int",
          200,
          dlIntStream
        )),
        limits = BinaryDownloadLimits(4L * 1024L * 1024L, Duration.ofSeconds(30)),
        hostGuard = _ => Right(()),
        artifactFiles = dlIntArtifacts.files
      )
      val interrupted = AtomicBoolean(false)
      val dlIntStart  = System.nanoTime()
      val worker      = new Thread(() =>
        try
          val _ =
            dlIntClient.downloadArtifactWithProvenance("https://example.invalid/infinite-bin-int")
        catch case _: InterruptedException => interrupted.set(true)
      )
      worker.start()
      try
        assert(dlIntStream.awaitFirstRead())
        worker.interrupt()
        worker.join(5000L)
      finally
        if worker.isAlive then
          worker.interrupt()
          worker.join(5000L)
      val dlIntMs = Duration.ofNanos(System.nanoTime() - dlIntStart).toMillis
      assert(!worker.isAlive)
      assert(interrupted.get())
      assert(dlIntMs < 5000L)
      assert(dlIntStream.readCount > 0 && dlIntStream.readCount < 500)
      assert(dlIntArtifacts.allDiscarded)

      // 3) Pre-interrupted thread fails before issuing any read in BoundedBinaryBodyReader.
      val preIntStream = NonClosingInfiniteStream()
      Thread.currentThread().interrupt()
      try
        val _ = assertThrows[InterruptedException]:
          val _ = BoundedBinaryBodyReader.write(
            "https://example.invalid/pre-int",
            preIntStream,
            ByteArrayOutputStream(),
            None,
            BinaryDownloadLimits(4L * 1024L * 1024L, Duration.ofSeconds(30)),
            BinaryDownloadProgressObserver.none
          )
      finally
        val _ = Thread.interrupted()
      assert(preIntStream.readCount == 0)

      // 4) Text response timeout cancellation exercises `Thread.currentThread().isInterrupted` in
      // JdkHttpTextClient.readBounded (which has no internal deadline); removing the check spins
      // to the 4 MiB cap (4097 reads).
      val textStream = NonClosingInfiniteStream()
      val textClient = JdkHttpTextClient(
        StaticHttpClient(FakeHttpResponse[InputStream](
          "https://example.invalid/infinite-text",
          200,
          textStream
        )),
        hostGuard = _ => Right(()),
        bodyTimeout = Duration.ofMillis(50)
      )
      val textStart = System.nanoTime()
      val textRes   = textClient.getTextWithProvenance("https://example.invalid/infinite-text")
      val textMs    = Duration.ofNanos(System.nanoTime() - textStart).toMillis
      assert(textRes.left.exists(_.message.contains("timed out")))
      assert(textMs < 5000L)
      assert(textStream.readCount > 0 && textStream.readCount < 500)

    test("DownloadArtifactFiles.discard deletes the file and deregisters exit-deletion cleanup"):
      val files = DownloadArtifactFiles(
        tempDirectory("core-download-discard"),
        DownloadArtifactFiles.exitDeletion,
        () => Instant.now()
      )
      val before   = DownloadArtifactFiles.registeredExitDeletionCount
      val artifact = files.create()
      try
        assert(Files.exists(artifact))
        assert(DownloadArtifactFiles.registeredExitDeletionCount >= before + 1)
      finally DownloadArtifactFiles.discard(artifact)
      assert(!Files.exists(artifact))
      assert(DownloadArtifactFiles.registeredExitDeletionCount == before)

    test("pre-interrupted RuntimeHttpClient, RuntimeHttpBody, and Sha256 fail fast without I/O"):
      // 1) Pre-interrupted RuntimeHttpClient.withSuccessfulStream makes zero hostGuard/client calls.
      val hostGuardCalls                                = AtomicInteger(0)
      val clientCalls                                   = AtomicInteger(0)
      val countingGuard: String => Either[String, Unit] = _ =>
        val _ = hostGuardCalls.incrementAndGet()
        Right(())
      val countingClient: () => java.net.http.HttpClient = () =>
        val _ = clientCalls.incrementAndGet()
        throw new java.lang.AssertionError("clientProvider must not run when interrupted")
      Thread.currentThread().interrupt()
      try
        val _ = assertThrows[InterruptedException]:
          val _ = RuntimeHttpClient.withSuccessfulStream[String, String](
            countingClient,
            "https://example.invalid/pre-int",
            hostGuard = countingGuard,
            error = (message, _) => message
          )(_ => Right("unexpected"))
      finally
        val _ = Thread.interrupted()
      assert(hostGuardCalls.get() == 0)
      assert(clientCalls.get() == 0)

      // 1b) Thread interrupted during hostGuard fails fast before allocating HttpClient.
      val interruptingGuard: String => Either[String, Unit] = _ =>
        Thread.currentThread().interrupt()
        Right(())
      try
        val _ = assertThrows[InterruptedException]:
          val _ = RuntimeHttpClient.withSuccessfulStream[String, String](
            countingClient,
            "https://example.invalid/post-guard-int",
            hostGuard = interruptingGuard,
            error = (message, _) => message
          )(_ => Right("unexpected"))
      finally
        val _ = Thread.interrupted()
      assert(clientCalls.get() == 0)

      // 2) Pre-interrupted RuntimeHttpBody.readWithDeadline closes body with zero reader calls.
      val body        = CloseTrackingInputStream("payload".getBytes(StandardCharsets.UTF_8))
      val readerCalls = AtomicInteger(0)
      val timeout     = Duration.ofSeconds(5)
      val reader: InputStream => Either[String, String] = _ =>
        val _ = readerCalls.incrementAndGet()
        Right("unexpected")
      Thread.currentThread().interrupt()
      try
        val _ = assertThrows[InterruptedException]:
          val _ = RuntimeHttpBody.readWithDeadline(body, timeout, "timed-out")(reader)
      finally
        val _ = Thread.interrupted()
      assert(body.isClosed)
      assert(readerCalls.get() == 0)

      // 3) Pre-interrupted Sha256.digestStream makes zero input.read calls.
      val readCalls      = AtomicInteger(0)
      val trackingStream = new InputStream:
        override def read(): Int =
          val _ = readCalls.incrementAndGet()
          -1
        override def read(b: Array[Byte], off: Int, len: Int): Int =
          val _ = readCalls.incrementAndGet()
          -1
      Thread.currentThread().interrupt()
      try
        val _ = assertThrows[InterruptedException]:
          val _ = Sha256.digestStream(trackingStream, maxBytes = 1024L)
      finally
        val _ = Thread.interrupted()
      assert(readCalls.get() == 0)

    test(
      "RuntimeHttpClient preserves hop-k provenance on throwing hostGuard and closes body on Error"
    ):
      val hop1Url          = "https://example.invalid/start"
      val hop2Url          = "https://cdn.example.invalid/asset"
      val redirectResponse = FakeHttpResponse[InputStream](
        hop1Url,
        302,
        ByteArrayInputStream(Array.emptyByteArray),
        Map("Location" -> Vector(hop2Url))
      )
      val throwingHopGuard: String => Either[String, Unit] = host =>
        if host == "cdn.example.invalid" then throw new IllegalStateException("hop-2 resolver boom")
        else Right(())
      val hop2Failure =
        RuntimeHttpClient.withSuccessfulStream[(String, Option[UrlProvenance]), String](
          () => RoutingHttpClient(redirectResponse),
          hop1Url,
          hostGuard = throwingHopGuard,
          error = (message, provenance) => message -> provenance
        )(_ => Right("unexpected"))
      assert(hop2Failure.left.exists: (message, provenance) =>
        message.contains("hop-2 resolver boom") &&
          provenance.contains(UrlProvenance(
            hop1Url,
            hop2Url,
            Vector(UrlRedirectHop(hop1Url, hop2Url, 302))
          )))

      // Hop-0 hostGuard throw collapses provenance to None (no redirect occurred).
      val hop0Failure =
        RuntimeHttpClient.withSuccessfulStream[(String, Option[UrlProvenance]), String](
          () => StaticHttpClient(redirectResponse),
          hop1Url,
          hostGuard = _ => throw new IllegalStateException("hop-0 resolver boom"),
          error = (message, provenance) => message -> provenance
        )(_ => Right("unexpected"))
      assert(hop0Failure.left.exists: (message, provenance) =>
        message.contains("hop-0 resolver boom") && provenance.isEmpty)

      // Fatal Error thrown by reader still closes the response body before propagating.
      val errorBody     = CloseTrackingInputStream("payload".getBytes(StandardCharsets.UTF_8))
      val errorResponse = FakeHttpResponse[InputStream](
        "https://example.invalid/error-body",
        200,
        errorBody
      )
      val errorClient: () => java.net.http.HttpClient = () => StaticHttpClient(errorResponse)
      val throwingReader: RuntimeHttpResponse => Either[String, String] = _ =>
        throw new java.lang.AssertionError("fatal reader error")
      val _ = assertThrows[java.lang.AssertionError]:
        val _ = RuntimeHttpClient.withSuccessfulStream[String, String](
          errorClient,
          "https://example.invalid/error-body",
          hostGuard = _ => Right(()),
          error = (message, _) => message
        )(throwingReader)
      assert(errorBody.isClosed)

    test(
      "DownloadArtifactFiles null cleanup is a safe no-op and ExitDeletionRegistry.register rejects null"
    ):
      val before = DownloadArtifactFiles.registeredExitDeletionCount
      DownloadArtifactFiles.discard(null)
      DownloadArtifactFiles.deregisterExitDeletion(null)
      assert(DownloadArtifactFiles.registeredExitDeletionCount == before)

      val hookCalls = AtomicInteger(0)
      val registry  = DownloadArtifactFiles.ExitDeletionRegistry: _ =>
        val _ = hookCalls.incrementAndGet()
      registry.deregister(null)
      assert(registry.registeredCount == 0)

      val registryErr = assertThrows[NullPointerException](registry.register(null))
      assert(registryErr.getMessage != null &&
        registryErr.getMessage.contains("artifact must not be null"))
      assert(registry.registeredCount == 0)
      assert(hookCalls.get() == 0)

      val exitErr = assertThrows[NullPointerException](DownloadArtifactFiles.exitDeletion(null))
      assert(exitErr.getMessage != null &&
        exitErr.getMessage.contains("artifact must not be null"))
      assert(DownloadArtifactFiles.registeredExitDeletionCount == before)

      val nullArtifact = BinaryDownloadArtifact(
        path = null,
        provenance = UrlProvenance.direct("https://example.invalid/null-artifact"),
        sha256 = Sha256Digest.trusted("a" * 64),
        sizeBytes = 0L
      )
      nullArtifact.discard()
      nullArtifact.close()
      Using.resource(nullArtifact)(_ => ())
      assert(DownloadArtifactFiles.registeredExitDeletionCount == before)

    test("unified non-positive timeout validation preserves download vs metadata error wording"):
      val neverClient: () => java.net.http.HttpClient = () =>
        throw new java.lang.AssertionError("HttpClient must not be allocated on expired timeout")
      val expiredLimits = BinaryDownloadLimits(1024L, Duration.ZERO)

      val dlErr = JdkBinaryDownloadClient.lazyClient(
        neverClient,
        limits = expiredLimits,
        hostGuard = _ => Right(())
      ).downloadArtifactWithProvenance("https://example.invalid/a")
      assert(dlErr ==
        Left(BinaryDownloadError(
          "https://example.invalid/a",
          "download body timed out after 0s",
          None
        )))

      val metaErr = JdkBinaryMetadataClient.lazyClient(
        neverClient,
        hostGuard = _ => Right(()),
        limits = expiredLimits
      ).metadata("https://example.invalid/a")
      assert(metaErr ==
        Left(BinaryMetadataError(
          "https://example.invalid/a",
          "metadata response body timed out after 0s",
          None
        )))

      val readerErr = BoundedBinaryBodyReader.write(
        "https://example.invalid/a",
        ByteArrayInputStream(Array.emptyByteArray),
        ByteArrayOutputStream(),
        None,
        expiredLimits,
        BinaryDownloadProgressObserver.none
      )
      assert(readerErr ==
        Left(BinaryDownloadError(
          "https://example.invalid/a",
          "download body timed out after 0s",
          None
        )))

    test(
      "JdkBinaryDownloadClient fails fast on null progressObserver without client allocation, hostGuard, HTTP sends, or temp files"
    ):
      val url         = "https://example.invalid/null-observer"
      val allocations = AtomicInteger(0)
      val hostChecks  = AtomicInteger(0)
      val tempCreates = AtomicInteger(0)
      val files       = DownloadArtifactFiles(
        tempDirectory("core-http-null-observer"),
        _ => { val _ = tempCreates.incrementAndGet() },
        () => Instant.now()
      )
      val neverClient: () => java.net.http.HttpClient = () =>
        val _ = allocations.incrementAndGet()
        throw new java.lang.AssertionError("HttpClient must not be allocated on null observer")
      val neverHostGuard: String => Either[String, Unit] = _ =>
        val _ = hostChecks.incrementAndGet()
        throw new java.lang.AssertionError("hostGuard must not be called on null observer")

      val lazyDl = JdkBinaryDownloadClient.lazyClient(
        neverClient,
        hostGuard = neverHostGuard,
        artifactFiles = files
      )
      assert(
        lazyDl.downloadArtifactWithProvenance(url, null) ==
          Left(BinaryDownloadError(url, "progressObserver must not be null", None))
      )
      assert(allocations.get() == 0)
      assert(hostChecks.get() == 0)
      assert(tempCreates.get() == 0)

      val body   = CloseTrackingInputStream("payload".getBytes(StandardCharsets.UTF_8))
      val http   = StaticHttpClient(FakeHttpResponse[InputStream](url, 200, body))
      val direct = JdkBinaryDownloadClient(
        http,
        hostGuard = neverHostGuard,
        artifactFiles = files
      )
      assert(
        direct.downloadArtifactWithProvenance(url, null) ==
          Left(BinaryDownloadError(url, "progressObserver must not be null", None))
      )
      assert(
        direct.downloadWithProvenance(url, null) ==
          Left(BinaryDownloadError(url, "progressObserver must not be null", None))
      )
      assert(http.requestCount == 0)
      assert(hostChecks.get() == 0)
      assert(tempCreates.get() == 0)
      assert(!body.isClosed)

    test(
      "BoundedBinaryBodyReader rejects null progressObserver across write, writeUnfinished, and notifyFinished"
    ):
      val url       = "https://example.invalid/reader-null-observer"
      val readCalls = AtomicInteger(0)
      val input     = new InputStream:
        override def read(): Int =
          val _ = readCalls.incrementAndGet()
          'a'.toInt
        override def read(b: Array[Byte], off: Int, len: Int): Int =
          val _ = readCalls.incrementAndGet()
          -1
      val output = ByteArrayOutputStream()
      val limits = BinaryDownloadLimits(1024L, Duration.ofSeconds(5))

      val writeResult = BoundedBinaryBodyReader.write(url, input, output, None, limits, null)
      assert(
        writeResult == Left(BinaryDownloadError(url, "progressObserver must not be null", None))
      )

      val spec             = BoundedBinaryBodyReader.StreamSpec(url, None, limits, null)
      val unfinishedResult = BoundedBinaryBodyReader.writeUnfinished(input, output, spec)
      assert(
        unfinishedResult ==
          Left(BinaryDownloadError(url, "progressObserver must not be null", None))
      )
      assert(readCalls.get() == 0)
      assert(output.size() == 0)

      var captured: Option[Throwable] = None
      val finishedResult              = BoundedBinaryBodyReader.notifyFinished(
        progressUrl = url,
        downloadedBytes = 5L,
        totalBytes = Some(5L),
        progressObserver = null,
        onFailure = error =>
          captured = Some(error)
          BinaryDownloadError(url, binstaller.config.Diagnostics.describe(error))
      )
      assert(
        finishedResult == Left(BinaryDownloadError(url, "progressObserver must not be null", None))
      )
      assert(captured.exists: error =>
        error.isInstanceOf[NullPointerException] &&
          error.getMessage == "progressObserver must not be null")

    test(
      "RuntimeHttpBody.readWithDeadline enforces non-positive timeouts, close isolation, and fatal Error cleanup"
    ):
      val payload = "payload".getBytes(StandardCharsets.UTF_8)

      // (a) Null, zero, and negative timeouts close body without invoking read and return timeoutFailure.
      Vector(null, Duration.ZERO, Duration.ofMillis(-5)).foreach: badTimeout =>
        val body      = CloseTrackingInputStream(payload)
        val readCalls = AtomicInteger(0)
        val res       = RuntimeHttpBody.readWithDeadline(body, badTimeout, "timed-out"): _ =>
          val _ = readCalls.incrementAndGet()
          Right("unexpected")
        assert(res == Left("timed-out"))
        assert(body.isClosed)
        assert(readCalls.get() == 0)

      // (b) Left(err) preserves the primary Left when body.close() throws, whereas Right(_)
      // propagates the close IOException.
      val leftBody = ThrowingCloseInputStream(payload, "close-after-left")
      val leftRes  = RuntimeHttpBody.readWithDeadline(leftBody, Duration.ofSeconds(5), "timed-out"):
        _ => Left("primary-left")
      assert(leftRes == Left("primary-left"))
      assert(leftBody.isClosed)

      val rightBody    = ThrowingCloseInputStream(payload, "close-after-right")
      val rightTimeout = Duration.ofSeconds(5)
      val rightReader: InputStream => Either[String, String] = _ => Right("ok")
      val closeErr                                           = assertThrows[java.io.IOException]:
        val _ = RuntimeHttpBody.readWithDeadline(rightBody, rightTimeout, "timed-out")(rightReader)
      assert(closeErr.getMessage == "close-after-right")
      assert(rightBody.isClosed)

      // (c) NonFatal reader exception is preserved even when body.close() also throws.
      val nonFatalBody    = ThrowingCloseInputStream(payload, "secondary-close-boom")
      val nonFatalTimeout = Duration.ofSeconds(5)
      val nonFatalReader: InputStream => Either[String, String] =
        _ => throw new IllegalStateException("primary-read-boom")
      val primaryErr = assertThrows[IllegalStateException]:
        val _ = RuntimeHttpBody.readWithDeadline(nonFatalBody, nonFatalTimeout, "timed-out")(
          nonFatalReader
        )
      assert(primaryErr.getMessage == "primary-read-boom")
      assert(nonFatalBody.isClosed)

      // (d) Fatal Error completes the deadline race promptly via finally, closes body, and rethrows
      // without waiting for the 30s timeout.
      val fatalError                                         = new LinkageError("fatal-read-error")
      val fatalBody                                          = CloseTrackingInputStream(payload)
      val fatalTimeout                                       = Duration.ofSeconds(30)
      val fatalReader: InputStream => Either[String, String] = _ => throw fatalError
      val startedAt                                          = System.nanoTime()
      val thrown                                             = assertThrows[LinkageError]:
        val _ = RuntimeHttpBody.readWithDeadline(fatalBody, fatalTimeout, "timed-out")(fatalReader)
      val elapsed = System.nanoTime() - startedAt
      assert(thrown eq fatalError)
      assert(fatalBody.isClosed)
      assert(elapsed < Duration.ofSeconds(5).toNanos)

  /** Artifact files in a directory of this test's own, recording each artifact created there. */
  private final class ScopedArtifacts(name: String):
    private val created = ConcurrentLinkedQueue[Path]()

    val files: DownloadArtifactFiles =
      DownloadArtifactFiles(tempDirectory(name), record, () => Instant.now())

    private def record(artifact: Path): Unit =
      val _ = created.add(artifact)

    /** At least one artifact was created, and none is left. */
    def allDiscarded: Boolean = !created.isEmpty && created.asScala.forall(!Files.exists(_))

  private def boundedWrite(
      bytes: Array[Byte],
      maxBytes: Long
  ): Either[String, (Sha256Digest, Long)] = BoundedBinaryBodyReader.write(
    "https://example.invalid/alpha",
    ByteArrayInputStream(bytes),
    ByteArrayOutputStream(),
    None,
    BinaryDownloadLimits(maxBytes, bodyTimeout = Duration.ofSeconds(5)),
    BinaryDownloadProgressObserver.none
  ).left.map(_.message)

private class InterruptibleStalledInputStream extends InputStream:
  private val closed  = AtomicBoolean(false)
  private val reading = CountDownLatch(1)

  def isClosed: Boolean    = closed.get()
  def awaitRead(): Boolean = reading.await(2, TimeUnit.SECONDS)

  override def read(): Int =
    reading.countDown()
    Thread.sleep(30_000L)
    -1

  override def close(): Unit = closed.set(true)

private final class CloseTrackingInputStream(bytes: Array[Byte])
    extends ByteArrayInputStream(bytes):
  private val closed = AtomicBoolean(false)

  def isClosed: Boolean = closed.get()

  override def close(): Unit =
    closed.set(true)
    super.close()

private final class ThrowingCloseInputStream(bytes: Array[Byte], closeMessage: String)
    extends ByteArrayInputStream(bytes):
  private val closed = AtomicBoolean(false)

  def isClosed: Boolean = closed.get()

  override def close(): Unit =
    closed.set(true)
    throw new java.io.IOException(closeMessage)
