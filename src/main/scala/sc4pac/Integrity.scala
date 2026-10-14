package io.github.memo33
package sc4pac

import scala.collection.immutable.{ArraySeq, SortedSet}
import com.dynatrace.hash4j.hashing.Hashing
import zio.{ZIO, Task, IO}
import sc4pac.JsonData as JD

class Integrity(fileSys: service.FileSystem) {

  /** Computes a deterministic directory hash by sorting the relative paths and
    * then treating them like a *flattened* merkle tree.
    * We ignore file modes, file sizes, and empty directories, and do not work
    * recursively but flatten paths instead.
    * Format of each serialized entry:
    * <subpath>\0<file-content-hash>
    * Here, `files` must not contain directories.
    */
  private def computeRapid3DirHashRaw(unique: SortedSet[os.SubPath], base: os.Path): IO[java.io.IOException, ArraySeq[Byte]] =
    ZIO.attemptBlockingIO {
      // The hash algorithm does not need to be cryptographic, as we only hash
      // locally stored files against locally stored hash values to check
      // against accidental file modifications by the user.
      val pkgHasher = Hashing.rapidhashV3.hashStream()
      val fileHasher = Hashing.rapidhashV3.hashStream()
      val buffer = new Array[Byte](Constants.bufferSizeExtract)
      for (subpath <- unique) {
        fileHasher.reset()
        scala.util.Using.resource(fileSys.newInputStream(base / subpath)) { in =>
          var count = 0
          while ({ count = in.read(buffer); count != -1 }) {
            fileHasher.putBytes(buffer, 0, count): Unit
          }
        }
        pkgHasher.putBytes(subpath.toString.getBytes(java.nio.charset.StandardCharsets.UTF_8))  // plain bytes instead of putStringUTF8 to avoid its extra logic
        pkgHasher.putByte(0)  // null terminator
        pkgHasher.putLong(fileHasher.getAsLong())
      }
      JD.Checksum.longToBytes(pkgHasher.getAsLong())
    }

  /** Compute the package hash exactly over the given files (no directories allowed).
    */
  def computePackageHash(files: Seq[os.SubPath], pluginsRoot: os.Path): IO[java.io.IOException, JD.PackageHash] = {
    val unique = files.to(SortedSet)
    for {
      hash <- computeRapid3DirHashRaw(unique, base = pluginsRoot)
    } yield JD.PackageHash(
      numFiles = unique.size,
      rapid3 = hash,
      extraFiles = files.iterator.filterNot(Constants.isSc4FileType).to(SortedSet),
    )
  }

  /** Walk down the directories and list the files that are relevant to SC4,
    * to include them in a package hash computation.
    */
  private def listPkgHashRelevantFiles(filesOrDirs: Seq[os.SubPath], pluginsRoot: os.Path, extraHashFiles: Set[os.SubPath]): IO[java.io.IOException, SortedSet[os.SubPath]] = {
    ZIO.attemptBlockingIO {
      (for {
        topSubpath <- geny.Generator.from(filesOrDirs)
        topPath = pluginsRoot / topSubpath
        if !(topSubpath.segments0.length == 1 && Constants.isIni(topPath))  // ignore .ini files from the plugins root, as these are moved and edited by users
        path <- os.walk(topPath,
                  includeTarget = true,  // also works with files, not just directories
                  followLinks = true,  // e.g. DLLs
                  maxDepth = Constants.pkgHashMaxDepth,  // 20 (safe-guard)
                )
        subpath = path.subRelativeTo(pluginsRoot)  // we expect all sc4pac-installed files to be *inside* the plugins folder
        keep =
          if (os.isDir(path)) {
            false
          } else if (Constants.isSc4FileType(path)) {
            true // dbpf file types and DLLs
          } else if (extraHashFiles.contains(subpath)) {
            true  // all non-sc4 file types installed explicitly, e.g. .exe installers
          } else if (Extractor.DbpfValidator.hasDbpfSignatureSync(path)) {
            true  // e.g. .sav files
          } else {
            false  // files not usually related to SC4, e.g. irrelevant files created by file explorers
          }
        if keep
      } yield subpath).toBuffer.to(SortedSet)
    }
  }

  /** Recompute a package hash over the installed files of a package (by walking
    * down the given directories), and compare it against the given pkgHash.
    */
  def verifyPackageHash(pkgHash: JD.PackageHash, filesOrDirs: Seq[os.SubPath], pluginsRoot: os.Path): IO[java.io.IOException, Boolean] = {
    for {
      inputs <- listPkgHashRelevantFiles(filesOrDirs, pluginsRoot = pluginsRoot, extraHashFiles = pkgHash.extraFiles)
      actual <- ZIO.when(inputs.size == pkgHash.numFiles) { computeRapid3DirHashRaw(inputs, base = pluginsRoot) }
    } yield actual.exists(_ == pkgHash.rapid3)
  }  // TODO consider reporting any other unexpected files (e.g. exe, so, dylib, bat, cmd) as contamination warning, but not whitelisted harmless files like Thumbs.db

}

object Integrity {
  val live: zio.URLayer[service.FileSystem, Integrity] = zio.ZLayer.fromFunction(Integrity.apply)
}
