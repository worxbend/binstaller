package binstaller.app

import utest.*

import java.nio.file.Files
import java.nio.file.Path
import java.util.regex.Pattern
import scala.jdk.CollectionConverters.*
import scala.util.Using
import picocli.CommandLine.Command

object MainTest extends TestSuite:

  val tests: Tests = Tests:
    test("main object is loadable"):
      val mainClass = Class.forName("binstaller.app.Main$")
      assert(mainClass.getName == "binstaller.app.Main$")

    test("the DNS guard is registered as a process-wide address resolver provider"):
      // Nothing else fails when the service file or the class it names is moved: the guard just
      // stops being installed and every request resolves through the unfiltered JDK resolver.
      val providers = java.util.ServiceLoader
        .load(classOf[java.net.spi.InetAddressResolverProvider])
        .iterator().asScala.toVector

      assert(providers.exists(_.isInstanceOf[binstaller.core.GuardedInetAddressResolverProvider]))

    test("native reflection config covers every picocli command class"):
      val configured = reflectionConfigClassNames()
      val commands   = cliClasses().filter: className =>
        val loaded = Class.forName(className)
        loaded.getAnnotation(classOf[Command]) != null

      assert(commands.nonEmpty)
      assert(commands.toSet.subsetOf(configured))

      val cliAncestors = commands.flatMap(superclassChain).filter(_.startsWith("binstaller.cli."))
      assert(cliAncestors.toSet.subsetOf(configured))

    test("native-image metadata explicitly registers GuardedInetAddressResolverProvider SPI"):
      val reflectEntries = ujson.read(Files.readString(reflectConfigPath)).arr
      val providerName   = classOf[binstaller.core.GuardedInetAddressResolverProvider].getName
      val providerEntry  = reflectEntries.find(entry => entry("name").str == providerName)
      assert(providerEntry.nonEmpty)
      val hasNoArgInit = providerEntry.exists: entry =>
        entry.obj.get("allDeclaredConstructors").exists(_.bool) ||
          entry.obj.get("allPublicConstructors").exists(_.bool) ||
          entry.obj.get("methods").exists: methods =>
            methods.arr.exists: method =>
              method("name").str == "<init>" && method("parameterTypes").arr.isEmpty
      assert(hasNoArgInit)

      val resourceConfig = ujson.read(Files.readString(resourceConfigPath))
      val includes       = resourceConfig("resources")("includes").arr.map(_("pattern").str)
      val servicePath    = "META-INF/services/java.net.spi.InetAddressResolverProvider"
      assert(includes.exists(pattern => Pattern.compile(pattern).matcher(servicePath).matches()))

  private def superclassChain(className: String): Vector[String] = Iterator
    .iterate(Class.forName(className): Class[?])(_.getSuperclass)
    .takeWhile(_ != null)
    .map(_.getName)
    .toVector

  private def reflectionConfigClassNames(): Set[String] =
    val entries = ujson.read(Files.readString(reflectConfigPath))
    entries.arr.map(entry => entry("name").str).toSet

  private def reflectConfigPath: Path = nativeImageMetadataPath("reflect-config.json")

  private def resourceConfigPath: Path = nativeImageMetadataPath("resource-config.json")

  private def nativeImageMetadataPath(fileName: String): Path = repoRootCandidates
    .map(_.resolve(s"app/resources/META-INF/native-image/binstaller/binstaller/$fileName"))
    .find(Files.exists(_))
    .getOrElse(abort(s"could not locate $fileName"))

  private def repoRootCandidates: Iterator[Path] =
    sys.props.get("binstaller.repoRoot").iterator.map(Path.of(_).toAbsolutePath) ++
      upwardPaths(Path.of("").toAbsolutePath)

  private def upwardPaths(start: Path): Iterator[Path] =
    Iterator.iterate(start)(_.getParent).takeWhile(_ != null)

  private def abort(message: String): Nothing = throw java.lang.AssertionError(message)

  private def cliClasses(): Vector[String] =
    System.getProperty("java.class.path").split(java.io.File.pathSeparator).toVector
      .map(Path.of(_))
      .filter(Files.isDirectory(_))
      .flatMap: root =>
        val cliRoot = root.resolve("binstaller/cli")
        if !Files.isDirectory(cliRoot) then Vector.empty
        else
          Using.resource(Files.walk(cliRoot)): paths =>
            paths.iterator().asScala.toVector
              .filter(path => path.toString.endsWith(".class"))
              .filterNot(path => path.getFileName.toString.contains("$"))
              .map: path =>
                root.relativize(path).toString.stripSuffix(".class").replace('/', '.')
