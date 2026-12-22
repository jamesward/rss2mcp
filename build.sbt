name := "rss2mcp"

scalaVersion := "3.10.1"

scalacOptions ++= Seq(
  "-language:strictEquality",
  "-deprecation",
  "-Werror",
)

// To build against a zio-http-mcp checkout instead of the release, list it in .local-deps (sbt-local-deps; see AGENTS.md)
libraryDependencies += "com.jamesward" %% "zio-http-mcp" % "0.16.2"

val zioVersion = "2.1.28"

libraryDependencies ++= Seq(
  "com.rometools" % "rome"                      % "2.1.2",
  "org.jsoup"     % "jsoup"                     % "1.24.1",
  "dev.zio"      %% "zio-cache"                 % "0.4.1",
  "com.jamesward" %% "zio-http-guard"           % "0.4.1",
  "dev.zio"      %% "zio-logging"               % "2.5.5",
  "dev.zio"      %% "zio-logging-slf4j2-bridge" % "2.5.5",
  "dev.zio" %% "zio-test"     % zioVersion % Test,
  "dev.zio" %% "zio-test-sbt" % zioVersion % Test,
)

enablePlugins(JavaAppPackaging)

fork := true

Compile / mainClass := Some("rss2mcp.Main")

// Scala's LazyVals use sun.misc.Unsafe and Netty loads its native transport. Without these the JVM
// prints multi-line warnings, which break the one-JSON-object-per-line logs.
val jvmFlags = Seq(
  "--sun-misc-unsafe-memory-access=allow",
  "--enable-native-access=ALL-UNNAMED",
)

javaOptions ++= jvmFlags

Universal / javaOptions ++= jvmFlags.map("-J" + _)

skillsJarsOutputDir := Some(file(".kiro/skills"))

libraryDependencies += "com.jamesward" % "skills" % "0.0.33" % Skills
