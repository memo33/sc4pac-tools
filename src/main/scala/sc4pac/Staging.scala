package io.github.memo33
package sc4pac

import zio.{ZIO, UIO, IO, Task, RIO, Scope, Chunk}
import sc4pac.Resolution.{Dep, DepModule, DepAsset}
import sc4pac.Staging.{StagingDirs, StageResult, IniContext, IniStrategy}
import sc4pac.{JsonData => JD}
import sc4pac.Sc4pac.UpdatePlan
import sc4pac.error.Sc4pacPublishIncomplete
import sc4pac.Fetcher.Blob
import sc4pac.Extractor.{ExtractionContext, ExtractedItem}

class Staging(logger: Logger, fileSys: service.FileSystem, integrity: Integrity) {

  def makeStagingDirs(tempRoot: os.Path): ZIO[Scope, java.io.IOException, StagingDirs] =
    ZIO.acquireRelease(
      acquire = ZIO.attemptBlockingIO {
        os.makeDir.all(tempRoot)
        val stagingRoot = os.temp.dir(tempRoot, prefix = "staging-process", deleteOnExit = false)  // deleteOnExit does not seem to work reliably, so explicitly delete temp folder
        logger.debug(s"Creating temp staging dir: $stagingRoot")
        val plugins = stagingRoot / "plugins"
        os.makeDir.all(plugins)
        StagingDirs(root = stagingRoot, plugins = plugins, nested = stagingRoot / "nested")
      }
    )(
      release = (stagingDirs: StagingDirs) => ZIO.attemptBlockingIO {  // TODO not executed in case of interrupt, so consider cleaning up temp dir from previous runs regularly.
        logger.debug(s"Deleting temp staging dir: ${stagingDirs.root}")
        Sc4pac.removeAllForcibly(stagingDirs.root)
      }.catchAll {
        case e => ZIO.succeed(logger.warn(s"Failed to remove temp folder ${stagingDirs.root}: ${e.getMessage}"))
      }
    )

  private def packageFolderName(dependency: DepModule): String = {
    val variantTokens = dependency.variant.toSeq.sortBy(_._1).map(_._2)
    val variantLabel = if (variantTokens.isEmpty) "" else variantTokens.mkString(".", "-", "")
    // we avoid the colons since they would need escaping in shells
    s"${dependency.group.value}.${dependency.name.value}$variantLabel.${dependency.version}.sc4pac"
  }

  /** Creates links for dll files from plugins root folder to package subfolder.
    * If link creation fails, this moves the DLL files from package subfolder to plugins root. */
  private def linkDll(stagingDirs: StagingDirs, dll: os.Path): Task[(os.SubPath, Boolean)] =
    ZIO.attemptBlockingIO {
      val dllLink = stagingDirs.plugins / dll.last
      if (os.isLink(dllLink) || os.exists(dllLink)) {  // (note that `dllLink` may be an actual file on Windows)
        // This should not usually happen as it means two packages contain
        // the same DLL and are installed during the same `update` process.
        // If the DLL already exists in the actual plugins, we don't even catch that.
        val _ = os.remove(dllLink, checkExists = false)  // ignoring result for now
      }
      val linkTarget = dll.subRelativeTo(stagingDirs.plugins)
      val isLink =
        try {
          fileSys.createSymLink(dllLink, linkTarget)
          true
        } catch { case _: java.io.IOException =>
          // On Windows, symbolic link creation usually fails without elevated privileges
          // (see documentation of channel-build command), so instead of using a link,
          // we just move the DLL file to the plugins root as a fallback.
          logger.debug(s"Failed to create symbolic link $dllLink -> $linkTarget. Moving file to plugins root instead.")
          os.move(dll, dllLink)
          false
        }
      (dllLink.subRelativeTo(stagingDirs.plugins), isLink)
    }

  // moves the INI file from the package subfolder to the staging root if needed
  private def placeIni(stagingDirs: StagingDirs, ini: os.Path, sha256: collection.immutable.ArraySeq[Byte], iniContext: IniContext): Task[(os.SubPath, IniStrategy, String)] = {
    assert(Constants.isIni(ini), s"Expected INI file, got: $ini")
    val newIni = os.SubPath(ini.last.dropRight(".ini".length) + "_sc4pacnew" + ini.last.takeRight(".ini".length))
    val finalName = ini.last
    for {
      strategy <- iniContext.getStrategy(newIni, sha256, finalName)
      _        <- ZIO.attemptBlockingIO { strategy match
                    case IniStrategy.InstallNew | IniStrategy.ReinstallSilently =>
                      os.move.over(ini, stagingDirs.plugins / newIni, replaceExisting = true)
                    case IniStrategy.Skip =>
                      os.remove(ini, checkExists = false)  // previously installed INI file was identical to the new one, so we can just remove the new one and keep the old one in place (e.g. to preserve user modifications)
                  }
    } yield (newIni, strategy, finalName)
  }

