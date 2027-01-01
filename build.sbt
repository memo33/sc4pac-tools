name := "sc4pac"

ThisBuild / organization := "io.github.memo33"

ThisBuild / version := "0.10.2-SNAPSHOT"

// ThisBuild / versionScheme := Some("early-semver")

description := "Package manager for SimCity 4 plugins"

ThisBuild / licenses += ("GPL-3.0-only", url("https://spdx.org/licenses/GPL-3.0-only.html"))

ThisBuild / scalaVersion := "3.8.2"

val minJavaVersion = settingKey[String]("minimum supported Java version")
ThisBuild / minJavaVersion := "17"

ThisBuild / scalacOptions ++= Seq(
  // "-Wunused:imports",
  "-unchecked",
  "-deprecation",
  "-feature",
  // "-opt-warnings:at-inline-failed-summary",
  // "-opt:l:inline", "-opt-inline-from:<sources>",
  "-Wvalue-discard",
  // "-source:future",
  "-encoding", "UTF-8",
  s"-release:${minJavaVersion.value}")

ThisBuild / javacOptions ++= Seq("--release", minJavaVersion.value)

console / initialCommands := """
import io.github.memo33.sc4pac.*
lazy val pacman = unsafeRun(JsonData.PluginsSpec.readOrInit.flatMap(data => Sc4pac.init(data.config)).provideLayer(cli.Commands.cliLayer))
import zio.{ZIO, IO, Task}
"""

// make build info available in source files
lazy val root = (project in file("."))
  .dependsOn(shared.jvm)
  .enablePlugins(BuildInfoPlugin)
  .settings(
    buildInfoKeys := Seq[BuildInfoKey](name, organization, version, scalaVersion, sbtVersion, licenses, minJavaVersion),
    buildInfoPackage := "io.github.memo33.sc4pac.cli"
  )
  .settings(
    commands += Command.command("testUntilFailed") { state => "testOnly *ApiSpecZIO" :: "testUntilFailed" :: state }
  )


Compile / run / fork := true
Test / test / fork := true  // necessary for class loading of native 7z library, see https://stackoverflow.com/questions/44483924/how-to-properly-load-a-native-library-for-sbt-tests

Compile / mainClass := Some("io.github.memo33.sc4pac.cli.CliMain")

// Create a large executable jar with `sbt assembly`.
assembly / assemblyJarName := s"${name.value}-cli.jar"

// To avoid the following merge failures, we explicitly handle those respective
// files from the uber-jar. Other files in META-INF must be preserved though, in
// particular native libraries such as jansi.dll/libjansi.so in META-INF/native/.
//
//     Deduplicate found different file contents in the following:
//       Jar name = slf4j-api-2.0.7.jar, jar org = org.slf4j, entry target = META-INF/versions/9/module-info.class
//       Jar name = slf4j-nop-2.0.7.jar, jar org = org.slf4j, entry target = META-INF/versions/9/module-info.class
//       Jar name = xz-1.9.jar, jar org = org.tukaani, entry target = META-INF/versions/9/module-info.class
//     Deduplicate found different file contents in the following:
//       Jar name = plexus-archiver-4.8.0.jar, jar org = org.codehaus.plexus, entry target = META-INF/sisu/javax.inject.Named
//       Jar name = plexus-io-3.4.1.jar, jar org = org.codehaus.plexus, entry target = META-INF/sisu/javax.inject.Named
//
assembly / assemblyMergeStrategy := {
  case p0 @ PathList("META-INF", xs @ _*) =>
    (xs.map(_.toLowerCase(java.util.Locale.ENGLISH))) match {
      case p1 if p1.last == "module-info.class" => MergeStrategy.discard
      case p1 if p1.last == "javax.inject.named" => MergeStrategy.filterDistinctLines
      case p1 if p1.last == "io.netty.versions.properties" => MergeStrategy.filterDistinctLines
      case _ => MergeStrategy.defaultMergeStrategy(p0)
    }
    case "sevenzipjbinding-platforms.properties" => MergeStrategy.preferProject  // see src/main/resources/sevenzipjbinding-platforms.properties
  case p0 => MergeStrategy.defaultMergeStrategy(p0)
}


val coursierVersion = "2.1.2"
libraryDependencies += "io.get-coursier" %% "coursier-cache" % coursierVersion cross CrossVersion.for3Use2_13 exclude("org.scala-lang.modules", "scala-collection-compat_2.13")  // resolver, not yet available for scala 3

libraryDependencies += "dev.zio" %% "zio" % "2.1.21"  // IO

libraryDependencies += "dev.zio" %% "zio-http" % "3.5.1"  // server

// libraryDependencies += "dev.zio" %% "izumi-reflect" % "3.0.1"  // includes fix for deterministic compilation

