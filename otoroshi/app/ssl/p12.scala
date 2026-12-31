package otoroshi.ssl

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64

import org.apache.pekko.util.ByteString
import otoroshi.security.IdGenerator
import otoroshi.ssl.SSLImplicits.*
import play.api.Logger
import play.api.mvc.RequestHeader

import scala.util.Try

object P12Helper {

  private val logger = Logger("otoroshi-p12-helper")

  // the password of the file sent to the import endpoints, encoded in base64
  val PasswordHeader = "Otoroshi-P12-Password"

  def passwordOf(request: RequestHeader): String = request.headers.get(PasswordHeader) match {
    case Some(value) =>
      Try(new String(Base64.getDecoder.decode(value.trim), StandardCharsets.UTF_8)).getOrElse("")
    case None        =>
      request.getQueryString("password") match {
        case Some(password) =>
          logger.warn(
            s"the 'password' query parameter of ${request.method} ${request.path} is deprecated, use the '$PasswordHeader' header instead"
          )
          password
        case None           => ""
      }
  }

  def extractCertificate(file: ByteString, password: String = "", client: Boolean = true): Seq[Cert] = {
    var certs    = Seq.empty[Cert]
    val kspkcs12 = KeyStore.getInstance("pkcs12")
    kspkcs12.load(new ByteArrayInputStream(file.toArray), password.toCharArray)
    val eAliases = kspkcs12.aliases()
    while (eAliases.hasMoreElements) {
      val strAlias = eAliases.nextElement()
      if (kspkcs12.isKeyEntry(strAlias)) {
        val key   = kspkcs12.getKey(strAlias, password.toCharArray)
        val chain = kspkcs12.getCertificateChain(strAlias)
        val cert  = Cert(
          id = IdGenerator.token,
          name = "Imported Certificate",
          description = "Imported Certificate",
          chain = chain.map(_.asPem).mkString("\n\n"),
          privateKey = key.asPrivateKeyPem,
          caRef = None,
          client = client,
          exposed = false,
          revoked = false
        ).enrich()
        certs = certs :+ cert
      }
    }
    certs
  }
}