  /** Stage a single package into the temp plugins folder and return a list of
    * files or folders containing the files belonging to the package,
    * the JD.Package info containing metadata relevant for the lock file,
    * and any warnings.
    */
  private def stageOne(
    stagingDirs: StagingDirs,
    dependency: DepModule,
    artifactsById: Map[BareAsset, (Artifact, Blob, DepAsset)],
    progress: Sc4pac.Progress,
    resolution: Resolution,
    pathLimit: Option[Int],
    iniContext: IniContext,
    extractionContext: ExtractionContext,
  ): Task[StageResult.Item] = {
    def extract(assetData: JD.AssetReference, pkgFolder: os.SubPath, variant: Variant, debugModule: BareModule): Task[(BareAsset, Chunk[ExtractedItem], Seq[JD.Warning])] = {
      // Given an AssetReference, we look up the corresponding artifact file
      // by ID. This relies on the 1-to-1-correspondence between sc4pacAssets
      // and artifact files.
      val id = BareAsset(ModuleName(assetData.assetId))
      artifactsById.get(id) match {
        case None =>
          ZIO.succeed((
            id,
            Chunk.empty,
            Seq(JD.UnexpectedWarning(
              s"An asset is missing and has been skipped, so it needs to be installed manually: ${id.orgName}. " +
              "Please report this to the maintainers of the package metadata."
            )),
          ))
        case Some(art, blob, depAsset) =>
          val (recipe, regexWarnings) = Extractor.InstallRecipe.fromAssetReference(assetData, variant)
          val extractor = new Extractor(logger, extractionContext)

          def doExtract(fallbackFilename: Option[String], debugSource: Option[String]) = try {
            extractor.extract(
              blob.path.toIO,
              fallbackFilename,
              stagingDirs.plugins / pkgFolder,
              recipe,
              hints = depAsset.archiveType,
              validate = true,
            )
          } catch { case e: error.ExtractionFailed =>
            throw e.withDetail((Seq(
              e.detail, "",
              "Redownloading the package might resolve the problem in case of issues with the downloaded file:",
              s"- Package: ${debugModule.orgName}",
              s"- Asset ID: ${assetData.assetId}",
              // s"- Package folder: $pkgFolder",
            ) ++ Option.when(variant.nonEmpty)(
              s"- Variant: ${JD.VariantData.variantString(variant)}",
            ) ++ Seq(
              s"- Downloaded and cached file: ${blob.path}",
            ) ++ Option.when(debugSource.nonEmpty)(
              s"- Source: ${debugSource.get}",
            )).mkString(f"%n"))
          }

          for {
            fallbackFilename <- blob.fallbackFilename
            debugSource      <- blob.source
            blobSize         <- ZIO.attemptBlockingIO(os.size(blob.path))
            (files, patterns)<- if (blobSize >= Constants.largeArchiveSizeInterruptible) {
                                  logger.debug(s"(Interruptible extraction of ${assetData.assetId})")
                                  // comes at a performance cost, so we only make extraction interruptible for large files
                                  ZIO.attemptBlockingInterrupt(doExtract(fallbackFilename, debugSource = debugSource))
                                } else {
                                  ZIO.attemptBlocking(doExtract(fallbackFilename, debugSource = debugSource))
                                }
          } yield {
            val pathLimitWarningOpt =
              for (limit <- pathLimit if files.exists(_.path.toString.length > limit))
              yield JD.UnexpectedWarning(
                f"The file paths of some of the extracted plugin files are too long. They exceed the character limit of your operating system, so the game may have issues loading these files.%n%n" +
                f"To solve this, install ${Constants.startupPerformanceOptimizationDll.markdown}."
              )
            // TODO catch IOExceptions
            (id, files, regexWarnings ++ recipe.usedPatternWarnings(patterns, id, short = false) ++ pathLimitWarningOpt)
          }
      }
    }

    val module: BareModule = dependency.toBareDep
    // Since dependency is of type DepModule, we have already resolved the variant successfully, so it must already exist.
    val (pkgData, variantData) = resolution.metadata(module).toOption.get
    val pkgFolder = pkgData.subfolder / packageFolderName(dependency)
    for {
      extractions        <- logger.extractingPackage(dependency, progress)(for {
                              _         <- ZIO.attemptBlocking(os.makeDir.all(stagingDirs.plugins / pkgFolder))  // create folder even if package does not have any assets or files
                              extracted <- ZIO.foreach(variantData.assets)(extract(_, pkgFolder, variant = variantData.variant, debugModule = module))
                            } yield extracted)  // (asset, files, warnings)
      artifactWarnings   =  extractions.flatMap(_._3)
      _                  <- ZIO.foreach(artifactWarnings)(w => ZIO.attempt(logger.warn(w.value)))  // to avoid conflicts with spinner animation, we print warnings after extraction already finished
      luaScripts         <- ZIO.attemptBlockingIO(extractions.flatMap { case (id, files, _) =>
                              files.filter(f => Extractor.DbpfValidator.hasDbpfSignatureSync(f.path)).map((id, _))  // this check must run before `linkDll` as the latter can move the DLL to a different location
                            })
                            .flatMap(ZIO.foreach(_) {
                              case (id: BareAsset, item: ExtractedItem) =>
                                val subpath = item.path.subRelativeTo(stagingDirs.plugins)
                                val asset = artifactsById(id)._3
                                for {
                                  unsafeTgis <- ScriptCheck.collectUnsafeTgis(item.path)
                                                  .mapError { (e: java.io.IOException) =>
                                                    error.ExtractionFailed(
                                                      s"""Failed to install package "${module.orgName}" as it seems to contain a corrupted DBPF file.""",
                                                      Seq(
                                                        "This file does not seem to be a valid DBPF file. Please inform its author about the issue.",
                                                        s"- Corrupted file: $subpath",
                                                        s"- Asset ID: ${id.assetId.value}",
                                                        s"- Downloaded from: ${asset.url}",
                                                        s"- Cause: $e",
                                                      ).mkString(f"%n")
                                                    )
                                                  }
                                } yield Option.unless(unsafeTgis.isEmpty) {
                                  StageResult.LuaInstalled(
                                    subpath, dependency, asset,
                                    pkgMetadataUrl = resolution.metadataUrls(module),
                                    assetMetadataUrl = resolution.metadataUrls(id),
                                    tgis = unsafeTgis.map(_._1),
                                  )
                                }
                            })
                            .map(_.flatten)
      dlls               <- ZIO.foreach(extractions.flatMap { case (id, files, _) =>
                              files.filter(f => f.validated.exists(_.isDll)).map((id, _))
                            }) {
                              case (id: BareAsset, item: ExtractedItem) =>
                                for {
                                  (dll, isLink) <- linkDll(stagingDirs, item.path)  // this potentially moves the DLL away from its original location
                                } yield {
                                  assert(item.validated.isDefined, s"Checksum of DLL ${item.path} (${id.assetId}) should have been verified")
                                  StageResult.DllInstalled(
                                    dll, dependency, artifactsById(id)._3,
                                    pkgMetadataUrl = resolution.metadataUrls(module),
                                    assetMetadataUrl = resolution.metadataUrls(id),
                                    validatedSha256 = item.validated.get.sha256,
                                    movedPath = Option.unless(isLink)(item.path),
                                  )
                                }
                            }
      inis               <- ZIO.foreach(extractions.flatMap { case (_, files, _) =>
                              files.filter(f => f.validated.exists(_.isIni))
                            }) {
                              case item: ExtractedItem =>
                                for {
                                  (newIni, strategy, finalName) <- placeIni(stagingDirs, item.path, sha256 = item.validated.get.sha256, iniContext)  // this moves or removes the INI file
                                } yield StageResult.IniInstalled(
                                  newIni, dependency, validatedSha256 = item.validated.get.sha256,
                                  finalIniName = finalName, strategy, movedPath = item.path,
                                )
                            }
      movedFiles         =  (dlls.flatMap(_.movedPath) ++ inis.map(_.movedPath)).toSet[os.Path]
      dllFiles           =  dlls.map(_.dll)
      pkgHashInputs      =  dllFiles ++ extractions.flatMap { case (_, files, _) =>
                              files.iterator.map(_.path).filterNot(movedFiles).map(_.subRelativeTo(stagingDirs.plugins))
                            }  // the extracted files (with dll, without ini) are exactly the ones relevant for the hash
      pkgHash            <- integrity.computePackageHash(pkgHashInputs, stagingDirs.plugins)
                              .mapError { (e: java.io.IOException) =>
                                error.ExtractionFailed(
                                  "Failed to compute package hash over staged package files.",  // e.g. when AntiVirus software interferes
                                  e.toString,
                                )
                              }
      warningOpt         <- ZIO.when(pkgData.info.warning.nonEmpty)(ZIO.attempt { val w = pkgData.info.warning; logger.warn(w); JD.InformativeWarning(w) })
    } yield StageResult.Item(dependency,
      files = Seq(pkgFolder) ++ (dllFiles ++ inis.filter(_.strategy != IniStrategy.Skip).map(_.ini)),
      pkgData, warningOpt.toSeq ++ artifactWarnings, dlls, inis, luaScripts, pkgHash,
    )
  }

