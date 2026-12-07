package specular.sbt

import ascent.preview.sbt.AscentPreviewPlugin
import ascent.preview.sbt.AscentPreviewPlugin.autoImport.*
import sbt.*
import sbt.Keys.*
import sbt.nio.Keys.{fileInputs, watchOnTermination}
import sbt.nio.file.Glob
import _root_.specular.fork.{SiteFork, SiteForkError, SiteForkLog}

import java.nio.file.Path

import zio.{Exit, Runtime, Unsafe}

/** Specular site settings for consumer projects.
  *
  * Convention: DocSpecs, [[autoImport.specularBuildMain]], and demo UI live on **Compile**. Thin `DocSpecSuite`
  * wrappers live on Test so `sbt test` discovers them. `specularSite` still compiles Test and forks
  * `(Test / fullClasspath)` (Test includes Compile), so a Test-only layout still builds.
  *
  * Set `specularMetaProject` to the published module (not the docs project) so `-Dspecular.meta.*` carries product
  * identity. Wire `specularJsLink` to `(jsProj / spliceFull)` (and copy into `assets/client.js`) when you have a
  * Scala.js client. Wire `specularJsLinkDev` to `spliceFast` for `specularSiteDev` / `specularPreview`, and set
  * [[autoImport.specularJsProject]] so the preview poller watches that client's Compile sources.
  *
  * Requires [[ascent.preview.sbt.AscentPreviewPlugin]]. The documented edit loop is `sbt docs/specularPreview` (no
  * `~`): rebuild, start Preview, watch Compile + Test sources (and the JS client when [[autoImport.specularJsProject]]
  * is set). From a terminal it stays in the foreground until interrupt. At an sbt prompt it returns so tests still run;
  * stop with `docs/specularPreviewStop`. That task delegates to `ascentPreview`. `specularPreviewOnce` is
  * start-and-return, no watch. `specularServe` is a blocking one-shot of an already-built tree. Do not `~` any of
  * these.
  *
  * Passes into the forked builder:
  *   - `-Dspecular.meta.*` from `specularMetaProject` (+ `specularArtifactKind`, optional mapped display version)
  *   - `-Dspecular.site.dir` from `specularSiteDirectory`
  *   - `-Dspecular.site.basePath` from `specularBasePath` (or `SPECULAR_BASE_PATH`)
  *   - `-Dspecular.meta.docsUrl` from `specularDocsUrl` (or `SPECULAR_DOCS_URL`)
  *   - `-Dspecular.source.root` from `specularSourceRoot` (source panels of `exampleDom`, and cite resolution)
  *   - `-Dspecular.site.parentHref` from `specularParentHref` (sub-site back-to-hub chrome)
  *   - `-Dspecular.cite.format` from `specularCiteFormat` (`as-written` or `formatted`)
  *   - `-Dspecular.cite.sourceBase` from the meta project's GitHub browse URL (or homepage) plus `git rev-parse HEAD`,
  *     when both are present. The renderer appends `/<path>#Lstart-Lend`. Missing git or a non-GitHub host omits the
  *     footer.
  *
  * A monorepo hub is `specularHub := true` on a SpecularPlugin project that `.aggregate`s member docs projects. Each
  * member sets `specularSiteSegment`. `specularSite` on the hub builds those members into their own directories, copies
  * them under the hub site dir, then writes the hub. Preview (`specularSiteDev`) stays hub-only. Aggregate the member
  * **docs** JVM id, not a product umbrella.
  */
