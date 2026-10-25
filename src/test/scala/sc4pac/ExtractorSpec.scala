package io.github.memo33.sc4pac

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import net.sf.sevenzipjbinding as SZ
import java.nio.channels.SeekableByteChannel

import Extractor.{ExtractedItem, ExtractionTask, NestingPolicy, ExtractionContext, DeepPath}
import Archive.{WrappedFolder, Wrapped7z, native, WrappedZip, WrappedNonarchive}
import JsonData as JD

class ExtractorSpec extends AnyWordSpec with Matchers {

  /** For testing, create archive file using native SZ library. */
  def createArchive(in: os.Path, archiveFile: os.Path, format: SZ.ArchiveFormat): Unit = {
    val files: IndexedSeq[os.Path] = os.walk(in)

    class MyCreateCallback extends SZ.IOutCreateCallback[SZ.IOutItemAllFormats] {
      def setOperationResult(operationResultOk: Boolean): Unit = {}
      def setTotal(total: Long): Unit = {}
      def setCompleted(complete: Long): Unit = {}

      def getItemInformation(i: Int, outItemFactory: SZ.impl.OutItemFactory[SZ.IOutItemAllFormats]): SZ.IOutItemAllFormats = {
        val item = outItemFactory.createOutItem()
        if (os.isDir(files(i))) {
          item.setPropertyIsDir(true)
        } else {
          item.setDataSize(os.size(files(i)))
        }
        item.setPropertyPath(files(i).subRelativeTo(in).toString())
        item
      }

      def getStream(i: Int): SZ.ISequentialInStream = {
        if (!os.isFile(files(i))) {
          null
        } else {
          new SZ.impl.InputStreamSequentialInStream(os.read.inputStream(files(i)))
        }
      }
    }

    scala.util.Using.resource(SZ.SevenZip.openOutArchive(format)) { outArchive =>
      if (outArchive.isInstanceOf[SZ.IOutFeatureSetLevel]) {
        outArchive.asInstanceOf[SZ.IOutFeatureSetLevel].setLevel(5)
      }
      scala.util.Using.resource(new java.io.RandomAccessFile(archiveFile.toIO, "rw")) { raf =>
        outArchive.createArchive(new SZ.impl.RandomAccessFileOutStream(raf), files.size, new MyCreateCallback())
      }
    }
  }

  def withTempDir(testCode: (os.Path) => Any): Any = {
    val tmpDir = os.temp.dir(os.pwd / "target", prefix = "test-tmp")
    try testCode(tmpDir)
    finally os.remove.all(tmpDir)
  }

  def createSampleFiles(in: os.Path): Seq[os.Path] = {
    val files = Seq(
      in / "common" / "prefix" / "a.SC4Model" -> "DBPF dummy",
      in / "common" / "prefix" / "b" / "dollars$$ and spaces.SC4Lot" -> "DBPF dummy",
      in / "common" / "prefix" / "c" / "c" / "c.SC4Lot" -> "DBPF dummy",
      in / "common" / "prefix" / "c" / "d" / "d.SC4Lot" -> "DBPF dummy",
      in / "common" / "prefix" / "c" / "e.SC4Model" -> "DBPF dummy",
      in / "common" / "prefix" / "c" / "f.SC4Desc" -> "DBPF dummy",
      in / "common" / "prefix" / "c" / "g.dat" -> "DBPF dummy",
      in / "common" / "prefix" / "c" / "h.dll" -> "MZ dll dummy",
      in / "common" / "prefix" / "c" / "straße.dat" -> "DBPF dummy",  // for CP437 encoding test
    )
    val ignoredFiles = Seq(
      in / "readme.txt" -> "dummy",
      in / "common" / "readme.md" -> "dummy",
      in / "common" / "prefix" / "license" -> "dummy",
    )
    for ((f, content) <- (files ++ ignoredFiles)) {
      os.makeDir.all(f / os.up)
      os.write(f, content)
    }
    files.map(_._1)
  }

  def withSampleFiles(testCode: (os.Path, os.Path, Seq[os.Path]) => Any): Any = withTempDir { (tmpDir) =>
    val out = tmpDir / "out"
    val in = tmpDir / "in"
    val files = createSampleFiles(in)
    testCode(in, out, files)
  }

  val assetRef = JD.AssetReference("dummy", withChecksum = Seq(JD.IncludeWithChecksum("h.dll", JD.Checksum.stringToBytes("07a3036cfb4e1705969b4fa8ccf5e28eac0fa6df598b81e020592d6a6041a9fd"))))