  /** For the list of non-asset packages to install, extract all of them
    * into a temporary staging plugins folder and for each package, return the
    * list of files or folders (to be stored for later uninstallation).
    * If everything is properly extracted, the files are later moved to the
    * actual plugins folder in the publication step.
    */
  def stageAll(stagingDirs: StagingDirs, deps: Seq[DepModule], fetchedAssets: Seq[(DepAsset, Artifact, Blob)], resolution: Resolution, pathLimit: Option[Int], iniContext: IniContext): Task[StageResult] = {
    val artifactsById = fetchedAssets.map((dep, art, blob) => dep.toBareDep -> (art, blob, dep)).toMap
    val numDeps = deps.length
    val extractionContext = ExtractionContext(stagingRoot = stagingDirs.root, stagingDirsNested = stagingDirs.nested)
    for {
      _           <- ZIO.attempt(require(artifactsById.size == fetchedAssets.size, s"artifactsById is not 1-to-1: $fetchedAssets"))
      stagedItems <- ZIO.foreach(deps.zipWithIndex) { case (dep, idx) =>   // sequentially stages each package
                       stageOne(stagingDirs, dep, artifactsById, Sc4pac.Progress(idx+1, numDeps), resolution, pathLimit = pathLimit, iniContext, extractionContext)
                     }
    } yield StageResult(stagingDirs, stagedItems, luaSandboxInstalled = resolution.metadata.contains(Constants.luaSandboxDll))  // TODO ensure sandbox is not overwritten by other channel, or that dll is present
  }