object SpecularPlugin extends AutoPlugin:

  object autoImport:
    val specularSiteDirectory =
      settingKey[File]("Output directory for the specular static site")
    val specularPort =
      settingKey[Int]("Preview port for specularServe (default 8765)")
    val specularBuildMain =
      settingKey[String]("Fully-qualified DocsSite / site-builder main (Compile; Test CP fork still finds it)")
    val specularServeMain =
      settingKey[String]("Fully-qualified preview main (default specular.site.DocsServe)")
    val specularBasePath =
      settingKey[String](
        "Site base path passed as -Dspecular.site.basePath (default \".\"; use /<repo> for GH Pages)"
      )
    val specularDocsUrl =
      settingKey[String]("Canonical docs URL written to metadata.json as -Dspecular.meta.docsUrl")
    val specularDisplayVersion =
      settingKey[String => String](
        "Maps the build version to the version shown in docs install snippets and chrome. " +
          "Default is identity (advertise the build version). Use stripCi to drop a trailing " +
          "-ci, or (_ => \"0.0.6\") to pin. SPECULAR_STRIP_CI=true selects stripCi and wins " +
          "over this setting. The mapped value is passed as -Dspecular.meta.displayVersion " +
          "only when it differs from the build version."
      )

    /** Drop a trailing `-ci` (sbt-dynver-ci). RC and SNAPSHOT coordinates are unchanged. */
    def stripCi(version: String): String = DisplayVersion.stripCi(version)
    val specularMetaProject              =
      settingKey[Option[ProjectReference]](
        "Project whose name/organization/version/description feed -Dspecular.meta.* (required for specularSite)"
      )
    val specularArtifactKind =
      settingKey[String]("Install snippet kind: \"library\" (default) or \"plugin\"")
    val specularSourceRoot =
      settingKey[File](
        "Root that exampleDom source paths are relative to, passed as -Dspecular.source.root " +
          "(default: the build's base directory)"
      )
    val specularCiteFormat =
      settingKey[String](
        "Default formatting for cites that call neither .formatted nor .asWritten: " +
          "\"as-written\" (default) or \"formatted\". Passed as -Dspecular.cite.format. The cite method wins."
      )
    val specularJsLink =
      taskKey[Unit]("Optional Scala.js spliceFull before specularSite (no-op by default)")
    val specularJsLinkDev =
      taskKey[Unit]("Optional Scala.js spliceFast before specularSiteDev (no-op by default)")
    val specularJsProject =
      settingKey[Option[ProjectReference]](
        "Scala.js client whose Compile sources the preview poller watches (set with specularJsLinkDev)"
      )
    val specularSite =
      taskKey[Unit]("Test/compile, spliceFull (if wired), then run specularBuildMain on Test CP")
    val specularSiteDev =
      taskKey[Unit]("Test/compile, spliceFast (if wired), then run specularBuildMain on Test CP")
    val specularServe =
      taskKey[Unit]("Serve specularSiteDirectory via specularServeMain on Test CP (one-shot; do not ~)")
    val specularPreview =
      taskKey[StateTransform](
        "Rebuild, start Preview, and watch. Foreground until interrupt when last command; otherwise return"
      )
    val specularPreviewOnce =
      taskKey[Unit]("Rebuild and start Preview once, then return (no watch)")
    val specularPreviewStop =
      taskKey[Unit]("Stop this project's preview watch and Preview JVM")
    val specularMetaProps =
      taskKey[Seq[String]]("JVM -Dspecular.meta.* and -Dspecular.site.* props from specularMetaProject")
    val specularHub =
      settingKey[Boolean](
        "When true, specularSite nests aggregated SpecularPlugin members under this site directory"
      )
    val specularSiteSegment =
      settingKey[String](
        "URL segment when this site is nested under a hub (empty = not a sub-site)"
      )
    val specularParentHref =
      settingKey[String](
        "Parent chrome href passed as -Dspecular.site.parentHref. Default ../index.html when segment is set"
      )
    val specularNest =
      taskKey[Unit]("Build aggregated sub-sites and copy them under this hub site directory")
  end autoImport

  import autoImport.*

  /** JDK 24+ flags for forked site/preview JVMs (pre-Scala-3.8 deps + Netty). */
  private val jdk24PlusRunOptions: Seq[String] = Seq(
    "--sun-misc-unsafe-memory-access=allow",
    "--enable-native-access=ALL-UNNAMED",
  )

  override def requires: Plugins      = AscentPreviewPlugin
  override def trigger: PluginTrigger = noTrigger

  override def projectSettings: Seq[Setting[?]] = Seq(
    run / fork            := true,
    run / javaOptions     := jdk24PlusRunOptions,
    specularSiteDirectory := target.value / "site",
    specularPort          := 8765,
    specularBuildMain     := "",
    specularServeMain     := "specular.site.DocsServe",
    specularMetaProject   := None,
    specularArtifactKind  := "library",
    // exampleDom paths are repo-relative, but projectMatrix starts forked JVMs under
    // .sbt/matrix/<id>, so the builder cannot infer the root from its working directory.
    specularSourceRoot := (ThisBuild / baseDirectory).value,
    specularCiteFormat := "as-written",
    // The reader has to be this project's compiler. A plain libraryDependencies line only evicts upward.
    dependencyOverrides += "org.scala-lang" %% "scala3-tasty-inspector" % scalaVersion.value,
    // CI / early-effect/.github specular-docs workflow sets these via env when deploying to Pages.
    specularBasePath            := sys.env.getOrElse("SPECULAR_BASE_PATH", "."),
    specularDocsUrl             := sys.env.getOrElse("SPECULAR_DOCS_URL", ""),
    specularDisplayVersion      := identity[String],
    specularJsLink              := {},
    specularJsLinkDev           := {},
    specularJsProject           := None,
    specularHub                 := false,
    specularSiteSegment         := "",
    specularParentHref          := HubNest.parentHref(specularSiteSegment.value),
    specularSite / aggregate    := false,
    specularSiteDev / aggregate := false,
    specularNest / aggregate    := false,
    ascentPreviewRoot           := specularSiteDirectory.value,
    // Poller reads ascentPreview / fileInputs (not sbt ~). Ascent already unions Compile
    // unmanagedSources; add Test and the optional JS client. Do not set watchTriggers.
    ascentPreview / fileInputs ++= (Test / unmanagedSources / fileInputs).value,
    ascentPreviewRebuild / fileInputs ++= (Test / unmanagedSources / fileInputs).value,
    ascentPreview / fileInputs ++= jsClientFileInputs.value,
    ascentPreviewRebuild / fileInputs ++= jsClientFileInputs.value,
    ascentPreviewRebuild := Def.uncached {
      val _ = (ascentPreviewRebuild / fileInputs).value
      specularSiteDev.value
    },
    ascentPreviewPort                    := AscentPreviewPort.unsafeMake(specularPort.value),
    ascentPreviewClasspath               := Def.uncached((Test / fullClasspath).value),
    specularPreview                      := Def.uncached(ascentPreview.value),
    specularPreviewOnce                  := Def.uncached(ascentPreviewOnce.value),
    specularPreviewStop                  := Def.uncached(ascentPreviewStop.value),
    specularPreview / aggregate          := false,
    specularPreviewOnce / aggregate      := false,
    specularPreviewStop / aggregate      := false,
    specularPreview / watchOnTermination := (ascentPreview / watchOnTermination).value,
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework"),
    specularMetaProps := Def.uncached {
      Def.taskDyn {
        val ref = specularMetaProject.value.getOrElse {
          sys.error(
            "specularMetaProject is not set. Example: specularMetaProject := Some(LocalProject(\"root\"))"
          )
        }
        val kind           = specularArtifactKind.value.trim.toLowerCase
        val docsUrl        = specularDocsUrl.value
        val displayMap     = specularDisplayVersion.value
        val dir            = specularSiteDirectory.value.getAbsolutePath
        val base           = specularBasePath.value
        val sourceRootFile = specularSourceRoot.value
        val sourceRoot     = sourceRootFile.getAbsolutePath
        val citeFormat     = specularCiteFormat.value.trim.toLowerCase
        if kind != "library" && kind != "plugin" then
          sys.error(s"""specularArtifactKind must be "library" or "plugin", got: ${specularArtifactKind.value}""")
        if citeFormat != "as-written" && citeFormat != "formatted" then
          sys.error(
            s"""specularCiteFormat must be "as-written" or "formatted", got: ${specularCiteFormat.value}"""
          )
        Def.task {
          def opt(key: String, value: String): Seq[String] =
            Option(value).filterNot(_.isBlank).toSeq.map(v => s"-Dspecular.meta.$key=$v")

          val home           = (ref / homepage).value.map(_.toString).getOrElse("")
          val desc           = (ref / description).value
          val nm             = (ref / name).value
          val buildVersion   = (ref / version).value
          val displayVersion = DisplayVersion.displayProp(buildVersion, displayMap)
          val parent         = specularParentHref.value
          val browse         = (ref / scmInfo).value
            .map(_.browseUrl.toString)
            .filterNot(_.isBlank)
            .orElse((ref / homepage).value.map(_.toString))
            .getOrElse("")
          val blob = CiteSourceBase.githubBlob(browse, CiteSourceBase.gitHead(sourceRootFile))
          opt("name", nm) ++
            opt("organization", (ref / organization).value) ++
            opt("version", buildVersion) ++
            opt("scalaVersion", (ref / scalaVersion).value) ++
            opt("title", nm) ++
            opt("description", desc) ++
            opt("homepage", home) ++
            opt("docsUrl", docsUrl) ++
            opt("displayVersion", displayVersion) ++
            opt("artifactKind", kind) ++
            Seq(
              s"-Dspecular.site.dir=$dir",
              s"-Dspecular.site.basePath=$base",
              s"-Dspecular.source.root=$sourceRoot",
              s"-Dspecular.cite.format=$citeFormat",
            ) ++
            blob.toList.map(b => s"-Dspecular.cite.sourceBase=$b") ++
            (if parent.isBlank then Nil else Seq(s"-Dspecular.site.parentHref=$parent"))
        }
      }.value
    },
    specularNest := Def.uncached {
      Def.taskDyn {
        val hub  = specularHub.value
        val refs = thisProject.value.aggregate
        if !hub then Def.task(())
        else
          val extracted  = Project.extract(state.value)
          val candidates = hubCandidates(extracted, refs)
          HubNest.members(candidates) match
            case Left(err)      => sys.error(err.message)
            case Right(Nil)     => Def.task(())
            case Right(members) =>
              Def
                .task {
                  val hubDir = specularSiteDirectory.value
                  val log    = streams.value.log
                  if hubDir.exists then IO.delete(hubDir)
                  HubNest.copies(hubDir, members).foreach { c =>
                    if !c.from.exists then
                      sys.error(
                        s"Member site directory missing: ${c.from} (did ${c.project}/specularSite write there?)"
                      )
                    IO.copyDirectory(c.from, c.to)
                    log.info(s"specularSite: nested ${c.project} → ${c.to}")
                  }
                }
                .dependsOn(members.map(m => LocalProject(m.project) / specularSite)*)
      }.value
    },
    specularSite := Def.uncached {
      specularNest.value
      val log       = streams.value.log
      val mainClass = specularBuildMain.value.trim
      val dir       = specularSiteDirectory.value
      val converter = fileConverter.value
      val metaProps = specularMetaProps.value
      if mainClass.isEmpty then
        sys.error(
          "specularBuildMain is not set. Example: specularBuildMain := \"com.example.docs.BuildSite\""
        )
      val _    = (Test / compile).value
      val _    = specularJsLink.value
      val jars =
        (Test / fullClasspath).value
          .map(af => converter.toPath(af.data).toFile.getAbsolutePath)
      runBuildMain(log, mainClass, dir, jars, (run / javaOptions).value.toVector ++ metaProps)
    },
    specularSiteDev := Def.uncached {
      buildSiteTask(specularJsLinkDev).value
    },
    specularServe := Def.uncached {
      val log       = streams.value.log
      val mainClass = specularServeMain.value.trim
      val dir       = specularSiteDirectory.value
      val port      = specularPort.value
      val converter = fileConverter.value
      val metaProps = specularMetaProps.value

      if mainClass.isEmpty then sys.error("specularServeMain is not set")
      if !dir.exists then sys.error(s"Site directory missing: $dir (run docs/specularSite first)")

      (Test / compile).value
      val jars =
        (Test / fullClasspath).value
          .map(af => converter.toPath(af.data).toFile.getAbsolutePath)
      val jvmOpts =
        (run / javaOptions).value.toVector ++ metaProps ++ Seq(s"-Dspecular.site.port=$port")
      log.info(s"specularServe: $mainClass → http://127.0.0.1:$port ($dir)")
      forkMain(log, mainClass, dir, jars, jvmOpts, Seq(port.toString, dir.getAbsolutePath))
    },
  )

  private def buildSiteTask(jsLink: TaskKey[Unit]): Def.Initialize[Task[Unit]] = Def.task {
    val log       = streams.value.log
    val mainClass = specularBuildMain.value.trim
    val dir       = specularSiteDirectory.value
    val converter = fileConverter.value
    val metaProps = specularMetaProps.value

    if mainClass.isEmpty then
      sys.error(
        "specularBuildMain is not set. Example: specularBuildMain := \"com.example.docs.BuildSite\""
      )

    (Test / compile).value
    jsLink.value

    val jars =
      (Test / fullClasspath).value
        .map(af => converter.toPath(af.data).toFile.getAbsolutePath)
    runBuildMain(log, mainClass, dir, jars, (run / javaOptions).value.toVector ++ metaProps)
  }

  private def hubCandidates(extracted: Extracted, refs: Seq[ProjectRef]): Seq[HubNest.Candidate] =
    refs.map { ref =>
      extracted.getOpt(ref / specularSiteSegment) match
        case None      => HubNest.Candidate(ref.project, None, new File(""), isHub = false)
        case Some(seg) =>
          HubNest.Candidate(
            project = ref.project,
            segment = Some(seg),
            from = extracted.get(ref / specularSiteDirectory),
            isHub = extracted.getOpt(ref / specularHub).getOrElse(false),
          )
    }

  private def runBuildMain(
      log: Logger,
      mainClass: String,
      dir: File,
      jars: Seq[String],
      jvmOpts: Vector[String],
  ): Unit =
    log.info(s"specularSite: running $mainClass → $dir (Test classpath includes Compile)")
    log.debug(s"specularSite: meta props ${jvmOpts.filter(_.startsWith("-Dspecular")).mkString(" ")}")
    forkMain(log, mainClass, dir, jars, jvmOpts, Nil)
    val metaFile = dir / "metadata.json"
    if metaFile.exists then log.info(s"specularSite: wrote ${metaFile.getName}")
    log.info(s"specularSite: ready at $dir")

  /** The one sbt edge. [[SiteFork.run]] is a ZIO effect. This task blocks until that effect finishes. */
  private def forkMain(
      log: Logger,
      mainClass: String,
      dir: File,
      jars: Seq[String],
      jvmOpts: Vector[String],
      arguments: Seq[String],
  ): Unit =
    val ran = Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.run(
        SiteFork.run(
          SiteFork.Request(
            classpath = jars.toList.map(path => Path.of(path)),
            mainClass = mainClass,
            jvmOptions = jvmOpts.toList,
            arguments = arguments.toList,
            siteDirectory = dir.toPath,
          ),
          SbtSiteLog(log),
        )
      )
    }
    ran match
      case Exit.Success(_)     => ()
      case Exit.Failure(cause) =>
        cause.failureOrCause match
          case Left(error: SiteForkError.Interrupted) =>
            Thread.currentThread.interrupt()
            sys.error(error.message)
          case Left(error) =>
            sys.error(error.message)
          case Right(_) if cause.isInterruptedOnly =>
            Thread.currentThread.interrupt()
            sys.error(SiteForkError.Interrupted(mainClass).message)
          case Right(_) =>
            sys.error(SiteForkError.Interrupted(mainClass).message)

  private final class SbtSiteLog(log: Logger) extends SiteForkLog:
    def info(line: String): Unit  = log.info(line)
    def error(line: String): Unit = log.error(line)

  /** Compile sources of [[autoImport.specularJsProject]], or empty when unset. */
  private def jsClientFileInputs: Def.Initialize[Seq[Glob]] = Def.settingDyn {
    specularJsProject.value match
      case Some(ref) => Def.setting((ref / Compile / unmanagedSources / fileInputs).value)
      case None      => Def.setting(Seq.empty[Glob])
  }
end SpecularPlugin