  def createPredicate(assetRef: JD.AssetReference = assetRef) = {
    val (recipe, warnings) = Extractor.InstallRecipe.fromAssetReference(assetRef, variant = Map.empty)
    val (usedPatternsBuilder, predicate, predicateNested) = recipe.makeAcceptancePredicates(validate = true)
    predicate
  }

  def extractByPredicate(wrappedArchive: Archive[?], destination: os.Path, predicate: Extractor.Predicate): zio.Chunk[ExtractedItem] =
    ExtractionTask(predicate, destination, CliLogger(), nesting = None).run(wrappedArchive, DeepPath("dummy"))

  "Extraction" should {
    "support mixed levels of subfolders (Clickteam/folder)" in withSampleFiles { (in, out, files) =>
      val wrappedArchive = WrappedFolder(in)  // Clickteam installers are first fully extracted into a folder which is then wrapped
      extractByPredicate(wrappedArchive, out, createPredicate())
      os.exists(out).shouldBe(true)
      os.walk(out).filter(os.isFile(_)).map(_.subRelativeTo(out)).sorted
        .shouldBe(files.map(_.subRelativeTo(in / "common" / "prefix")).sorted)
    }

    "support mixed levels of subfolders (7z)" in withSampleFiles { (in, out, files) =>
      val archiveFile = in / os.up / "in.7z"
      createArchive(in, archiveFile, SZ.ArchiveFormat.SEVEN_ZIP)
      val wrappedArchive = Wrapped7z(archiveFile.toIO)
      extractByPredicate(wrappedArchive, out, createPredicate())
      os.exists(out).shouldBe(true)
      os.walk(out).filter(os.isFile(_)).map(_.subRelativeTo(out)).sorted
        .shouldBe(files.map(_.subRelativeTo(in / "common" / "prefix")).sorted)
    }

    for ((format, suffix) <- Seq(SZ.ArchiveFormat.SEVEN_ZIP -> "7z", SZ.ArchiveFormat.TAR -> "tar")) {
      s"support mixed levels of subfolders ($suffix native)" in withSampleFiles { (in, out, files) =>
        val archiveFile = in / os.up / s"in.$suffix"
        createArchive(in, archiveFile, format)
        val wrappedArchive = native.Wrapped7zNative(archiveFile.toIO)
        extractByPredicate(wrappedArchive, out, createPredicate())
        os.exists(out).shouldBe(true)
        os.walk(out).filter(os.isFile(_)).map(_.subRelativeTo(out)).sorted
          .shouldBe(files.map(_.subRelativeTo(in / "common" / "prefix")).sorted)
      }
    }

    def compressZipFile(sourceDir: os.Path, output: os.Path, encoding: String): Unit = {
      import org.apache.commons.compress.archivers.zip.*
      util.Using.resource(new ZipArchiveOutputStream(new java.io.FileOutputStream(output.toIO))) { out =>
        out.setEncoding(encoding)
        for (p <- os.walk(sourceDir)) {
          val e = out.createArchiveEntry(p.toIO, p.subRelativeTo(sourceDir).toString)
          e.setSize(os.size(p))
          out.putArchiveEntry(e)
          if (os.isFile(p)) {
            out.write(os.read.bytes(p))
          }
          out.closeArchiveEntry()
        }
      }
    }

    for (suffix <- Seq("zip", "jar", "rar")) {
      s"support mixed levels of subfolders ($suffix)" in withSampleFiles { (in, out, files) =>
        val archiveFile = in / os.up / s"in.$suffix"
        // os.zip(archiveFile, Seq(in))  // using SZ below instead allows setting encoding
        compressZipFile(in, archiveFile, encoding = if (suffix == "zip") "CP437" else "UTF-8")  // (fake test for .rar files)
        val wrappedArchive = WrappedZip(archiveFile.toIO, isJar = suffix != "zip")
        extractByPredicate(wrappedArchive, out, createPredicate())
        os.exists(out).shouldBe(true)
        os.walk(out).filter(os.isFile(_)).map(_.subRelativeTo(out)).sorted
          .shouldBe(files.map(_.subRelativeTo(in / "common" / "prefix")).sorted)
      }
    }

    "support plain files" in withSampleFiles { (in, out, files) =>
      for (f <- files) {
        val wrappedArchive = WrappedNonarchive(f, f.last)
        extractByPredicate(wrappedArchive, out, createPredicate())
      }
      os.exists(out).shouldBe(true)
      os.walk(out).filter(os.isFile(_)).map(_.subRelativeTo(out)).sorted
        .shouldBe(files.map(f => f.subRelativeTo(f / os.up)).sorted)
    }

    for (suffix <- Seq("jar", "ZIP", "7z", "rar", "exe")) {
      s"support nested archives ($suffix)" in withSampleFiles { (in, out, files) =>
        val nestedFile = in / os.up / s"in.$suffix"
        if (suffix == "7z") {
          createArchive(in, nestedFile, SZ.ArchiveFormat.SEVEN_ZIP)
        } else {
          // rar and NSIS exe files are extracted with generic 7z-native: we fake this test by passing a zip file
          os.zip(nestedFile, Seq(in))
        }
        val archiveFile = in / os.up / s"in.$suffix.zip"
        os.zip(archiveFile, Seq(nestedFile))
        val jarsDir = in / os.up / "jars"
        os.makeDir.all(jarsDir)

        val recipe = Extractor.InstallRecipe.fromAssetReference(assetRef, variant = Map.empty)._1
        Extractor(CliLogger(), stagingRoot = out, ExtractionContext())
          .extract(archiveFile.toIO, fallbackFilename = None, out, recipe, Some(Extractor.JarExtraction(jarsDir)), hints = None, validate = true)

        os.exists(out).shouldBe(true)
        os.walk(out).filter(os.isFile(_)).map(_.subRelativeTo(out)).sorted
          .shouldBe(files.map(_.subRelativeTo(in / "common" / "prefix")).sorted)
        os.walk(jarsDir).filter(os.isFile(_)).map(_.subRelativeTo(jarsDir)).sorted
          .shouldBe(Seq(os.SubPath(nestedFile.last)))
      }
    }

    s"not support more than 1 level of nesting" in withSampleFiles { (in, out, files) =>
      val nestedFile = in / os.up / s"in.zip"
      os.zip(nestedFile, Seq(in))
      val nestedFile2 = in / os.up / s"in.zip.jar"
      os.zip(nestedFile2, Seq(nestedFile))
      val archiveFile = in / os.up / s"in.zip.jar.zip"
      os.zip(archiveFile, Seq(nestedFile2))
      val jarsDir = in / os.up / "jars"
      os.makeDir.all(jarsDir)

      val recipe = Extractor.InstallRecipe.fromAssetReference(assetRef, variant = Map.empty)._1
      Extractor(CliLogger(), stagingRoot = out, ExtractionContext())
        .extract(archiveFile.toIO, fallbackFilename = None, out, recipe, Some(Extractor.JarExtraction(jarsDir)), hints = None, validate = true)

      os.exists(out).shouldBe(false)
    }

    "not extract DLL with checksum error" in withSampleFiles { (in, out, files) =>
      val wrappedArchive = WrappedFolder(in)
      val assetRef2 = assetRef.copy(withChecksum = Seq(JD.IncludeWithChecksum("h.dll", JD.Checksum.stringToBytes("0000000000000000000000000000000000000000000000000000000000000000"))))
      intercept[Exception](
        extractByPredicate(wrappedArchive, out, createPredicate(assetRef2))
      ) shouldBe a[error.ChecksumError]
    }

    "not extract DLL without checksum" in withSampleFiles { (in, out, files) =>
      val wrappedArchive = WrappedFolder(in)
      val assetRef2 = assetRef.copy(withChecksum = Seq.empty, include = Seq("h.dll"))
      extractByPredicate(wrappedArchive, out, createPredicate(assetRef2))
      os.exists(out).shouldBe(false)  // nothing matched, so out is not created
    }

    "not extract non-DBPF files" in withSampleFiles { (in, out, files) =>
      val wrappedArchive = WrappedFolder(in)
      val assetRef2 = assetRef.copy(withChecksum = Seq.empty, include = Seq("readme.txt"))
      extractByPredicate(wrappedArchive, out, createPredicate(assetRef2))
      os.exists(out).shouldBe(false)  // nothing matched, so out is not created
    }

    "not extract archive with checksum error" ignore {
      // this is a property of the FileCache/Downloader, not the Extractor, so needs to be tested elsewhere
      // See ApiSpecZIO: /update (invalid asset checksum)
    }

    "read uncompressed nested zip files directly without extracting" in withTempDir { (tmpDir) =>
      val in = tmpDir / "in"
      val archiveFile = in / "outer-with-stored-inner.zip"
      util.Using.resource(getClass.getResourceAsStream(s"/${archiveFile.last}")) { input =>
        os.write(archiveFile, input, createFolders = true)
      }
      val archive = Archive.WrappedZip(archiveFile.toIO, isJar = false)
      val archiveDeepPath = DeepPath(archiveFile)
      val out = tmpDir / "out"
      val predicate: Extractor.Predicate = (subpath) => Option.when(
        subpath.last.endsWith(".dat")
      )(Extractor.NoopValidator)
      val predicate2: Extractor.Predicate = (subpath) => Option.when(
        subpath.last.endsWith(".zip") ||
        subpath.last.endsWith(".7z") ||
        subpath.last.endsWith(".exe")
      )(Extractor.NoopValidator)
      val logger = CliLogger()
      val extractor = Extractor(logger, stagingRoot = out, ExtractionContext())
      val wrapped = Seq.newBuilder[String]
      val wrapper = new extractor.ArchiveWrapper(hints = None) {
        override def apply(file: java.io.File, deepPath: DeepPath, fallbackFilename: Option[String]): Archive[?] =
          throw new AssertionError("should not create archive from file, but from channel")
        override def apply(channel: SeekableByteChannel, deepPath: DeepPath, filename: String): Archive[?] = {
          wrapped += filename
          deepPath.shouldBe(archiveDeepPath +> filename)
          super.apply(channel, deepPath, filename)
        }
      }
      val extracted: zio.Chunk[os.Path] =
        ExtractionTask(
          predicate, destination = out, logger, nesting = Some(NestingPolicy(  // files from outer archive
            predicate2, destination = out, wrapper, ExtractionTask(  // nested archives
              predicate, destination = out, logger, nesting = None,  // files from nested archives
            ),
          )),
        ).run(archive, archiveDeepPath).map(_.path)
      val expected = Seq("zip", "7z", "exe").map(fmt => out / s"hello-inside-stored-$fmt.dat").sorted
      extracted.sorted.shouldBe(expected)
      os.list(out).sorted.shouldBe(expected)
      wrapped.result().sorted.shouldBe(Seq("zip", "7z", "exe").map(fmt => s"stored-inner-archive.$fmt").sorted)
    }

    "handle conditional variants" in {
      val assetRef = JD.AssetReference("dummy", include = Seq("always.dat"), withConditions = Seq(
        JD.IncludeWithConditions(ifVariant = Map("nightmode" -> "standard"), include = Seq("MN.SC4Model")),
        JD.IncludeWithConditions(ifVariant = Map("nightmode" -> "dark", "style" -> "style1"), include = Seq("DN.SC4Model")),
        JD.IncludeWithConditions(ifVariant = Map("nightmode" -> "dark", "style" -> "style2"), include = Seq("DN2.SC4Model")),
        JD.IncludeWithConditions(ifVariant = Map("driveside" -> "right", "style" -> "style1"), include = Seq("RHD.dat")),
        JD.IncludeWithConditions(ifVariant = Map("driveside" -> "right", "style" -> "style2"), include = Seq("RHD2.dat")),
        JD.IncludeWithConditions(ifVariant = Map("driveside" -> "left", "capacity" -> "standard"), include = Seq("LHD.dat")),
        JD.IncludeWithConditions(ifVariant = Map("driveside" -> "left", "capacity" -> "quadrupled"), include = Seq("LHD4.dat")),
      ))
      for (_ <- 1 to 5) {
        val randomVariant = scala.util.Random.shuffle(assetRef.withConditions.flatMap(_.ifVariant.iterator)).toMap
        val recipe = Extractor.InstallRecipe.fromAssetReference(assetRef, variant = randomVariant)._1
        val accepts: Extractor.Predicate = recipe.makeAcceptancePredicates(validate = false)._2
        def check(filename: String, condition: Boolean) = {
          withClue(s"$randomVariant $filename") {
            accepts(os.SubPath(filename)).isDefined.shouldBe(condition)
          }
        }
        check("always.dat", true)
        check("never.dat", false)
        check("MN.SC4Model", randomVariant("nightmode") == "standard")
        check("DN.SC4Model", randomVariant("nightmode") == "dark" && randomVariant("style") == "style1")
        check("DN2.SC4Model", randomVariant("nightmode") == "dark" && randomVariant("style") == "style2")
        check("RHD.dat", randomVariant("driveside") == "right" && randomVariant("style") == "style1")
        check("RHD2.dat", randomVariant("driveside") == "right" && randomVariant("style") == "style2")
        check("LHD.dat", randomVariant("driveside") == "left" && randomVariant("capacity") == "standard")
        check("LHD4.dat", randomVariant("driveside") == "left" && randomVariant("capacity") == "quadrupled")
      }
    }

  }
}
