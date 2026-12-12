package io.github.memo33
package sc4pac

import org.apache.commons.compress.archivers.zip.{ZipFile, ZipArchiveEntry}
import org.apache.commons.compress.archivers.sevenz.{SevenZFile, SevenZArchiveEntry}
import org.apache.commons.io.IOUtils
import java.nio.file.StandardOpenOption
import java.nio.charset.StandardCharsets
import java.nio.channels.SeekableByteChannel
import java.util.regex.Pattern
import scala.collection.mutable.Builder
import zio.{Chunk, NonEmptyChunk}

import sc4pac.JsonData as JD
import JD.Warning
import sc4pac.error.{ExtractionFailed, ChecksumError, NotADbpfFile, InvalidArchiveSubpath}
import Extractor.{ExtractionContext, Validated, ExtractedItem, ExtractionTask, ArchiveFormat, NestingPolicy, DeepPath, LocatedArchive}
import Archive.EntryAccess

object Extractor {

  type Predicate = os.SubPath => Option[Validator]

  class InstallRecipe(
    include: Seq[Pattern],
    exclude: Seq[Pattern],
    excludeNested: Seq[Pattern],
    includeWithChecksum: Seq[(Pattern, JD.IncludeWithChecksum)],
  ) {
    def makeAcceptancePredicates(validate: Boolean): (Builder[Pattern, Set[Pattern]], Predicate, Predicate) = {
      val usedPatternsBuilder = {
        val b = Set.newBuilder[Pattern] += Constants.defaultExcludePattern  // default exclude pattern is not required to match anything
        if (includeWithChecksum.nonEmpty)
          b += Constants.defaultIncludePattern  // archives containing DLLs might come without additional DBPF files
        b
      }

      val accepts: Predicate = { path =>
        val pathString = path.segments.mkString("/", "/", "")  // paths are checked with leading / and with / as separator
        includeWithChecksum.find(_._1.matcher(pathString).find()) match {
          case Some(matchedPattern, checksum) =>
            usedPatternsBuilder += matchedPattern
            Some(if (validate) ChecksumValidator(checksum) else NoopValidator)  // as checksum is only valid for a single file, there is no need for evaluating exclude rules
          case None =>
            include.find(_.matcher(pathString).find()) match {
              case None => None
              case Some(matchedPattern) =>
                usedPatternsBuilder += matchedPattern
                exclude.find(_.matcher(pathString).find()) match {
                  case None => Some(if (validate) DbpfValidator else NoopValidator)
                  case Some(matchedPattern) =>
                    usedPatternsBuilder += matchedPattern
                    None
                }
            }
        }
      }

      val acceptsNested: Predicate = { path =>
        val lname = path.last.toLowerCase(java.util.Locale.ENGLISH)
        if (lname.endsWith(".jar") || lname.endsWith(".zip") || lname.endsWith(".7z") || lname.endsWith(".rar") || lname.endsWith(".exe")) {
          val pathString = path.segments.mkString("/", "/", "")  // paths are checked with leading / and with / as separator
          excludeNested.find(_.matcher(pathString).find()) match {
            case None => Some(NoopValidator)  // no validation for nested archives
            case Some(matchedPattern) =>
              usedPatternsBuilder += matchedPattern
              None
          }
        } else {
          None
        }
      }

      (usedPatternsBuilder, accepts, acceptsNested)
    }

    def usedPatternWarnings(usedPatterns: Set[Pattern], asset: BareAsset, short: Boolean): Seq[Warning] = {
      val unused: Seq[Pattern] =
        (include.iterator ++ exclude ++ includeWithChecksum.iterator.map(_._1))
        .filter(p => !usedPatterns.contains(p)).toSeq
      if (unused.isEmpty) {
        Seq.empty
      } else {
        val msg = s"These inclusion/exclusion patterns did not match any files in the asset ${asset.assetId.value}: " + unused.mkString(" ")
        Seq(JD.UnexpectedWarning(
          if (!short)
            "The package metadata seems to be out-of-date, so the installed plugin files might be incomplete. " +
            "Please report this to the maintainers of the package metadata. " + msg
          else msg
        ))
      }
    }
  }
  object InstallRecipe {
    def fromAssetReference(data: JD.AssetReference, variant: Variant): (InstallRecipe, Seq[Warning]) = {
      val warnings = Seq.newBuilder[Warning]
      def toRegex(s: String): Option[Pattern] = try {
        Some(Pattern.compile(s, Pattern.CASE_INSENSITIVE))
      } catch {
        case e: java.util.regex.PatternSyntaxException =>
          warnings += JD.UnexpectedWarning(s"The package metadata contains a malformed regex: $e")
          None
      }
      val matchingConditions =
        data.withConditions.filter(_.ifVariant.forall { (key, value) => variant.get(key) match
          case Some(selectedValue) => selectedValue == value
          case None => throw new AssertionError(s"During extraction, conditional variants should have already been fully selected: $key")
        })
      val include = (data.include ++ matchingConditions.flatMap(_.include)).distinct.flatMap(toRegex)
      val exclude = (data.exclude ++ matchingConditions.flatMap(_.exclude)).distinct.flatMap(toRegex)
      val includeWithChecksum = (data.withChecksum ++ matchingConditions.flatMap(_.withChecksum)).distinct.flatMap(item => toRegex(item.include).map(_ -> item))
      (InstallRecipe(
        include = if (include.isEmpty) Seq(Constants.defaultIncludePattern) else include,
        exclude = if (exclude.isEmpty) Seq(Constants.defaultExcludePattern) else exclude,
        excludeNested = exclude,  // we re-use the exclude patterns, but use a different default
        includeWithChecksum = includeWithChecksum,
      ), warnings.result())
    }
  }

