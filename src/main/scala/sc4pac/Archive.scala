package io.github.memo33
package sc4pac

import java.nio.channels.SeekableByteChannel
import java.nio.file.StandardOpenOption
import zio.Chunk
import org.apache.commons.compress.archivers.zip.{ZipFile, ZipArchiveEntry}
import org.apache.commons.compress.archivers.sevenz.{SevenZFile, SevenZArchiveEntry}
import org.apache.commons.io.IOUtils

import Archive.EntryAccess

trait Archive[A] extends AutoCloseable {
  /** Enumerate all entries contained in the archive. */
  def iterateEntries: Iterator[A]
  /** The stringified subpath of the entry within the archive. */
  def getEntryPath(entry: A): String
  def isDirectory(entry: A): Boolean
  def isUnixSymlink(entry: A): Boolean
  def canHaveNested: Boolean = true

  protected def extractEntry(entry: A, target: os.Path, overwrite: Boolean): Unit
  protected def entryAsSeekableByteChannel(entry: A): Option[SeekableByteChannel] = None

  def visitSelectedEntries[A2, B](entries: Chunk[A2])(getEntry: A2 => A)(handleEntry: A2 => EntryAccess[B]): Chunk[B] = {
    def go(entry: A, action: EntryAccess[B]): Option[B] = action match {
      case EntryAccess.ExtractFile(target, overwrite, onComplete) =>
        if (overwrite || !os.exists(target)) {
          extractEntry(entry, target, overwrite = overwrite)
        }
        Some(onComplete(target))
      case EntryAccess.WithByteChannel(use, fallback) =>
        entryAsSeekableByteChannel(entry) match {
          case Some(channel) =>
            try {
              Some(use(channel))
            } finally {
              channel.close()
            }
          case None =>
            go(entry, fallback)
        }
      case EntryAccess.Skip =>
        None
    }
    entries.flatMap { entry =>
      go(getEntry(entry), handleEntry(entry))
    }
  }
}

object Archive {

  /** The action to perform on an archive entry when visiting it. */
  enum EntryAccess[+B] {
    case ExtractFile(target: os.Path, overwrite: Boolean, onComplete: os.Path => B)
    case WithByteChannel(use: SeekableByteChannel => B, fallback: ExtractFile[B] | Skip.type)
    case Skip
  }

  private class FileSliceChannel(path: java.nio.file.Path, offset: Long, val size: Long) extends SeekableByteChannel {
    require(offset >= 0 && size >= 0, "Offset and size cannot be negative")
    private val channel = java.nio.file.Files.newByteChannel(path).position(offset)
    private var pos: Long = 0L
    def isOpen: Boolean = channel.isOpen
    def close(): Unit = channel.close()
    def position(): Long = pos
    def position(newPosition: Long): this.type = {
      if (newPosition < 0) throw new IllegalArgumentException("Position cannot be negative")
      else {  // newPosition > size is allowed according to spec
        channel.position(offset + newPosition)
        pos = newPosition
        this
      }
    }
    def read(dst: java.nio.ByteBuffer): Int = {
      val remainingToRead = size - pos
      if (remainingToRead <= 0) -1
      else {
        val count =
          if (remainingToRead >= dst.remaining()) {
            channel.read(dst)
          } else {
            val origLimit = dst.limit()
            dst.limit(dst.position() + remainingToRead.toInt)  // 0 < remainingToRead < dst.remaining(), so fits into int
            try {
              channel.read(dst)
            } finally {
              dst.limit(origLimit): Unit
            }
          }
        if (count > 0) pos += count
        count
      }
    }
    def truncate(size: Long): SeekableByteChannel = throw new UnsupportedOperationException("Truncate not supported")
    def write(src: java.nio.ByteBuffer): Int = throw new UnsupportedOperationException("Write not supported")
    def newFromOffset(offset: Long, size: Long): FileSliceChannel =
      FileSliceChannel(path, offset = this.offset + offset, size = size)
  }

  /* Wrapper for reading from normal folders. This could be useful if we're
   * reading from the local filesystem, or if we're using third party tools -
   * such as cicdec - for unzipping unknown archives.
   */
  class WrappedFolder(folder: os.Path) extends Archive[os.Path] {
    def close(): Unit = {}
    def iterateEntries = os.walk(folder).iterator
    def getEntryPath(entry: os.Path) = entry.subRelativeTo(folder).toString
    def isDirectory(entry: os.Path) = os.isDir(entry)
    def isUnixSymlink(entry: os.Path) = os.isLink(entry)
    protected def extractEntry(src: os.Path, target: os.Path, overwrite: Boolean): Unit = {
      os.makeDir.all(target / os.up)
      os.copy.over(src, target, replaceExisting = overwrite)
    }
  }

