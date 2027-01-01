package io.github.memo33
package sc4pac

import zio.*
import zio.test.*
import scala.collection.immutable.{ArraySeq, SortedSet}
import java.nio.charset.StandardCharsets.UTF_8
import sc4pac.{JsonData => JD}
import JsonData.Checksum.{stringToBytes => s2b, bytesToString => b2s, longToBytes => l2b}
import upickle.default.{write, read}

object IntegritySpecZIO extends ZIOSpecDefault {

  def dummyFileSystem() = {
    zio.ZLayer.succeed(new service.FileSystem {
      override def newInputStream(path: os.Path) = new java.io.ByteArrayInputStream(path.last match {
        case "empty" => Array.empty[Byte]
        case name => name.getBytes(UTF_8)
      })
    })
  }

  def h(tokens: (String | collection.Seq[Byte])*): ArraySeq[Byte] = {
    val arr =
      tokens.map {
        case s: String => s.getBytes(UTF_8)
        case b: collection.Seq[Byte] => b.toArray
      }.flatten.toArray
    l2b(com.dynatrace.hash4j.hashing.Hashing.rapidhashV3.hashStream().putBytes(arr).getAsLong())
  }

  val r3 = Map(
    "" -> "aecdcee24bdc3803",
    "a" -> "ebe1a233df479f59",
  )

  val base = os.pwd / "target"

  def computePkgHash(files: Seq[String]): RIO[Integrity, String] =
    ZIO.serviceWithZIO[Integrity](_.computePackageHash(files.map(os.SubPath(_)), base)).map(_.encode)

  def spec = suite("IntegritySpecZIO")(
    test("empty directory")(
      for {
        dirHash <- computePkgHash(Seq.empty)
      } yield assertTrue(dirHash == s"0:${r3("")}")
    ),
    test("single file")(
      for {
        dirHash <- computePkgHash(Seq("a/a"))
        expected = "1:" + b2s(h("a/a\u0000", s2b(r3("a"))))
      } yield assertTrue(dirHash == expected)
    ),
    test("empty file")(
      for {
        dirHash <- computePkgHash(Seq("empty"))
        expected = "1:" + b2s(h("empty\u0000", s2b(r3(""))))
      } yield assertTrue(dirHash == expected)
    ),
    test("multiple unordered files with duplicates")(
      for {
        dirHash <- computePkgHash(Seq("empty", "x/y/z", "x/y/z", "abcd", "xa/a/a", "ZZZ", "AAA"))
        expected = "6:" + b2s(h(
          "AAA\u0000", h("AAA"),
          "ZZZ\u0000", h("ZZZ"),
          "abcd\u0000", h("abcd"),
          "empty\u0000", h(""),
          "x/y/z\u0000", h("z"),
          "xa/a/a\u0000", h("a"),
        ))
      } yield assertTrue(dirHash == expected)
    ),
    test("encode/decode package hash") {
      val extraFiles = SortedSet.empty[os.SubPath]
      for {
        pkgHash <- ZIO.succeed(Some(JD.PackageHash(numFiles = 42, rapid3 = s2b(r3("a")), extraFiles)))
        encoded = write(pkgHash)
        decoded = read[Option[JD.PackageHash]](encoded)
      } yield assertTrue(
        encoded == """{"r3":"42:ebe1a233df479f59"}""",
        decoded == pkgHash,
      )
    },
    test("encode/decode package hash with extra files") {
      val extraFiles = SortedSet(os.SubPath("a/b"), os.SubPath("a/b/c"))
      for {
        pkgHash <- ZIO.succeed(Some(JD.PackageHash(numFiles = 42, rapid3 = s2b(r3("a")), extraFiles)))
        encoded = write(pkgHash)
        decoded = read[Option[JD.PackageHash]](encoded)
      } yield assertTrue(
        encoded == """{"r3":"42:ebe1a233df479f59","extraFiles":["a/b","a/b/c"]}""",
        decoded == pkgHash,
      )
    },
    test("encode/decode empty package hash") {
      for {
        pkgHash <- ZIO.succeed(Option.empty[JD.PackageHash])
        encoded = write(pkgHash)
        decoded = read[Option[JD.PackageHash]](encoded)
      } yield assertTrue(
        encoded == """null""",
        decoded == pkgHash,
      )
    },
    test("computePackageHash with extraFiles") {
      for {
        pkgHash <- ZIO.serviceWithZIO[Integrity](_.computePackageHash(Seq("a.dat", "b.txt", "c.dll", "d.sav").map(os.SubPath(_)), base))
      } yield assertTrue(
        pkgHash.extraFiles == SortedSet(os.SubPath("b.txt"), os.SubPath("d.sav")),
        pkgHash.numFiles == 4,
        pkgHash.encode == "4:f7a54f1b590c9f07",
      )
    },
  ).provide(Integrity.live, dummyFileSystem())
    @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(30.seconds)
}
