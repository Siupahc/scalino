import java.nio.file.{Files, StandardCopyOption}

ThisBuild / scalaVersion := "3.10.1"
ThisBuild / version      := "0.1.0-SNAPSHOT"

@transient val stage   = taskKey[File]("Build a standalone scalino CLI in target/scalino")
@transient val install = taskKey[File]("Install the scalino launcher into ~/.local/bin")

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
    stage := Def.uncached {
      val conv   = fileConverter.value
      val appJar = conv.toPath((Compile / packageBin).value)
      val depJars = (Runtime / dependencyClasspath).value
        .map(a => conv.toPath(a.data))
        .filter(p => Files.isRegularFile(p) && p.getFileName.toString.endsWith(".jar"))

      val outDir = baseDirectory.value.toPath.resolve("target").resolve("scalino")
      val libDir = outDir.resolve("lib")
      val binDir = outDir.resolve("bin")

      IO.delete(libDir.toFile)
      Files.createDirectories(libDir)
      Files.createDirectories(binDir)

      for jar <- appJar +: depJars do
        Files.copy(jar, libDir.resolve(jar.getFileName), StandardCopyOption.REPLACE_EXISTING)

      val unixScript =
        """#!/usr/bin/env sh
          |set -eu
          |SCRIPT="$0"
          |while [ -L "$SCRIPT" ]; do
          |  LINK="$(readlink "$SCRIPT")"
          |  case "$LINK" in
          |    /*) SCRIPT="$LINK" ;;
          |    *)  SCRIPT="$(dirname "$SCRIPT")/$LINK" ;;
          |  esac
          |done
          |DIR="$(CDPATH= cd -- "$(dirname -- "$SCRIPT")" && pwd)"
          |exec java -cp "$DIR/../lib/*" scalino.scalino "$@"
          |""".stripMargin.replace("\r\n", "\n")

      val unixFile = binDir.resolve("scalino")
      Files.writeString(unixFile, unixScript)
      unixFile.toFile.setExecutable(true, false)

      val winScript =
        """@echo off
          |java -cp "%~dp0..\lib\*" scalino.scalino %*
          |exit /b %ERRORLEVEL%
          |""".stripMargin.replace("\r\n", "\n").replace("\n", "\r\n")

      Files.writeString(binDir.resolve("scalino.bat"), winScript)

      streams.value.log.info(s"Staged scalino CLI in $outDir")
      outDir.toFile
    },
    install := Def.uncached {
      val stagedBin = stage.value.toPath.resolve("bin")
      val localBin  = java.nio.file.Path.of(sys.props("user.home"), ".local", "bin")
      Files.createDirectories(localBin)

      val isWindows = sys.props("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")
      val installed =
        if isWindows then
          val targetBat = stagedBin.resolve("scalino.bat").toAbsolutePath
          val shim      = localBin.resolve("scalino.bat")
          val content =
            s"""@echo off
               |call "$targetBat" %*
               |exit /b %ERRORLEVEL%
               |""".stripMargin.replace("\r\n", "\n").replace("\n", "\r\n")
          Files.writeString(shim, content)
          shim
        else
          val targetSh = stagedBin.resolve("scalino").toAbsolutePath
          val link     = localBin.resolve("scalino")
          Files.deleteIfExists(link)
          Files.createSymbolicLink(link, targetSh)
          link

      streams.value.log.info(s"Installed scalino launcher at $installed")
      installed.toFile
    },
  )