  /** A single .dat/.dll/.sc4* file that can just be copied to the target with a
    * new name. The name of input file itself is not meaningful as it comes from the URL in the file cache.
    */
  class WrappedNonarchive(input: os.Path | SeekableByteChannel, filename: String) extends Archive[Unit] {
    def close(): Unit = {}
    def iterateEntries = Iterator(input: Unit)
    def getEntryPath(entry: Unit) = filename
    def isDirectory(entry: Unit) = false
    def isUnixSymlink(entry: Unit) = false
    override def canHaveNested = false
    protected def extractEntry(entry: Unit, target: os.Path, overwrite: Boolean): Unit =
      input match {
        case src: os.Path => os.copy.over(src, target, replaceExisting = overwrite)
        case channel: SeekableByteChannel => writeByteChannelToFile(channel, target, overwrite = overwrite)
      }
  }

  private def writeOptions(overwrite: Boolean) =
    if (overwrite) Seq(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
    else Seq(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)

  private def extractEntryCommons(entryIn: java.io.InputStream, target: os.Path, overwrite: Boolean): Unit = {
    os.makeDir.all(target / os.up)  // prepares extraction (we know that entry refers to a file, not a directory)
    scala.util.Using.resources(entryIn, java.nio.file.Files.newOutputStream(target.toNIO, writeOptions(overwrite)*)) { (in, out) =>
      IOUtils.copy(in, out, Constants.bufferSizeExtract)
      ()
    }
  }

  def writeByteChannelToFile(channel: SeekableByteChannel, target: os.Path, overwrite: Boolean): Unit = {
    channel.position(0)
    scala.util.Using.resource(java.nio.channels.Channels.newInputStream(channel)) { input =>
      extractEntryCommons(input, target: os.Path, overwrite = overwrite)
    }
  }

  private lazy val CP437 = java.nio.charset.Charset.forName("CP437")

  object WrappedZip {
    def apply(input: java.io.File | SeekableByteChannel, isJar: Boolean): WrappedZip = {
      // See https://commons.apache.org/proper/commons-compress/zip.html#Encoding
      // and https://github.com/memo33/sc4pac-tools/issues/51
      // - Jar files always use UTF-8.
      // - Zip files traditionally use only CP437, but will use UTF-8 if the "language encoding flag" is set,
      //   regardless of the charset we choose here.
      // - (Non-standard archivers might encode non-ASCII characters in other encodings,
      //   such as the platform default, but that is non-standard and should be rare.)
      val charset = if (isJar) java.nio.charset.StandardCharsets.UTF_8 else CP437
      val archive =
        (input match {
          case file: java.io.File => ZipFile.builder().setFile(file)
          case channel: SeekableByteChannel => ZipFile.builder().setSeekableByteChannel(channel)
        }).setCharset(charset).get()
      new WrappedZip(archive, underlying = input)
    }
    def computeChannelCrc(channel: SeekableByteChannel): Long = {
      val origPos = channel.position()
      try {
        channel.position(0)
        val crc = new java.util.zip.CRC32()
        val buf = java.nio.ByteBuffer.allocate(Constants.bufferSizeExtract)
        while (channel.read(buf) != -1) {
          buf.flip()
          crc.update(buf)
          buf.clear(): Unit
        }
        crc.getValue()
      } finally {
        channel.position(origPos): Unit
      }
    }
  }
  class WrappedZip(archive: ZipFile, underlying: java.io.File | SeekableByteChannel) extends Archive[ZipArchiveEntry] {
    export archive.close
    import scala.jdk.CollectionConverters.*
    def iterateEntries = archive.getEntries.asScala
    def getEntryPath(entry: ZipArchiveEntry): String = entry.getName
    def isDirectory(entry: ZipArchiveEntry): Boolean = entry.isDirectory
    def isUnixSymlink(entry: ZipArchiveEntry) = entry.isUnixSymlink
    protected def extractEntry(entry: ZipArchiveEntry, target: os.Path, overwrite: Boolean): Unit =
      extractEntryCommons(archive.getInputStream(entry), target, overwrite)
    override protected def entryAsSeekableByteChannel(entry: ZipArchiveEntry): Option[SeekableByteChannel] = {
      if (entry.getMethod() == java.util.zip.ZipEntry.STORED
        && entry.getSize() == entry.getCompressedSize()
        && entry.isStreamContiguous()
      ) {
        val dataOffset = entry.getDataOffset()
        if (dataOffset < 0) None
        else (underlying match {
          case file: java.io.File => Some(new FileSliceChannel(file.toPath, dataOffset, entry.getSize()))
          case channel: FileSliceChannel => Some(channel.newFromOffset(dataOffset, entry.getSize()))
          case _: SeekableByteChannel => None  // there is no way to duplicate a generic channel
        }).map { channel =>
          // Since we read the uncompressed entry data directly, we manually check the CRC.
          // TODO Checking the CRC multiple times on the same file is too slow. Find a way to do it only once per Update for each asset.
          /*
          val crcExpected = entry.getCrc()
          if (crcExpected != -1) {
            val crcActual = WrappedZip.computeChannelCrc(channel)
            if (crcActual != crcExpected) {
              throw new java.util.zip.ZipException(f"CRC32 checksum does not match for zip entry: ${entry.getName}, CRC32: $crcActual%08X, expected: $crcExpected%08X, size: ${entry.getSize()}")
            } else {
              // System.err.println(f"CRC32 $crcActual%08X verified: ${entry.getName}")
            }
          }
          */
          channel
        }
      } else None
    }
  }

  object Wrapped7z {
    def apply(input: java.io.File | SeekableByteChannel): Wrapped7z = input match {
      case file: java.io.File => new Wrapped7z(SevenZFile.builder().setFile(file).get())
      case channel: SeekableByteChannel => new Wrapped7z(SevenZFile.builder().setSeekableByteChannel(channel).get())
    }
  }
  class Wrapped7z(archive: SevenZFile) extends Archive[SevenZArchiveEntry] {
    export archive.close
    import scala.jdk.CollectionConverters.*
    def iterateEntries = archive.getEntries.iterator.asScala
    def getEntryPath(entry: SevenZArchiveEntry): String = entry.getName
    def isDirectory(entry: SevenZArchiveEntry): Boolean = entry.isDirectory
    def isUnixSymlink(entry: SevenZArchiveEntry) = false
    protected def extractEntry(entry: SevenZArchiveEntry, target: os.Path, overwrite: Boolean): Unit =
      extractEntryCommons(archive.getInputStream(entry), target, overwrite)
  }

  object native {
    import net.sf.sevenzipjbinding as SZ

    object Wrapped7zNative {
      def apply(input: java.io.File | SeekableByteChannel): Wrapped7zNative = input match {
        case file: java.io.File =>
          val raf = new java.io.RandomAccessFile(file, "r")
          val inArchive = SZ.SevenZip.openInArchive(null /*autodetect format*/, new SZ.impl.RandomAccessFileInStream(raf))
          new native.Wrapped7zNative(inArchive) {
            override def close() = try super.close() finally raf.close()  // super might not close raf, so manually close it
          }
        case channel: SeekableByteChannel =>
          val inArchive = SZ.SevenZip.openInArchive(null /*autodetect format*/, new SeekableInStream(channel))
          new native.Wrapped7zNative(inArchive)
      }
    }
    class Wrapped7zNative(archive: SZ.IInArchive) extends Archive[Int] {
      def close() = archive.close()
      def iterateEntries = (0 until archive.getNumberOfItems()).iterator
      def getEntryPath(entry: Int) = archive.getProperty(entry, SZ.PropID.PATH).asInstanceOf[String]  // assumes that paths in archive are not null
      def isDirectory(entry: Int) = archive.getProperty(entry, SZ.PropID.IS_FOLDER).asInstanceOf[Boolean]
      def isUnixSymlink(entry: Int) = archive.getProperty(entry, SZ.PropID.SYM_LINK).asInstanceOf[Boolean]
      protected def extractEntry(entry: Int, target: os.Path, overwrite: Boolean): Unit =
        throw UnsupportedOperationException("Use visitSelectedEntries() instead of extractEntry() for 7z archives.")

      override def visitSelectedEntries[A2, B](entries: Chunk[A2])(getEntry: A2 => Int)(handleEntry: A2 => EntryAccess[B]): Chunk[B] = try {
        val postprocessed = Chunk.newBuilder[B]
        val getEntryInv = entries.map(a => getEntry(a) -> a).toMap

        archive.extract(entries.map(getEntry).toArray, /*testMode*/ false, new SZ.IArchiveExtractCallback {
          var index: Int = 0
          var out: java.io.Closeable = null
          var onCompleteCallback: Option[(os.Path, os.Path => B)] = None

          def getStream(index: Int, extractAskMode: SZ.ExtractAskMode) = {
            this.index = index
            this.onCompleteCallback = None
            if (extractAskMode != SZ.ExtractAskMode.EXTRACT)
              null
            else {
              def go(action: EntryAccess[B]): SZ.ISequentialOutStream = action match {
                case EntryAccess.Skip =>
                  null  // no extraction needed
                case EntryAccess.WithByteChannel(_, fallback) =>
                  go(fallback)  // byte channel not supported
                case EntryAccess.ExtractFile(target, overwrite, onComplete) =>
                  this.onCompleteCallback = Some((target, onComplete))
                  if (!overwrite && os.exists(target)) {
                    null  // these must still be post-processed, e.g. for nested archives
                  } else {
                    os.makeDir.all(target / os.up)  // prepares extraction (we know that entry refers to a file, not a directory)
                    val out = java.nio.file.Files.newOutputStream(target.toNIO, writeOptions(overwrite)*)
                    this.out = out
                    new SZ.ISequentialOutStream {
                      def write(data: Array[Byte]) = { out.write(data); data.length }
                    }
                  }
              }
              go(handleEntry(getEntryInv(index)))
            }
          }

          def setOperationResult(extractOperationResult: SZ.ExtractOperationResult): Unit = {
            try {
              if (out != null) {
                out.close()
                out = null
              }
            } catch {
              case e: java.io.IOException =>
                throw new SZ.SevenZipException(s"Failed to close extracted archive entry file: ${onCompleteCallback.map(_._1).getOrElse("<unknown>")}.", e)
            }
            if (extractOperationResult != SZ.ExtractOperationResult.OK) {
              throw new SZ.SevenZipException(s"Extraction of archive entry failed: ${onCompleteCallback.map(_._1).getOrElse("<unknown>")}.")
            }
            onCompleteCallback match {
              case None =>  // no post-processing needed
              case Some((target, onComplete)) =>
                postprocessed += onComplete(target)
            }
          }

          def prepareOperation(extractAskMode: SZ.ExtractAskMode): Unit = {}
          def setCompleted(complete: Long): Unit = {}  // TODO logging of progress
          def setTotal(total: Long): Unit = {}
        })

        postprocessed.result()
      } catch {
        case e: SZ.SevenZipException => throw new SZ.SevenZipException(s"7z-extraction failed: ${e.getMessage}", e)
      }
    }

    class SeekableInStream(channel: SeekableByteChannel) extends SZ.IInStream {
      def close(): Unit = channel.close()
      def read(data: Array[Byte]): Int = try {
        val buffer = java.nio.ByteBuffer.wrap(data)
        var count = 0
        channel.synchronized {
          var msDelayed = 0
          while ({ count = channel.read(buffer); count == 0 && data.length != 0 }) {
            Thread.sleep(5)  // wait 5ms for more data to become available
            msDelayed += 5
            if (msDelayed > 500) {
              throw new SZ.SevenZipException("SeekableInStream.read() timed out after 500 ms waiting for more data to become available.")
            }
          }
        }
        if (count == -1) 0
        else {
          assert(count != 0 || data.length == 0, s"SeekableInStream.read() returned $count bytes for buffer of length ${data.length}")
          count
        }
      } catch {
        case scala.util.control.NonFatal(e) => throw new SZ.SevenZipException("SeekableInStream.read() failed.", e)
      }
      def seek(offset: Long, seekOrigin: Int): Long = try {
        channel.synchronized {
          val newPosition = seekOrigin match {
            case SZ.ISeekableStream.SEEK_SET => offset
            case SZ.ISeekableStream.SEEK_CUR => channel.position() + offset
            case SZ.ISeekableStream.SEEK_END => channel.size() + offset
            case _ => throw new IllegalArgumentException(s"Invalid seek origin: $seekOrigin")
          }
          channel.position(newPosition)
          newPosition
        }
      } catch {
        case scala.util.control.NonFatal(e) => throw new SZ.SevenZipException("SeekableInStream.seek() failed.", e)
      }
    }
  }

}