libraryDependencies += "com.lihaoyi" %% "os-lib" % "0.11.1"  // file system utilities

libraryDependencies += "com.lihaoyi" %% "upickle" % "3.1.2"  // json serialization

libraryDependencies += "com.lihaoyi" %% "ujson-circe" % "3.1.2"  // conversion from circe-yaml/circe-json to ujson

libraryDependencies += "io.circe" %% "circe-yaml" % "0.14.2"  // or circle-yaml-v12 for yaml 1.2?

libraryDependencies += "org.apache.commons" % "commons-compress" % "1.28.0"  // zip extraction

libraryDependencies += "com.dynatrace.hash4j" % "hash4j" % "0.31.0"  // rapidhashV3 hash

libraryDependencies += "com.github.alexarchambault" %% "case-app" % "2.1.0-M25"  // command-line app helper

libraryDependencies += "dev.dirs" % "directories" % "26"  // platform-specific location of cache, temp, config, etc.

libraryDependencies += "org.fusesource.jansi" % "jansi" % "2.4.1"  // color support

libraryDependencies += "me.xdrop" % "fuzzywuzzy" % "1.4.0"  // fuzzy search

libraryDependencies += "io.github.memo33" %% "scdbpf" % "0.3.0"

libraryDependencies ++= Seq(
  /* Native 7z for NSIS extraction.
   * To keep the jar file small, instead of including `sevenzipjbinding-all-platforms`,
   * we select only the relevant native platforms, individually.
   * These *must* be configured in:
   *   src/main/resources/sevenzipjbinding-platforms.properties
   * What is not included by us:
   * - 32-bit flavors (x86, armv5/6/7),
   * - musl/Alpine flavors (uncommon for desktops)
   * Release notes: https://github.com/borisbrodski/sevenzipjbinding/releases
   */
  "net.sf.sevenzipjbinding" % "sevenzipjbinding"               % "26.06-2.4",  // wrapper
  "net.sf.sevenzipjbinding" % "sevenzipjbinding-windows-amd64" % "26.06-2.4",
  "net.sf.sevenzipjbinding" % "sevenzipjbinding-linux-amd64"   % "26.06-2.4",
  "net.sf.sevenzipjbinding" % "sevenzipjbinding-linux-arm64"   % "26.06-2.4",
  "net.sf.sevenzipjbinding" % "sevenzipjbinding-mac-x86_64"    % "26.06-2.4",
  "net.sf.sevenzipjbinding" % "sevenzipjbinding-mac-arm64"     % "26.06-2.4",
)

libraryDependencies += "org.slf4j" % "slf4j-nop" % "2.0.7"  // ignore logging in zio-http/netty

libraryDependencies += "io.github.pavelicii" % "allpairs4j" % "1.0.1"

libraryDependencies += "org.scalatest" %% "scalatest" % "3.2.17" % Test exclude("org.scala-lang.modules", "scala-xml_3")

libraryDependencies ++= Seq(
  "dev.zio" %% "zio-test"          % "2.1.21" % Test,
  "dev.zio" %% "zio-test-sbt"      % "2.1.21" % Test,
  "dev.zio" %% "zio-test-magnolia" % "2.1.21" % Test,
)


lazy val shared = (crossProject(JSPlatform, JVMPlatform) in file("shared"))
  .settings(
    name := "sc4pac-shared",
    libraryDependencies ++= Seq(
      "com.lihaoyi" %%% "upickle" % "3.1.2"  // json serialization
    )
  )
  .jvmSettings(
    libraryDependencies ++= Seq(
      "io.get-coursier" %% "coursier" % coursierVersion cross CrossVersion.for3Use2_13 exclude("org.scala-lang.modules", "scala-collection-compat_2.13")  // for definition of Organization and ModuleName
    )
  )
  .jsSettings(
    scalaJSUseMainModuleInitializer := false
  )

lazy val web = (project in file("web"))
  .dependsOn(shared.js)
  .enablePlugins(ScalaJSPlugin)
  .settings(
    name := "sc4pac-web",
    scalaJSUseMainModuleInitializer := true,
    libraryDependencies ++= Seq(
      // "dev.zio" %%% "zio" % "2.0.15",  // IO
      // "io.github.cquiroz" %%% "scala-java-time" % "2.5.0",  // for zio
      // "io.github.cquiroz" %%% "scala-java-time-tzdb" % "2.5.0",  // for zio
      "com.softwaremill.sttp.client4" %%% "core" % "4.0.0-M5",  // http requests
      "com.softwaremill.sttp.client4" %%% "upickle" % "4.0.0-M5",  // parsing json
      "com.lihaoyi" %%% "scalatags" % "0.12.0",  // html templating
      "org.scala-js" %%% "scalajs-dom" % "2.8.0"  // facades for the DOM
    )
  )
