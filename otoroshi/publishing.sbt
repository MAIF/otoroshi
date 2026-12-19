import java.util.jar.JarFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

// What goes into the main jar published as fr.maif:otoroshi_3 (Maven Central, GitHub Packages, publishLocal).
//
// Maven Central enforces a monthly release size quota per organization, and the main jar of an
// otoroshi release weighs ~54Mb there, ~14Mb of which is the backoffice exported by sbt-web as a
// webjar under META-INF/resources/webjars/otoroshi/<version>. Nothing reads it: Play serves the
// backoffice from public/, which lives in the -assets jar (playPackageAssets), not from the webjar.
// The published jar is only used to compile plugins and extensions against otoroshi (or to embed
// it), so it ships without the webjar.
//
// Only the published artifact changes: `Compile / packageBin`, used by `dist`, and `assembly`, used
// for otoroshi.jar, still produce the very same files as before.
//
// These settings live in their own file and not in build.sbt so that the publish-libraries
// workflow can copy them into the checkout of a release tag cut before they existed.

lazy val publishedJarExcludedPaths =
  settingKey[Seq[String]]("Path prefixes of the main jar entries left out of the published jar")
lazy val publishedJar              = taskKey[File]("Main jar as published, without publishedJarExcludedPaths")

publishedJarExcludedPaths := Seq("META-INF/resources/")

publishedJar := {
  val log      = streams.value.log
  val full     = (Compile / packageBin).value
  val excluded = publishedJarExcludedPaths.value
  val out      = crossTarget.value / "published" / full.getName
  IO.createDirectory(out.getParentFile)
  val in       = new JarFile(full)
  try {
    val os      = new ZipOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(out)))
    var dropped = 0
    try {
      // entries come in their original order, so META-INF/MANIFEST.MF stays first and the
      // result is still a valid jar
      val entries = in.entries()
      while (entries.hasMoreElements) {
        val entry = entries.nextElement()
        if (excluded.exists(prefix => entry.getName.startsWith(prefix))) {
          dropped += 1
        } else {
          val copy = new ZipEntry(entry.getName)
          copy.setTime(entry.getTime)
          os.putNextEntry(copy)
          if (!entry.isDirectory) {
            val is = in.getInputStream(entry)
            try IO.transfer(is, os)
            finally is.close()
          }
          os.closeEntry()
        }
      }
    } finally os.close()
    log.info(
      s"published jar: ${out.length() / 1024 / 1024}Mb instead of ${full.length() / 1024 / 1024}Mb, $dropped entries left out"
    )
  } finally in.close()
  out
}

// publishSigned (through sbt-pgp's signedArtifacts), publish, publishLocal and publishM2 all start
// from packagedArtifacts: swap the main jar there.
packagedArtifacts := {
  val slim = publishedJar.value
  packagedArtifacts.value.map {
    case (art, _) if art.`type` == Artifact.DefaultType && art.classifier.isEmpty => art -> slim
    case other                                                                    => other
  }
}
