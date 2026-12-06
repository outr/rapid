// Variables
val org: String = "com.outr"
val projectName: String = "rapid"
val githubOrg: String = "outr"
val email: String = "matt@matthicks.com"
val developerId: String = "darkfrog"
val developerName: String = "Matt Hicks"
val developerURL: String = "https://matthicks.com"

name := projectName
ThisBuild / organization := org
ThisBuild / version := "2.10.1-SNAPSHOT"
ThisBuild / scalaVersion := "3.10.1"
ThisBuild / scalacOptions ++= Seq("-unchecked", "-deprecation", "-feature")

ThisBuild / Compile / doc / fork := true
ThisBuild / Compile / doc / javaOptions ++= Seq("-Xmx8g", "-Xss4m", "-XX:MaxMetaspaceSize=2g")

ThisBuild / doc / javaOptions ++= Seq("-Xmx8g", "-Xss4m", "-XX:MaxMetaspaceSize=2g")

ThisBuild / sonatypeCredentialHost := xerial.sbt.Sonatype.sonatypeCentralHost
ThisBuild / publishTo := sonatypePublishToBundle.value
ThisBuild / sonatypeProfileName := org
ThisBuild / licenses := Seq("MIT" -> url(s"https://github.com/$githubOrg/$projectName/blob/master/LICENSE"))
ThisBuild / sonatypeProjectHosting := Some(xerial.sbt.Sonatype.GitHubHosting(githubOrg, projectName, email))
ThisBuild / homepage := Some(url(s"https://github.com/$githubOrg/$projectName"))
ThisBuild / scmInfo := Some(
  ScmInfo(
    url(s"https://github.com/$githubOrg/$projectName"),
    s"scm:git@github.com:$githubOrg/$projectName.git"
  )
)
ThisBuild / developers := List(
  Developer(id=developerId, name=developerName, email=email, url=url(developerURL))
)

ThisBuild / resolvers += Resolver.mavenLocal

ThisBuild / outputStrategy := Some(StdoutOutput)

ThisBuild / Test / testOptions += Tests.Argument("-oDF")

ThisBuild / Test / parallelExecution := false

ThisBuild / Test / logBuffered := false

val sourcecodeVersion: String = "0.4.4"

val scribeVersion: String = "3.19.0"

/// Testing and Benchmarking Libraries

val catsVersion: String = "3.7.0"

val fs2Version: String = "3.13.0"

val scalaJsMacrotaskVersion: String = "1.1.1"

val scalaTestVersion: String = "3.2.20"

// A task's trace, and the macro that writes one at a call site: a module of its own, as a macro is expanded only
// where it was compiled before.
lazy val trace = crossProject(JVMPlatform, JSPlatform, NativePlatform)
  .crossType(CrossType.Full)
  .in(file("trace"))
  .settings(
    name := s"$projectName-trace",
    libraryDependencies ++= Seq(
      "com.lihaoyi" %%% "sourcecode" % sourcecodeVersion
    )
  )

lazy val core = crossProject(JVMPlatform, JSPlatform, NativePlatform)
  .crossType(CrossType.Full)
  .dependsOn(trace)
  .settings(
    name := s"$projectName-core",
    libraryDependencies ++= Seq(
      "com.lihaoyi" %%% "sourcecode" % sourcecodeVersion,
      "com.outr" %%% "scribe" % scribeVersion,
      "org.scalatest" %%% "scalatest" % scalaTestVersion % Test
    ),
    Compile / unmanagedSourceDirectories ++= {
      val major = if (scalaVersion.value.startsWith("3")) "-3" else "-2"
      List(CrossType.Pure, CrossType.Full).flatMap(
        _.sharedSrcDir(baseDirectory.value, "main").toList.map { f =>
          file(f.getPath + major)
        }
      )
    }
  )
  .jvmSettings(
    Test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-W", "30", "30"),
    Compile / unmanagedSourceDirectories += baseDirectory.value / ".." / "jvmNative" / "src" / "main" / "scala",
    Test / unmanagedSourceDirectories += baseDirectory.value / ".." / "jvmNative" / "src" / "test" / "scala"
  )
  .jsSettings(
    libraryDependencies ++= Seq(
      "org.scala-js" %%% "scala-js-macrotask-executor" % scalaJsMacrotaskVersion
    )
  )
  .nativeSettings(
    Compile / nativeConfig ~= { _.withLTO(scala.scalanative.build.LTO.thin) },
    Compile / unmanagedSourceDirectories += baseDirectory.value / ".." / "jvmNative" / "src" / "main" / "scala",
    Test / nativeConfig ~= { _.withLTO(scala.scalanative.build.LTO.none) },
    Test / unmanagedSourceDirectories += baseDirectory.value / ".." / "jvmNative" / "src" / "test" / "scala"
  )