  /** Removes installed files from plugins */
  def removeInstalledFiles(toRemove: Set[Dep], installed: Seq[JD.InstalledData], pluginsRoot: os.Path): Task[Unit] = {
    // removing files is synchronous but can be blocking a while, so we wrap it in Task (TODO should use zio blocking)
    val files = installed
      .filter(item => toRemove.contains(item.toDepModule))
      .flatMap(_.files)  // all files of packages to remove
    ZIO.foreachDiscard(files) { (sub: os.SubPath) =>  // this runs sequentially
      val path = pluginsRoot / sub
      ZIO.attemptBlocking {
        require(path != pluginsRoot, "subpath must not be empty")  // sanity check to avoid accidental deletion of entire plugins folder
        if (Constants.isDll(path) && os.isLink(path)) {
          os.remove(path, checkExists = false)
        } else if (os.exists(path)) {
          Sc4pac.removeAllForcibly(path)
        } else {
          if (!Constants.isIni(path)) {  // INI files are expected to be renamed by the user
            logger.warn(s"removal failed as file did not exist: $path")
          }
        }
      }
    }
  }

  /** Moves staged files from temp plugins to actual plugins, unconditionally.
    */
  def movePackagesToPlugins(staged: StageResult, pluginsRoot: os.Path): IO[Sc4pacPublishIncomplete, Unit] = {
    ZIO.validateDiscard(staged.items) { item =>
      ZIO.foreachDiscard(item.files) { subPath =>
        val src = staged.dirs.plugins / subPath
        val dest = pluginsRoot / subPath
        ZIO.attemptBlockingIO {
          os.move.over(src, dest, replaceExisting = true, createFolders = true)
        } catchSome { case _: java.io.IOException => ZIO.attemptBlockingIO {
          // DirectoryNotEmptyException:
          // Moving a directory fails if its children require moving as well
          // (e.g. moving between two devices), so fall back to copying.
          // FileSystemException: Moving symlinks can fail on Windows without admin permissions.
          // os.copy.over(src, dest, replaceExisting = true, createFolders = true, followLinks = false)  // does not work for symlinks on Windows despite followLinks=false
          val relPathOpt: Option[os.SubPath | os.RelPath] =
            if (os.isLink(src)) Option(os.readLink(src)).collect { case r: (os.SubPath | os.RelPath) => r }
            else None
          relPathOpt match {
            case Some(relPath) =>
              logger.debug(s"Recreating symlink $dest -> $relPath")
              fileSys.createSymLink(dest, relPath)
            case None =>  // e.g. moving directories between devices
              os.copy.over(src, dest, replaceExisting = true, createFolders = true, followLinks = true)
          }
        }} catchSome { case e: java.io.IOException => ZIO.attemptBlockingIO {
          // Creating symlinks can fail on Windows, so once again fall back to copying.
          logger.debug(s"Unexpected exception while copying $src to $dest: $e")
          os.copy.over(src, dest, replaceExisting = true, createFolders = true, followLinks = true)
        }}
      } refineOrDie { case e: java.io.IOException =>
        logger.warn(e.toString)
        s"${item.dep.orgName}"  // failed to move some staged files of this package to plugins
      }
    }.mapError((failedPkgs: ::[ErrStr]) =>
      new Sc4pacPublishIncomplete(s"Failed to correctly install the following packages (manual intervention needed): ${failedPkgs.mkString(" ")}.",
        "Some files could not be copied into your Plugins folder." +
        " This might be caused by file permission issues or other reasons." +
        " You may try to install the affected files manually instead." +
        " Report the problem if it persists.")
    )
  }

}

