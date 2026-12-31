package functional

import otoroshi.next.catalogs.{CatalogSourceGit, RemoteCatalog}
import otoroshi.security.IdGenerator
import play.api.libs.json.*

import java.io.File
import java.net.{InetSocketAddress, Socket}
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*
import scala.util.Try

// the host keys of the ssh servers of the git catalogs, with a real sshd run by the user of the tests (canceled where
// there is none): sbt "testOnly functional.RemoteCatalogSshSpec"
class RemoteCatalogSshSpec extends PluginsTestSpecBase {

  private given ev: otoroshi.env.Env = env

  private val suffix    = IdGenerator.uuid.take(8)
  // a path with a space: the paths of the config are given to a shell
  private val root      = Files.createDirectory(Files.createTempDirectory("remoteCatalogSsh").resolve("with space"))
  private val sshPort   = TargetService.freePort
  private val sshd      = Seq("/usr/sbin/sshd", "/usr/local/sbin/sshd").find(path => new File(path).canExecute)
  private val source    = new CatalogSourceGit()
  private var server    = Option.empty[Process]
  private var catalogs  = Set.empty[String]

  override def afterAll(): Unit = {
    stopSshd()
    catalogs.foreach { id =>
      Seq("otoroshi-remote-catalogs-git", "otoroshi-remote-catalogs-ssh").foreach { dir =>
        deleteAll(new File(new File(System.getProperty("java.io.tmpdir"), dir), id).toPath)
      }
    }
    deleteAll(root.getParent)
    super.afterAll()
  }

  private def deleteAll(path: Path): Unit = Try {
    if (Files.exists(path)) Files.walk(path).sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.delete(p))
  }

  private def run(command: String*): Unit = {
    val process = new ProcessBuilder(command*).directory(root.toFile).redirectErrorStream(true)
    Seq("GIT_AUTHOR", "GIT_COMMITTER").foreach { who =>
      process.environment().put(s"${who}_NAME", "otoroshi")
      process.environment().put(s"${who}_EMAIL", "otoroshi@oto.tools")
    }
    process.environment().put("GIT_CONFIG_GLOBAL", "/dev/null")
    process.environment().put("GIT_CONFIG_NOSYSTEM", "1")
    val started = process.start()
    val output  = new String(started.getInputStream.readAllBytes())
    withClue(s"${command.mkString(" ")}: $output ")(started.waitFor() mustBe 0)
  }

  private def newKey(name: String): Unit =
    run("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", name, "-f", root.resolve(name).toString)

  private def hostLine(name: String): String =
    s"[127.0.0.1]:$sshPort ${Files.readString(root.resolve(s"$name.pub")).trim}"

  private def startSshd(hostKey: String): Unit = {
    stopSshd()
    // sshd splits its options on the spaces
    val config = root.resolve("sshd_config")
    Files.writeString(
      config,
      s"""Port $sshPort
         |ListenAddress 127.0.0.1
         |HostKey "${root.resolve(hostKey)}"
         |AuthorizedKeysFile "${root.resolve("client.pub")}"
         |PidFile none
         |StrictModes no
         |UsePAM no
         |PasswordAuthentication no
         |""".stripMargin
    )
    val log    = root.resolve("sshd.log").toFile
    server = Some(
      new ProcessBuilder(sshd.get, "-D", "-e", "-f", config.toString).redirectErrorStream(true).redirectOutput(log).start()
    )
    val deadline = System.currentTimeMillis() + 10000L
    def up       = Try { val s = new Socket(); s.connect(new InetSocketAddress("127.0.0.1", sshPort), 500); s.close() }.isSuccess
    while (!up && System.currentTimeMillis() < deadline) Thread.sleep(100)
    withClue(Files.readString(log.toPath))(up mustBe true)
  }

  private def stopSshd(): Unit = {
    server.foreach { process =>
      process.destroy()
      process.waitFor(5, TimeUnit.SECONDS)
    }
    server = None
  }

  private def fetch(id: String, more: JsObject = Json.obj()): Either[String, Seq[String]] = {
    catalogs = catalogs + id
    val catalog = RemoteCatalog.format
      .reads(
        Json.obj(
          "id"            -> id,
          "name"          -> id,
          "source_kind"   -> "git",
          "source_config" -> (Json.obj(
            "repo"                 -> s"ssh://${System.getProperty("user.name")}@127.0.0.1:$sshPort${root.resolve("origin").toUri.getRawPath}",
            "branch"               -> "main",
            "path"                 -> "route.json",
            "ssh_private_key_path" -> root.resolve("client").toString
          ) ++ more)
        )
      )
      .get
    source.fetch(catalog, Json.obj()).futureValue.map(_.map(_.id)).left.map(err => (err \ "error").as[String])
  }

  private val refusal = "the key of the ssh server is not the one known for this catalog"

  "the ssh servers of the git catalogs" should {
    "be known by the key they showed first" in {
      assume(sshd.isDefined, "there is no sshd on this machine")
      run("git", "init", "--quiet", "--initial-branch=main", "origin")
      Files.writeString(
        root.resolve("origin/route.json"),
        Json.stringify(Json.obj("id" -> "ssh-route", "kind" -> "Route", "name" -> "ssh"))
      )
      run("git", "-C", "origin", "add", "-A")
      run("git", "-C", "origin", "commit", "--quiet", "-m", "first")
      Seq("client", "host", "other-host").foreach(newKey)
      startSshd("host")
      val id = s"ssh-learned-$suffix"
      fetch(id) mustBe Right(Seq("ssh-route"))
      fetch(id) mustBe Right(Seq("ssh-route"))
      startSshd("other-host")
      fetch(id).left.getOrElse("") must include(refusal)
      // the key is not only in the files of the instance
      deleteAll(Path.of(System.getProperty("java.io.tmpdir"), "otoroshi-remote-catalogs-ssh", id))
      fetch(id).left.getOrElse("") must include(refusal)
      // the new key, once an admin says that it is the right one
      fetch(id, Json.obj("ssh_known_hosts" -> hostLine("other-host"))) mustBe Right(Seq("ssh-route"))
    }
    "only be the known ones of the catalog, when it names some" in {
      assume(sshd.isDefined, "there is no sshd on this machine")
      val id    = s"ssh-named-$suffix"
      // the server shows its other key
      fetch(id, Json.obj("ssh_known_hosts" -> hostLine("host"))).left.getOrElse("") must include(refusal)
      fetch(id, Json.obj("ssh_known_hosts" -> s"${hostLine("host")}\n${hostLine("other-host")}")) mustBe Right(Seq("ssh-route"))
      fetch(id, Json.obj("ssh_known_hosts" -> "[127.0.0.1]:1 ssh-ed25519 AAAA")).left.getOrElse("") must include(refusal)
      val hosts = Files.writeString(root.resolve("known hosts"), s"${hostLine("host")}\n")
      val path  = Json.obj("ssh_known_hosts_path" -> hosts.toString)
      fetch(id, path).left.getOrElse("") must include(refusal)
      Files.writeString(hosts, s"${hostLine("other-host")}\n")
      fetch(id, path) mustBe Right(Seq("ssh-route"))
    }
  }
}
