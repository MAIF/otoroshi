package plugins

import org.scalatest.matchers.must.Matchers
import org.scalatest.wordspec.AnyWordSpec
import otoroshi.events.Exporters.{MailerHtml, RotatedFiles}
import play.api.libs.json.Json

import java.io.File
import java.nio.file.{Files, Path}

// the files of the file exporters, and the html of the mails of the mailer exporter
class DataExporterFilesSpec extends AnyWordSpec with Matchers {

  "The rotated files of an exporter" should {

    "have the name of the file, with a timestamp before its extension" in {
      RotatedFiles.rotatedName("events.log", 12L) mustBe "events.12.log"
      RotatedFiles.rotatedName("events.audit.log", 12L) mustBe "events.audit.12.log"
      RotatedFiles.rotatedName("events", 12L) mustBe "events.12"
      RotatedFiles.rotatedName(".events", 12L) mustBe ".events.12"
      Seq("events.log", "events.audit.log", "events", ".events").foreach { name =>
        withClue(name)(RotatedFiles.isRotated(name, RotatedFiles.rotatedName(name, 1767106800000L)) mustBe true)
      }
    }

    "not be mistaken for others" in {
      Seq(
        "events.log",
        "events-audit.log",
        "events-audit.12.log",
        "events.audit.log",
        "events.audit.12.log",
        "events.12.json",
        "events.12.log.gz",
        "events.12a.log",
        "events..log",
        "eventsX12.log",
        "other.12.log"
      ).foreach(name => withClue(name)(RotatedFiles.isRotated("events.log", name) mustBe false))
      Seq("events", "events.", "events.log", "other.12", "events.12.log").foreach { name =>
        withClue(name)(RotatedFiles.isRotated("events", name) mustBe false)
      }
    }

    "be the only ones removed, the oldest first" in {
      val dir: Path = Files.createTempDirectory("dataExporterFiles")
      try {
        def create(name: String, age: Int): File = {
          val file = Files.writeString(dir.resolve(name), name).toFile
          file.setLastModified(1767106800000L - age * 60000L)
          file
        }
        val current = create("events.log", 0)
        (1 to 4).foreach(age => create(s"events.${100 - age}.log", age))
        create("events-audit.log", 50)
        create("events-audit.12.log", 60)
        create("notes.txt", 70)
        Files.createDirectory(dir.resolve("events.1.log"))
        def names(): Set[String] = dir.toFile.list().toSet
        val others               = Set("events-audit.log", "events-audit.12.log", "notes.txt", "events.1.log")

        RotatedFiles.clean(current, 3)
        names() mustBe others ++ Set("events.log", "events.99.log", "events.98.log")
        RotatedFiles.clean(current, 1)
        names() mustBe others ++ Set("events.log")
        RotatedFiles.clean(current, 0)
        names() mustBe others ++ Set("events.log")
      } finally {
        Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.delete(p))
      }
    }
  }

  "The html of a mail" should {

    "hold the text of the events as text" in {
      val events = Seq(
        Json.obj(
          "@id"        -> "1\"><b>",
          "@timestamp" -> 1767106800000L,
          "alert"      -> "<b>alert</b>",
          "name"       -> "</pre><a href='http://foo.bar'>a & b</a>"
        ),
        Json.obj("@id" -> "2", "@timestamp" -> 1767106800000L)
      )
      val titles  = MailerHtml.titles(events)
      val details = MailerHtml.details(events)
      titles must include("""<li><a href="#1&quot;&gt;&lt;b&gt;">&lt;b&gt;alert&lt;/b&gt; - """)
      titles must include("""<li><a href="#2">Unknown alert - """)
      details must include("""<h3 id="1&quot;&gt;&lt;b&gt;">&lt;b&gt;alert&lt;/b&gt; - """)
      details must include("&lt;/pre&gt;&lt;a href=&#x27;http://foo.bar&#x27;&gt;a &amp; b&lt;/a&gt;")
      Seq(titles, details).foreach(html => html must not include "<b>")
      details.split("</pre>", -1).length mustBe 3
    }
  }
}