lazy val test = crossProject(JVMPlatform, JSPlatform, NativePlatform)
  .crossType(CrossType.Full)
  .dependsOn(core)
  .settings(
    name := s"$projectName-test",
    libraryDependencies ++= Seq(
      "org.scalatest" %%% "scalatest" % scalaTestVersion
    )
  )
  .jvmSettings(
    Test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-W", "30", "30")
  )

lazy val cats = crossProject(JVMPlatform) //, JSPlatform)
  .crossType(CrossType.Full)
  .dependsOn(core)
  .settings(
    name := s"$projectName-cats",
    libraryDependencies ++= Seq(
      "org.typelevel" %%% "cats-effect" % catsVersion,
      "co.fs2" %%% "fs2-core" % fs2Version,
      "org.scalatest" %%% "scalatest" % scalaTestVersion % Test
    )
  )

lazy val benchmark = project.in(file("benchmark"))
  .enablePlugins(JmhPlugin)
  .dependsOn(core.jvm, cats.jvm)
  .settings(
    name := s"$projectName-benchmark",
    libraryDependencies ++= Seq(
      "org.openjdk.jmh" % "jmh-core" % "1.37",
      "org.openjdk.jmh" % "jmh-generator-annprocess" % "1.37",
      "org.typelevel" %% "cats-effect" % catsVersion,
      "co.fs2" %% "fs2-core" % fs2Version,
      "dev.zio" %% "zio" % "2.1.24"
    )
  )

lazy val docs = project
  .in(file("documentation"))
  .dependsOn(core.jvm, cats.jvm, test.jvm)
  .enablePlugins(MdocPlugin)
  .settings(
    mdocVariables := Map(
      "VERSION" -> version.value
    ),
    mdocOut := file(".")
  )

// What rapid allocates to make, run and start a task, held to budgets (AllocationBudgetSpec): a project of its own,
// for the counts to be exact - the JVM's with -Xint, V8's with gc() exposed, a young generation no measurement fills and
// no optimizing compiler, and Scala Native's with no collector, whose heap is every byte allocated.
lazy val allocation = crossProject(JVMPlatform, JSPlatform, NativePlatform)
  .crossType(CrossType.Full)
  .in(file("allocation"))
  .dependsOn(core)
  .settings(
    name := s"$projectName-allocation",
    publish / skip := true,
    libraryDependencies ++= Seq(
      "org.scalatest" %%% "scalatest" % scalaTestVersion % Test
    )
  )
  .jvmSettings(
    Test / fork := true,
    Test / javaOptions ++= Seq("-Xmx1g", "-XX:+UseParallelGC", "-Xint")
  )
  .jsSettings(
    Test / jsEnv := new _root_.org.scalajs.jsenv.nodejs.NodeJSEnv(_root_.org.scalajs.jsenv.nodejs.NodeJSEnv.Config().withArgs(List(
      "--expose-gc", "--min-semi-space-size=256", "--max-semi-space-size=256", "--no-turbofan", "--no-maglev",
      "--single-threaded-gc"
    )))
  )
  .nativeSettings(
    Test / nativeConfig ~= { c =>
      c.withGC(scala.scalanative.build.GC.none).withMode(scala.scalanative.build.Mode.releaseFast)
        .withLTO(scala.scalanative.build.LTO.none)
    }
  )

lazy val root = project.in(file("."))
  .aggregate(
    trace.jvm, trace.js, trace.native, core.jvm, core.js, core.native, test.jvm, test.js, test.native, cats.jvm,
    allocation.jvm, allocation.js, allocation.native
  )
  .settings(
    name := projectName,
    publish := {},
    publishLocal := {}
  )