  private def tryExtractClickteam(file: java.io.File, targetDir: os.Path, logger: Logger, clickteamVersion: String): Archive = {
    val args = Seq(file.getPath, targetDir.toString)
    logger.debug(s"""Attempting to extract v$clickteamVersion Clickteam exe installer "${args(0)}" to "${args(1)}"""")
    if (clickteamVersion.toIntOption.isDefined) {  // we validate the version to guard against malicous code injection
      val options = Seq("-v", clickteamVersion)
      val result =
        try {
          os.proc(Constants.cicdecCommand ++ options ++ args).call(
            cwd = os.pwd,
            check = false,
            mergeErrIntoOut = true,
            timeout = Constants.interactivePromptTimeout.toMillis
          )
        } catch { case e: java.io.IOException =>
          throw new ExtractionFailed("""Failed to run "cicdec.exe" for Clickteam exe-installer extraction. """ +
            """On macOS and Linux, make sure that "mono" is installed on your system: https://www.mono-project.com/docs/getting-started/install/""",
            e.getMessage)
        }
      if (result.exitCode == 0) {
        Archive.WrappedFolder(targetDir)
      } else {
        throw new ExtractionFailed(s"""Failed to extract v$clickteamVersion Clickteam exe-installer "${file.getName}".""", result.out.text())
      }
    } else {
      throw new ExtractionFailed(s"""Failed to extract Clickteam exe-installer "${file.getName}".""", s"""Unsupported version: "$clickteamVersion"""")
    }
  }

  enum ArchiveFormat { case Nonarchive, Zip, Jar, SevenZip, ClickteamExe, RarOrNsisExe }

  class NestingPolicy(
    val predicate: Extractor.Predicate,
    val destination: os.Path,
    val wrapper: Extractor#ArchiveWrapper,
    val extractEntriesTask: ExtractionTask,  // recursive extraction of (non-archive) files
  )

  /** Selects entries from the archive that match the predicate, and extracts them to the destination directory.
    * Optionally reads or extracts nested archives and extracts entries from them as well.
    * Returns a list of files extracted to destination (without archive files extracted to nesting.get.destination).
    */
  class ExtractionTask(
    predicate: Extractor.Predicate,
    destination: os.Path,
    logger: Logger,
    nesting: Option[NestingPolicy],
  ) {
    def run(archive: LocatedArchive): Chunk[ExtractedItem] = {
      logger.debug(s"Archive type: ${archive.archive.getClass.getSimpleName}")
      extractSelected(archive, selectEntries(archive))
    }

    def selectEntries(archive: LocatedArchive): Chunk[archive.PlannedEntry] = {
      archive.archive.iterateEntries
        .flatMap { entry =>
          val relativePathString = archive.archive.getEntryPath(entry)
          val subPathOpt =  // sanitized entry path
            if (relativePathString.isEmpty || relativePathString.startsWith("/") || relativePathString.startsWith("""\""")) {
              None
            } else if (archive.archive.isUnixSymlink(entry)) {  // skip symlinks as precaution
              None
            } else try {
              Some(os.SubPath(relativePathString))
            } catch { case e: (IllegalArgumentException | java.io.IOException) =>
              // Note that SubPath creation can fail here (on Windows) even for
              // files that we do not select for extraction later on.
              // This can happen if file names use an unknown encoding, see #51, so it's safer to throw an exception.
              // In some cases this can also fail later on with an ExtractionFailed, e.g. on Linux, when SubPath creation
              // succeeds, but the file system triggers an error later on during extraction.
              throw new InvalidArchiveSubpath(path = relativePathString, cause = e)
            }
          if (!subPathOpt.isDefined) {
            logger.debug(s"""Ignoring disallowed archive entry path "$relativePathString".""")
          }
          subPathOpt.map(entry -> _)
        }
        .flatMap { (entry, subpath) =>
          if (archive.archive.isDirectory(entry)) {
            None
          } else {
            val validatorOpt1 = predicate(subpath)
            val validatorOpt2 = validatorOpt1.orElse(nesting.flatMap(_.predicate(subpath)))  // first predicate must have priority
            val isNestedArchive = validatorOpt1.isEmpty && validatorOpt2.isDefined
            logger.extractingArchiveEntry(subpath, validatorOpt2.isDefined)
            validatorOpt2.map(archive.PlannedEntry(entry, subpath, _, isNestedArchive = isNestedArchive))
          }
        }
        .to(Chunk)
    }

    def extractSelected(archive: LocatedArchive, entries: Chunk[archive.PlannedEntry]): Chunk[ExtractedItem] = {
      if (entries.isEmpty) {
        Chunk.empty  // nothing to extract
      } else {
        val (entries2, entries1) = entries.partition(_.isNestedArchive)
        val resolve1 = TargetPathResolver(entries1.map(_.archiveSubpath), flatten = false)  // plain files
        val resolve2 = TargetPathResolver(entries2.map(_.archiveSubpath), flatten = true)  // nested archives
        if (entries1.nonEmpty) os.makeDir.all(destination)
        if (entries2.nonEmpty && nesting.isDefined) os.makeDir.all(nesting.get.destination)
        archive.archive.visitSelectedEntries(entries)(_.entry) { entry =>
          if (!entry.isNestedArchive) {
            val target = resolve1(destination, entry.archiveSubpath)
            Archive.EntryAccess.ExtractFile(target, overwrite = true, onComplete = { target =>
              Chunk(entry.validator.validate(target))
            })
          } else nesting match {
            case None => throw new IllegalArgumentException("destination must be set when nested archive entries are selected for extraction")
            case Some(nesting) =>
              val target = resolve2(nesting.destination, entry.archiveSubpath)
              Archive.EntryAccess.WithByteChannel(
                use = { channel =>
                  // currently validator is not called on channel (instead, WrappedZip should check CRC)
                  logger.debug(s"Reading nested archive file directly from byte channel without extracting entire archive: ${entry.archiveSubpath}")
                  val entryDeepPath = archive.location +> entry.archiveSubpath
                  extractEntriesFromNested(nesting.wrapper(channel, entryDeepPath, filename = entry.archiveSubpath.last))
                },
                fallback = Archive.EntryAccess.ExtractFile(
                  target,
                  overwrite = false,  // avoids extracting the same nested archive multiple times during the same Update
                  onComplete = { target =>
                    entry.validator.validate(target)  // extracted nested archive file here does not need to be included in final result
                    val entryDeepPath = archive.location +> entry.archiveSubpath
                    extractEntriesFromNested(nesting.wrapper(target.toIO, entryDeepPath, fallbackFilename = None))
                  },
                ),
              )
          }
        }.flatten
      }
    }

    private def extractEntriesFromNested(wrappedNestedArchive: LocatedArchive): Chunk[ExtractedItem] = {
      logger.debug(s"Extracting nested archive")
      val extractedNestedFiles = nesting.get.extractEntriesTask.run(wrappedNestedArchive)
      logger.debug(s"Finished extracting nested archive")
      extractedNestedFiles
    }
  }

  class TargetPathResolver(entries: Seq[os.SubPath], flatten: Boolean) {
    private val mapper: os.SubPath => os.SubPath =
      if (entries.isEmpty) {
        (subpath) => throw new AssertionError(s"cannot resolve target path from empty list of subpaths: $subpath")
      } else if (flatten) {
        (subpath) => subpath.subRelativeTo(subpath / os.up)  // keep just filename
      } else {
        // determine the prefix common to all files, so we can strip it for a semi-flattened folder structure
        val prefix: os.SubPath =
          if (entries.lengthCompare(1) == 0) entries.head / os.up
          else entries.iterator.reduceLeft(Extractor.commonPrefix)
        (subpath) => subpath.subRelativeTo(prefix)
      }
    def apply(destination: os.Path, entryPath: os.SubPath): os.Path =
      destination / mapper(entryPath)
  }

  private def commonPrefix(p: os.SubPath, q: os.SubPath): os.SubPath = {
    var i = 0
    while (i < p.segments0.length && i < q.segments0.length && p.segments0(i) == q.segments0(i)) {
      i += 1
    }
    os.SubPath(p.segments0.take(i).toIndexedSeq)
  }

  /** A certificate to keep track of files whose checksums have been validated. */
  class Validated private[Extractor] (val sha256: collection.immutable.ArraySeq[Byte], val isDll: Boolean, val isIni: Boolean)
  class ExtractedItem private[Extractor] (val path: os.Path, val validated: Option[Validated])

  sealed trait Validator {
    def validate(path: os.Path): ExtractedItem
  }

  class ChecksumValidator(includeWithChecksum: JD.IncludeWithChecksum) extends Validator {
    def validate(path: os.Path): ExtractedItem = {
      val sha256Actual = Downloader.computeChecksum(path.toIO)
      if (includeWithChecksum.sha256 != sha256Actual) {
        throw ChecksumError("Extracted file has wrong sha256 checksum. " +
          "Usually, this means the uploaded file was modified after the channel metadata was last updated, " +
          "so the integrity of the file cannot be verified by sc4pac. " +
          "Report this to the maintainers of the metadata.",
          s"File: $path, got: ${JD.Checksum.bytesToString(sha256Actual)}, expected: ${JD.Checksum.bytesToString(includeWithChecksum.sha256)}")
      } else {
        ExtractedItem(path, validated = Some(Validated(sha256 = sha256Actual, isDll = Constants.isDll(path), isIni = includeWithChecksum.isIni && Constants.isIni(path))))
      }
    }
  }

  object DbpfValidator extends Validator {
    private val dbpfSignature = Array[Byte]('D', 'B', 'P', 'F')

    def hasDbpfSignatureSync(path: os.Path): Boolean = {
      val signature = os.read.bytes(path, offset = 0, count = 4)
      signature.sameElements(dbpfSignature)
    }

    def validate(path: os.Path): ExtractedItem = {
      if (!hasDbpfSignatureSync(path))
        throw NotADbpfFile("Extracted file is not a DBPF file. " +
          "If this error is caused by a malformed DBPF file, report this to the original author of the file. " +
          "Otherwise, if it is a DLL file, the channel metadata must include a checksum for verifying file integrity. " +
          "Report this to the maintainers of the metadata.",
          s"File: $path")
      else ExtractedItem(path, validated = None)
    }
  }

  // Nested archives currently do not use checksums for validation. If desired, the outer archive should use a checksum instead.
  // (When accessed via SeekableByteChannel, validator is not invoked either.)
  object NoopValidator extends Validator {
    def validate(path: os.Path): ExtractedItem = ExtractedItem(path, validated = None)
  }

  /** A path pointing into an archive, possibly nested.
    * The first path is the absolute path to the archive, the next is the file path inside the archive, etc.
    */
  object DeepPath {
    opaque type DeepPath = List[String]
    def apply(path: String): DeepPath = path :: Nil
    def apply(path: os.Path): DeepPath = apply(path.toString)
    def apply(file: java.io.File): DeepPath = apply(file.getAbsolutePath)
    extension (dp: DeepPath) {
      def +>(path: String): DeepPath = path :: dp
      def +>(path: os.SubPath): DeepPath = dp +> path.toString
      def displayString: String = dp.reverseIterator.mkString(":")
      def deepestSubPath: String = dp.head
      def parent: DeepPath = { val tl = dp.tail; require(tl.nonEmpty, "parent of top-level DeepPath is not defined"); tl }
    }
  }
  export DeepPath.DeepPath

  class LocatedArchive(val archive: Archive, val location: DeepPath) extends java.io.Closeable {
    export archive.close

    private[Extractor] class PlannedEntry(val entry: archive.Entry, val archiveSubpath: os.SubPath, val validator: Validator, val isNestedArchive: Boolean)
  }

  class ExtractionContext(val stagingRoot: os.Path, stagingDirsNested: os.Path) {
    import scala.jdk.CollectionConverters.*
    val crcCache = (new java.util.concurrent.ConcurrentHashMap[DeepPath, Long]()).asScala
    private val stableIdCache = new java.util.concurrent.ConcurrentHashMap[DeepPath, Int]()
    private val stableIdCount = java.util.concurrent.atomic.AtomicInteger(0)
    /** an ephemeral short ID, e.g. for use as a temporary storage path for the duration of this context */
    private def getStableId(deepPath: DeepPath): Int = {
      // unlike Scala's concurrent Map, Java's ConcurrentHashMap this invokes the mapping function at most once
      stableIdCache.computeIfAbsent(deepPath, _ => stableIdCount.incrementAndGet())
    }
    def getStableTempExtractionDir(deepPath: DeepPath): os.Path =
      stagingDirsNested / getStableId(deepPath).toString
    // TODO move other contextual info here such as stagingRoot, stagingDirsNested and maybe hints
  }
}

class Extractor(logger: Logger, context: ExtractionContext) {

  /** Creates an Archive instance from a file or byte channel, given some
    * additional hints like Clickteam version or archive filenames.
    */
  class ArchiveWrapper(hints: Option[JD.ArchiveType]) {
    def apply(file: java.io.File, deepPath: DeepPath, fallbackFilename: Option[String]): LocatedArchive = {
      fromFormat(categorize(file.getName, fallbackFilename), file, fallbackFilename.getOrElse(file.getName), deepPath)
    }
    def apply(channel: SeekableByteChannel, deepPath: DeepPath, filename: String): LocatedArchive = {
      fromFormat(categorize(filename, fallbackFilename = None), channel, filename, deepPath)
    }

    private def fromFormat(format: ArchiveFormat, input: java.io.File | SeekableByteChannel, overrideFilename: String, deepPath: DeepPath): LocatedArchive = {
      val archive: Archive =
        import ArchiveFormat.*
        format match {
          case Nonarchive =>
            Archive.WrappedNonarchive(
              input match { case file: java.io.File => os.Path(file.getAbsolutePath()); case channel: SeekableByteChannel => channel },
              overrideFilename,
            )
          case Zip | Jar =>
            Archive.WrappedZip(
              input,
              isJar = format == Jar,
              checkCrc = (channel, entry) => {
                val crcExpected = entry.getCrc()
                val entryName = entry.getName
                if (crcExpected != -1L) {
                  val cacheKey = deepPath +> entryName
                  context.crcCache.get(cacheKey) match {
                    case Some(crcCached) if crcCached == crcExpected =>  // no issue
                      logger.debug(f"CRC32 $crcCached%08X (cached) verified: ${entryName}, cache key: ${cacheKey.displayString}")
                    case _ =>  // not cached or mismatch
                      val crcActual = Archive.WrappedZip.computeChannelCrc(channel)
                      if (crcActual != crcExpected) {
                        throw new java.util.zip.ZipException(f"CRC32 checksum does not match for zip entry: ${entryName}, CRC32: $crcActual%08X, expected: $crcExpected%08X, size: ${entry.getSize()}")
                      } else {
                        logger.debug(f"CRC32 $crcActual%08X verified: ${entryName}")
                        context.crcCache(cacheKey) = crcActual
                      }
                  }
                }
              },
            )
          case SevenZip => Archive.Wrapped7z(input)
          case ClickteamExe =>
            val file = input match {
              case file: java.io.File => file
              case channel: SeekableByteChannel =>
                // Normally `stagingDirsNested/deepPath.getStableId` would represent files
                // extracted from that archive, not the archive itself, so use parent's stable ID.
                val file = context.getStableTempExtractionDir(deepPath.parent) / overrideFilename
                Archive.writeByteChannelToFile(channel, file, overwrite = false)
                file.toIO
            }
            // Since clickteam extraction depends on hints, we do not reuse
            // previously extracted exe files, but instead create a randomized
            // extraction folder.
            // (TODO We could use `stagingDirsNested/deepPath.getStableId` but would have
            // to handle the case when files have already been extracted before.)
            val tempExtractionDir = os.temp.dir(context.stagingRoot, prefix = "exe", deleteOnExit = false)  // the parent stagingRoot is already temporary and will be deleted
            Extractor.tryExtractClickteam(file, tempExtractionDir, logger, clickteamVersion = hints.map(_.version).getOrElse(""))
          case RarOrNsisExe =>
            // If a platform does not support native 7z, this throws a RuntimeException
            // caused by a SevenZipNativeInitializationException which we cannot
            // reliably catch here, so just let it pass through with relevant info.
            Archive.native.Wrapped7zNative(input)
        }
      LocatedArchive(archive, deepPath)
    }

    private def categorize(filename: String, fallbackFilename: Option[String]): ArchiveFormat = {
      val lcNames: Seq[String] = Seq(filename.toLowerCase(java.util.Locale.ENGLISH)) ++ fallbackFilename.map(_.toLowerCase(java.util.Locale.ENGLISH))
      if (lcNames.exists(_.endsWith(".exe")) && hints.exists(_.format.equalsIgnoreCase(JD.ArchiveType.clickteamFormat))) {
        ArchiveFormat.ClickteamExe
      } else if (lcNames.exists(_.endsWith(".exe")) || lcNames.exists(_.endsWith(".rar"))) {
        ArchiveFormat.RarOrNsisExe
      } else if (lcNames.exists(_.endsWith(".7z"))) {
        ArchiveFormat.SevenZip
      } else {
        filenameMatching(Constants.sc4fileTypePattern, filename, fallbackFilename) match {
          case Some(_) => ArchiveFormat.Nonarchive
          case None =>
            if (lcNames.exists(_.endsWith(".jar"))) ArchiveFormat.Jar
            else ArchiveFormat.Zip
        }
      }
    }

    private def filenameMatching(pattern: java.util.regex.Pattern, filename: String, fallbackFilename: Option[String]): Option[String] = {
      if (fallbackFilename.exists(filename => pattern.matcher(filename).find()))
        fallbackFilename  // For remote files, fallbackFilename is extracted from HTTP header.
      else if (pattern.matcher(filename).find())
        Some(filename)  // For local `file://` files, we rely on correct file extensions instead.
      else None
    }
  }

  /** Extracts files from the archive that match the inclusion/exclusion recipe, including one level of nested archives.
    * Returns the files that have been extracted and the patterns that have matched. */
  def extract(
    archiveFile: java.io.File,
    fallbackFilename: Option[String],
    destination: os.Path,
    recipe: Extractor.InstallRecipe,
    hints: Option[JD.ArchiveType],
    validate: Boolean,
  ): (Chunk[ExtractedItem], Set[Pattern]) = try {
    val (usedPatternsBuilder, predicate, nestedArchivePredicate) = recipe.makeAcceptancePredicates(validate = validate)  // tracks used patterns to warn about unused patterns
    val wrapper = ArchiveWrapper(hints)
    val archiveDeepPath = DeepPath(archiveFile)
    scala.util.Using.resource(wrapper(archiveFile, archiveDeepPath, fallbackFilename)) { archive =>
      val extracted =
        ExtractionTask(predicate, destination, logger,
          nesting = Option.when(archive.archive.canHaveNested)(
            NestingPolicy(
              predicate = nestedArchivePredicate,
              destination = context.getStableTempExtractionDir(archive.location),
              wrapper,
              extractEntriesTask = ExtractionTask(predicate, destination, logger, nesting = None),
            )
          ),
        ).run(archive)
      (extracted, usedPatternsBuilder.result())
    }
  } catch {
    case e: ExtractionFailed => throw e
    case e: (NotADbpfFile | ChecksumError) => throw new ExtractionFailed(s"""Failed to extract "$archiveFile".""", e.getMessage)
    case e: InvalidArchiveSubpath => throw new ExtractionFailed(s"""Failed to read some file(s) from "$archiveFile".""",
      s"""The file "${e.path}" cannot be extracted. This can happen when a file name contains illegal characters. Please report the problem. Original error: ${e.getCause}""",
    )
    case e: java.io.IOException => logger.debugPrintStackTrace(e); throw new ExtractionFailed(s"""Failed to extract "$archiveFile".""", e.getMessage)
  }
}