object Staging {
  val live: zio.URLayer[Logger & service.FileSystem & Integrity, Staging] = zio.ZLayer.fromFunction(Staging.apply)

  class StagingDirs(
    val root: os.Path,
    val plugins: os.Path,
    val nested: os.Path,  // created only on demand
  )

  case class StageResult(dirs: StagingDirs, items: Seq[StageResult.Item], luaSandboxInstalled: Boolean)
  object StageResult {
    class Item(
      val dep: DepModule,
      val files: Seq[os.SubPath],
      val pkgData: JD.Package,
      val warnings: Seq[JD.Warning],
      val dlls: Seq[DllInstalled],
      val inis: Seq[IniInstalled],
      val scripts: Seq[LuaInstalled],
      val pkgHash: JD.PackageHash,
    )
    class DllInstalled(
      val dll: os.SubPath,
      val module: DepModule,
      val asset: DepAsset,
      val pkgMetadataUrl: java.net.URI,
      val assetMetadataUrl: java.net.URI,
      val validatedSha256: collection.immutable.ArraySeq[Byte],
      val movedPath: Option[os.Path],
    )
    class IniInstalled(
      val ini: os.SubPath,  // filename_sc4pacnew.ini
      val module: DepModule,
      val validatedSha256: collection.immutable.ArraySeq[Byte],
      val finalIniName: String,  // filename.ini
      val strategy: IniStrategy,
      val movedPath: os.Path,
    ) {
      def toJsonData: JD.IniFileData = JD.IniFileData(file = ini, checksum = JD.Checksum(sha256 = Some(validatedSha256)), finalName = finalIniName)
    }
    class LuaInstalled(
      val dbpfFile: os.SubPath,
      val module: DepModule,
      val asset: DepAsset,
      val pkgMetadataUrl: java.net.URI,
      val assetMetadataUrl: java.net.URI,
      val tgis: Seq[scdbpf.Tgi],
    )
  }

  enum IniStrategy { case InstallNew, Skip, ReinstallSilently }
  class IniContext(installedData: Seq[JD.InstalledData], pluginsRoot: Option[os.Path]) {
    private lazy val iniFilesByFinalName: Map[String, JD.IniFileData] = installedData.flatMap(_.iniFiles).map(ini => ini.finalName -> ini).toMap  // INI name clashes are ignored
    def getStrategy(newIni: os.SubPath, newIniSha256: collection.immutable.ArraySeq[Byte], finalIniName: String): IO[java.io.IOException, IniStrategy] = {
      pluginsRoot match {
        case None => ZIO.succeed(IniStrategy.InstallNew)
        case Some(root) => ZIO.attemptBlockingIO {
          if (!os.exists(root / finalIniName)) IniStrategy.InstallNew
          else if (!iniFilesByFinalName.get(finalIniName).exists(data => data.checksum.sha256.exists(_.sameElements(newIniSha256)))) IniStrategy.InstallNew
          else if (os.exists(root / newIni)) IniStrategy.ReinstallSilently  // uninstalling a package will remove the previously installed INI file, but user has already been informed
          else IniStrategy.Skip  // previously installed INI file is identical to the new one, and has already been renamed by the user
        }
      }
    }
  }

}
