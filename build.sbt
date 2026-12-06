ThisBuild / scalaVersion := "3.10.1"
ThisBuild / version      := "0.1.0-SNAPSHOT"

lazy val root = project
  .in(file("."))
  .settings(
    name := "scalino",
    scalacOptions ++= Seq("-deprecation", "-feature", "-Wunused:all"),
    libraryDependencies ++= Seq(
      "org.scalameta" %% "munit"            % "1.3.6" % Test,
      "org.scalameta" %% "munit-scalacheck" % "1.3.1" % Test, // pulls ScalaCheck 1.20.0
    ),
    // `run` calls sys.exit with the exit code of the program, so it gets its own JVM.
    run / fork := true,
  )
