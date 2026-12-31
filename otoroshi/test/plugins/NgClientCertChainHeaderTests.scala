package plugins

import org.apache.pekko.Done
import org.apache.pekko.http.scaladsl.model.{HttpHeader, HttpRequest}
import org.apache.pekko.stream.scaladsl.Source
import com.typesafe.config.ConfigFactory
import functional.{CustomInetNameResolver, PluginsTestSpec, TargetService}
import io.netty.handler.ssl.SslContextBuilder
import io.netty.resolver.{AddressResolver, AddressResolverGroup, InetSocketAddressResolver}
import io.netty.util.CharsetUtil
import io.netty.util.concurrent.EventExecutor
import otoroshi.api.Otoroshi
import otoroshi.next.models.{NgPluginInstance, NgPluginInstanceConfig, NgRoute}
import otoroshi.next.plugins.api.NgPluginHelper
import otoroshi.next.plugins.{NgClientCertChainHeader, NgClientCertChainHeaderConfig, OverrideHost}
import otoroshi.security.IdGenerator
import otoroshi.ssl.Cert
import otoroshi.utils.http.DN
import otoroshi.utils.syntax.implicits.{BetterJsValueReader, BetterSyntax}
import play.api.Configuration
import play.api.http.Status
import play.api.libs.json.{JsArray, JsNumber, JsObject, JsString, Json}
import play.core.server.ServerConfig
import reactor.netty.http.client.HttpClient

import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.cert.CertificateFactory
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Future, Promise}

class NgClientCertChainHeaderTests(parent: PluginsTestSpec) {

  import parent.*

  case class OtoroshiInstance(port: Int, configuration: String, customHttpsPort: Int) {
    private val ref: AtomicReference[Otoroshi] = new AtomicReference[Otoroshi]()

    def stop(): Future[Done] = {
      ref.get().stop()
      Source
        .tick(1.millisecond, 1.second, ())
        .mapAsync(1) { _ =>
          ws
            .url(s"http://127.0.0.1:${port}/health")
            .withRequestTimeout(1.second)
            .get()
            .map(r => r.status)
            .recover { case e =>
              0
            }
        }
        .filter(_ != play.mvc.Http.Status.OK)
        .take(1)
        .runForeach(_ => ())
    }

    def start(): Future[Done] = {
      val instanceId = IdGenerator.uuid
      val otoroshi   = Otoroshi(
        ServerConfig(
          address = "0.0.0.0",
          port = port.some,
          sslPort = customHttpsPort.some,
          rootDir = Files.createTempDirectory(s"otoroshi-test-helper-$instanceId").toFile
        ),
        getTestConfiguration(
          Configuration(
            ConfigFactory
              .parseString(configuration.stripMargin)
              .resolve()
          )
        ).underlying
      )
      otoroshi.env.logger.debug(s"Starting Otoroshi on $port!!!")
      ref.set(otoroshi.startAndStopOnShutdown())
      Source
        .tick(1.second, 1.second, ())
        .mapAsync(1) { _ =>
          ws
            .url(s"http://127.0.0.1:${port}/health")
            .withRequestTimeout(1.second)
            .get()
            .map(r => r.status)
            .recover { case e =>
              0
            }
        }
        .filter(_ == play.mvc.Http.Status.OK)
        .take(1)
        .runForeach(_ => ())
    }
  }

  var instance: OtoroshiInstance = scala.compiletime.uninitialized
  var customHttpsPort            = 0

  def createRouteWithConfig(
      config: NgClientCertChainHeaderConfig,
      rawResult: HttpRequest => (Int, String, List[HttpHeader])
  ) = {
    createLocalRoute(
      Seq(
        NgPluginInstance(
          plugin = NgPluginHelper.pluginId[OverrideHost]
        ),
        NgPluginInstance(
          plugin = NgPluginHelper.pluginId[NgClientCertChainHeader],
          config = NgPluginInstanceConfig(config.json.as[JsObject])
        )
      ),
      rawDomain = s"${IdGenerator.uuid}.oto.bar".some,
      customOtoroshiPort = instance.port.some,
      rawResult = rawResult.some
    )
  }

  def beforeEach(): Future[Object] = {
    customHttpsPort = TargetService.freePort
    instance = OtoroshiInstance(
      TargetService.freePort,
      s"""
       |otoroshi.next.state-sync-interval=5
       |play.server.https.wantClientAuth=true
       |otoroshi.ssl.fromOutside.clientAuth=Want
       |""",
      customHttpsPort
    )
    instance
      .start()
      .flatMap(_ => {
        val certificateTemplate: Cert = Cert._fmt.reads(getOtoroshiCertificate().futureValue._1).get

        // resources/certificates/oto.bar/server-fullchain.pem + server-key.pem
        createOtoroshiCertificate(
          certificateTemplate.copy(
            domain = "*.oto.bar",
            name = "a new certificate",
            description = "A test server certificate",
            chain = """-----BEGIN CERTIFICATE-----
          |MIIFJTCCAw2gAwIBAgIUD3eOu04hnFF0MQXhsrKMhlFq9x0wDQYJKoZIhvcNAQEL
          |BQAwXTELMAkGA1UEBhMCRlIxDjAMBgNVBAgMBVBhcmlzMQ4wDAYDVQQHDAVQYXJp
          |czEPMA0GA1UECgwGVGVzdENBMQwwCgYDVQQLDANEZXYxDzANBgNVBAMMBlRlc3RD
          |QTAgFw0yNTEyMTExMDU3MDdaGA8yMTI1MTExNzEwNTcwN1owgYIxCzAJBgNVBAYT
          |AkZSMRswGQYDVQQIDBJOb3V2ZWxsZS1BcXVpdGFpbmUxFTATBgNVBAcMDFNhaW50
          |LUp1bGllbjEQMA4GA1UECgwHT3RvIEJhcjEZMBcGA1UECwwQT3RvIEJhciBTZXJ2
          |aWNlczESMBAGA1UEAwwJKi5vdG8uYmFyMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8A
          |MIIBCgKCAQEArAWwZxcx5DAvCzAMn+HE6Eb8aNh9k+kzjryf0ZBdGL8RQtAckL6+
          |3saBN2hwzAjgZ/uTSZ6BhmK7rfF2ZEYOHIfgn1P2EdiTZPs2tORg0PM9FF6kHzAN
          |acQ3lGhahEcxwJPeokYf18OEhUqaclrEKvz4qBp8cV1qY6+F33RTXlnI89Yyok9K
          |icOhTXpQMWxpANSMBA6sBYqcG2L8LzR7S58xSVh8ny6l5V3+l9yUKe/lNShvwiPO
          |E2jYdWnBFtYGpmcAI0Yaevw3ucU6NO3vmFhYwJb/QOHll9hI37k6iAGJVihGrQ6b
          |fy+BjMbMmUxksbJODCNFUjLEqAhiK1Do5QIDAQABo4G0MIGxME0GA1UdEQRGMESC
          |B290by5iYXKCCSoub3RvLmJhcoIudGVzdC1jbGllbnRjZXJ0aWZpY2F0ZS1jaGFp
          |bi12YWxpZGF0b3Iub3RvLmJhcjALBgNVHQ8EBAMCBaAwEwYDVR0lBAwwCgYIKwYB
          |BQUHAwEwHQYDVR0OBBYEFDp4sHunz8PN+YJVX7hdN12C3u8uMB8GA1UdIwQYMBaA
          |FEi065E60axl/v2dBjwzYwdyGzZvMA0GCSqGSIb3DQEBCwUAA4ICAQBq/dojk4DS
          |chgPfbY2e+UWksQqv2MYuLNXFWi195QukxqCWABIAool11CAyK6v4/VhrKwRojoP
          |Tjo3ApUPCPmRDckxJ+f6T78rrs4bg/KMlFcpkJrnTQwIJUWAICDGLtaVLtX+0F4P
          |RIoSI+SN1ZEpzXzGwxE6XXF715VuV+NIgm+ApkUdvvjcLoC7SUPGHTR19E+nvdDX
          |DXJn/lYpGZ/+rrA/246Tm8xcxFAVjtG6+l6+YM6sNxd78EgbLeIY4jWm5M0EV1BJ
          |UW4SO2VpoFqjc7ZUWM7rAu97TKgUQpUs9tlxir9+ZPGFqJq8qB3ndjpLd0yNO1Ig
          |0bd2o+NqXNyCcHx9QYV1QcIPqTKZOoMzF/GF8uQkwrxC/mY/KJVpaxfSbCfupjU8
          |2eh6VIPKkiEYjtBbFVSX8xIDYoh8j6jU6UetFxT5n1RfbwjBI1NXg3s7SoyrU1AN
          |TZIOc83LX31c2S1AIF6lb50yU2KWCZ5MOoFo2LDQYGLeGJkRCUZlQcT4fRjkjZdK
          |YrEDwdJr0SDXZY0IlaMn1uX8UdM6bZuWbmg2K2aqoSHr2j1PyviYLObV9JQrgYrD
          |mbt75OAHNi8s7EHHZusLFet3Hjmfov1PyHT5r+avjfwOmCEWTGmuwF/3YPrM9AKM
          |hysIPGlKNqH2fKF8E6cp5a4ny5JAtxGNdw==
          |-----END CERTIFICATE-----
          |-----BEGIN CERTIFICATE-----
          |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
          |rQ==
          |-----END CERTIFICATE-----""".stripMargin,
            caRef = None,
            privateKey = """-----BEGIN PRIVATE KEY-----
          |MIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSkAgEAAoIBAQCsBbBnFzHkMC8L
          |MAyf4cToRvxo2H2T6TOOvJ/RkF0YvxFC0ByQvr7exoE3aHDMCOBn+5NJnoGGYrut
          |8XZkRg4ch+CfU/YR2JNk+za05GDQ8z0UXqQfMA1pxDeUaFqERzHAk96iRh/Xw4SF
          |SppyWsQq/PioGnxxXWpjr4XfdFNeWcjz1jKiT0qJw6FNelAxbGkA1IwEDqwFipwb
          |YvwvNHtLnzFJWHyfLqXlXf6X3JQp7+U1KG/CI84TaNh1acEW1gamZwAjRhp6/De5
          |xTo07e+YWFjAlv9A4eWX2EjfuTqIAYlWKEatDpt/L4GMxsyZTGSxsk4MI0VSMsSo
          |CGIrUOjlAgMBAAECggEAFGEIKO5ihrn+mMC0fixs+2eNd45OMjuqU/qcpGMJ5Gie
          |TuAAwlUWn6W8oSfKVSGoFCmFpW8VwSnpOg4lDHQQL+kY/0cfG7YgoBHyxTNZFOf8
          |EHG118wFisYoH3jNYGZeyoW6FldgZltPU8smyO1f2AfoHWIl4/hBJlYg8fwB9GdU
          |2sggTaiL22/6lNJRXRumsJv4UK7KvLx/C4b6OlDhiWVDc2Ic7IRJjc88Kk+Ur5Qr
          |xaWVqJYliscRnPdqEe9idVNRRZ1OKgMVKDV+qi3uBH++kJw7dlm0MHx5W9MTq5ea
          |88Meg5Iyust+nOgwb9ovV8YL0O7XyWjarzRYOUrC8QKBgQDZOVj9wPkhgC/8W121
          |yXmV7Z27b7mkR2XAWvnee0RV37y6OhgwbcXYT3dclg/WwMbgASGh8IMOeCtYt07M
          |ayUcaUbbihHOIIUU2qA/CglO7V/oG3ZjdI9clGuZ8Wb5iG81zuvJpaX5ktbkn9fU
          |o6P7Rgsfia9oExlHvaQLqAI02wKBgQDKurh0qBFlLh2q2rzHRJF+648mrr1f/kSm
          |uxF7kQQyzJmiKqIEwN3aktdmeStWshFNJ9kPj46b9yXgrmBcsCCdDytEnf/QIoCo
          |5WNFTQh+0uASMxTeL5kDVfdfII6tMVF76F8ZwiSAQiI6Qgril4iFURjikvuwIaqy
          |VFUOtdrlPwKBgQCeWtAlLKhxY6GXtoN6IoYgZji2i5wpxmLG94twRSxr7c8Hc5Ju
          |u5efOU8qj7q8M4zHgAukolDoG3J+GiO3oeRL8fNV2DFisxJRQY/QZOCkSSfBbUPA
          |/RgFxa0rbHBFONDZyR7awYddiU5fHKeavDCu3UD+nMDifgnP4s/UL4ZsQQKBgHDs
          |Svyn9XCPnHTj/I1ek1DIM2fPo6rJvkHFJ7rVjyogr18WMkNFjw5GBveMfOiArYR1
          |ssGpLD2SECYz23cloDT8ExTYkXrFDTeG9qHOg/Ho0mkwzOnqR2gFRZJWV0L/mqzT
          |Rc3aR2yt6dTbnqaS07e28Y6bYti8GBHXSb207GYPAoGBAL0M1GweOh8ev7Ai4ZGf
          |ZfCsAT/smWAfP2tzwBGMYY9KLeHPeVsik8FDJuTlhjwabAa/XHUIHW1pMjaxdNZl
          |jPJxDH0dZAt0u614HIJmmuO2MyCgNHHkyUbq5dSpDlGUIqkIodwrBJ/J/3yYKZ2Z
          |l7Tu/ohNidulLORKySi39vvx
          |-----END PRIVATE KEY-----""".stripMargin,
            selfSigned = false,
            ca = false,
            valid = true,
            exposed = false,
            revoked = false,
            autoRenew = false,
            letsEncrypt = false,
            sans = Seq("oto.bar", "*.oto.bar", "test-clientcertificate-chain-validator.oto.bar")
          ),
          customPort = instance.port.some
        )
      })
  }

  val dnsMappings = Map(
    "oto.bar"   -> "127.0.0.1",
    "*.oto.bar" -> "127.0.0.1"
  )

  val resolverGroup = new AddressResolverGroup[InetSocketAddress]() {
    override def newResolver(executor: EventExecutor): AddressResolver[InetSocketAddress] = {
      val nameResolver = new CustomInetNameResolver(executor, dnsMappings)
      new InetSocketAddressResolver(executor, nameResolver)
    }
  }

  // resources/certificates/oto.bar/ca-cert.pem
  val caCertPem =
    """-----BEGIN CERTIFICATE-----
      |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
      |rQ==
      |-----END CERTIFICATE-----""".stripMargin

  // resources/certificates/oto.bar/client-cert.pem
  val clientCertPem = """-----BEGIN CERTIFICATE-----
      |MIIEkTCCAnmgAwIBAgIUD3eOu04hnFF0MQXhsrKMhlFq9x4wDQYJKoZIhvcNAQEL
      |BQAwXTELMAkGA1UEBhMCRlIxDjAMBgNVBAgMBVBhcmlzMQ4wDAYDVQQHDAVQYXJp
      |czEPMA0GA1UECgwGVGVzdENBMQwwCgYDVQQLDANEZXYxDzANBgNVBAMMBlRlc3RD
      |QTAgFw0yNTEyMTExMDU3MDdaGA8yMTI1MTExNzEwNTcwN1owYjELMAkGA1UEBhMC
      |RlIxDjAMBgNVBAgMBVBhcmlzMQ4wDAYDVQQHDAVQYXJpczEPMA0GA1UECgwGQ2xp
      |ZW50MQwwCgYDVQQLDANEZXYxFDASBgNVBAMMC3Rlc3QtY2xpZW50MIIBIjANBgkq
      |hkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAsVzlbmHZBHvouAGPwgT0zFVicOkPBUZ9
      |bFFrMGl3ITrVMvb3WWqLoPhJKk4UnTF60yqnRTXhwcHZ6/449T1fPGDTXpo+DGm6
      |aYIp6rUQysM1OjT51AvOYl3L//c+e/5chuHvVcOUj42TZABMW5s51lJn+k1MFM5F
      |RTU6eRUb8mG8FF0AVxyg8D8fgZdYJS/ghiImCNzi979NBZhm1k6hp0b3P3c2WOvX
      |GKjnpest7p8Vjp4+Cok8XPNGghFEPIeEVS1u4NKWh+GMusVu5QrRtfBtN/pCApfU
      |+1Fw17x991XIMO3FAnud2lonFkPO7arlKvYEp9GSz52dipYSeRd9mQIDAQABo0Iw
      |QDAdBgNVHQ4EFgQURNPk6H8ScDtqiu8LgMNztJXOdWAwHwYDVR0jBBgwFoAUSLTr
      |kTrRrGX+/Z0GPDNjB3IbNm8wDQYJKoZIhvcNAQELBQADggIBAIm7aEpAOyTHIsMr
      |t7iodpNokPVyYxj/QC39M8uACZvNKnLhsslgyd2LovaPms3b1nPlX48aMICH7xCX
      |dF62VOvHArSCXJ75w3QY1noTsEBCLMBybiCfQY7jLOwrIYtZ13ZEdNSZ7Xm/nmM9
      |8EjNyo/jsciakAxVlZg8RXzRq+31mvwbSwEToHYBDjnBwMw3B6cNWEL7jxYHUPpX
      |Tx7pC1BcqEemRWrapm8gA0MdGgGOCj+jHGoi3wAiaOQpT70ZkxltStPZ/M+dT4PG
      |WN6vgO2at5/Gi8ENkbDGSTN1WJ/hZWGkpSDzQdRHeU30M1MrYwb/kVU+b+cRh+YA
      |8/qlRipn8pS3mN1o+5FcHQdO9/OcC/4QZU0FOU+41NyTEpO8TeG2ulONCDEaSU0D
      |ndonFkSToYRQwAw0OIXp1dvpVdcDKVGZBoIES8h/htXF8fwqt4g4M6erV7aDcpyq
      |b/ILiVI7Fvj758v8b4CYmjpoVX/yhs2bSp2c+1Q3svsSZlO/An/R62IYL/r+rIJL
      |4/iVpHE0LrWBezEivqxc/dcwrTpeycTgjN/1Nb4EaP8kFYrqzdgET3QCRJqzaux9
      |MOauS0CbpIsnFjMhgutJi31gYry8trAGWbOX8hHNDGodUTARchktOGZHV8dGM1lx
      |Apoum0kxE9hiXrJomm4AWc4h8ZKo
      |-----END CERTIFICATE-----""".stripMargin

  // resources/certificates/oto.bar/client-key.pem
  val clientKeyPem =
    """-----BEGIN PRIVATE KEY-----
      |MIIEvAIBADANBgkqhkiG9w0BAQEFAASCBKYwggSiAgEAAoIBAQCxXOVuYdkEe+i4
      |AY/CBPTMVWJw6Q8FRn1sUWswaXchOtUy9vdZaoug+EkqThSdMXrTKqdFNeHBwdnr
      |/jj1PV88YNNemj4MabppginqtRDKwzU6NPnUC85iXcv/9z57/lyG4e9Vw5SPjZNk
      |AExbmznWUmf6TUwUzkVFNTp5FRvyYbwUXQBXHKDwPx+Bl1glL+CGIiYI3OL3v00F
      |mGbWTqGnRvc/dzZY69cYqOel6y3unxWOnj4KiTxc80aCEUQ8h4RVLW7g0paH4Yy6
      |xW7lCtG18G03+kICl9T7UXDXvH33Vcgw7cUCe53aWicWQ87tquUq9gSn0ZLPnZ2K
      |lhJ5F32ZAgMBAAECggEAHU7vhB0GgozYjkeGckDlaY/r03f/s8HL31wDmB1lbTKj
      |9mcEcAcriZmzEBrqTHYtCLtcpr2E+m1GeI6AP6445ZOjz1cyTP96VA2z+tqZgBgK
      |h1LSZxgzA42NCgAuQskWkHIXXZcTHoxTlcvNfQ8ahfBaHuzVAf8lR+QdhH1Y1TrL
      |PIPTzbDDyX7x3B3L51hMjLNY3QBz0nFLx5Llsuic0wvrcTvHUA/E/1AAP8op3MMB
      |YmbKaNkkKx3kMvGeUdmN+pxdnbfIWmtvTSytcM8X3ia93D49U/z6Mzd9BfM/l+tq
      |qZSlHCSGqJdrgZx9IW+YovTjpt3/Z4P+hMs7O7bw7QKBgQDpJm3Dd/LjwvS9df/d
      |v6E8e500hEB8uf0ZXQZoUJfLeuyIkC82TIu1bIHHw+47dEzlLvo1DB8gxOlX/g3K
      |7S6/zecwjQOx4AhZkUIOsKoDaul9UMQ5jgNKVthqXBrUaZK0xtSZyJTkgz3ZpfMl
      |WEhRLxwiB8gRoZANIrD9j7gOKwKBgQDCvs4gytoOoUTJtzGUKuGHV/hhwSh6oNNt
      |4D9Knr+Iu5o0whmx1tz/fSavjmhKiri7AV+CxAF9dc72FX+udmShab3NkYcHlsdD
      |vf8mTT/QUfpuk2jFn4pZS7+AqU+Za5aG0akOtwemTOeV8iu8pWMYrcSIbuiFqLyV
      |sK89Y+2FSwKBgERQuUrUI7xvDI1TPQS5uMHjKp4PvmGNkcbTxiPcsY2y2AnvzZWo
      |eitPvvtMwspy+nERAcl3YsuURxc8Xsg+FTuoVnyYZSPClE/CS0vIohhcREwu1UBU
      |B0zKA6GumUHyKUWFGRhyeIY4mm/iu0sPAimflyu1gf8Aixf+OUQiz3h/AoGAPqzx
      |4hPnAfZdER5oUmtKkih5w9xKjszbvu0A8Z8NvY/DHV+qrVWdYoyAutd2MSdcNLNI
      |belvIVWc+g4JPbjUwi4p69L+Ri78iozHZShPdVgs5RGEErY57Gs4gsv61kGN/G3V
      |nurBB4CQt+1srhX8QqEKM26eXwXjS7nFbFiQxOkCgYBog4Fj96sbYBJM9muYufDO
      |VHIfs8Qty1TcSYnoV6DmlR08lN3XyjyEUus2aZKB3PXI5PjOVS1bpb+lPd14M3hV
      |uZ+UUcN/BmsWXxKKJbhLa5JtDHYHwPDLuqAdxKJWO3VfKd9EJeW1AiGfgNUd0Dgj
      |iZU+jmM4znlhjjsPr5i5tQ==
      |-----END PRIVATE KEY-----""".stripMargin

  val caCertInputStream     = caCertPem.getBytes(CharsetUtil.UTF_8)
  val clientCertInputStream = clientCertPem.getBytes(CharsetUtil.UTF_8)
  val clientKeyInputStream  = clientKeyPem.getBytes(CharsetUtil.UTF_8)

  case class ResponseData(status: Int, headers: Map[String, String])

  def callRoute(
      route: NgRoute,
      status: Int
  ): Future[ResponseData] = {

    println(s"Calling ${route.frontend.domains.head.domain} with port ${customHttpsPort}")

    val pureNettyClient = HttpClient
      .create()
      .host(route.frontend.domains.head.domain)
      .port(customHttpsPort)
      .protocol(reactor.netty.http.HttpProtocol.HTTP11)
      .secure { spec =>
        val certFactory = CertificateFactory.getInstance("X.509")
        val caCert      = certFactory
          .generateCertificate(new ByteArrayInputStream(caCertInputStream))
          .asInstanceOf[java.security.cert.X509Certificate]

        val sslCtxBuilder = SslContextBuilder
          .forClient()
          .trustManager(caCert)
          .keyManager(new ByteArrayInputStream(clientCertInputStream), new ByteArrayInputStream(clientKeyInputStream))

        spec.sslContext(sslCtxBuilder.build())
      }
      .resolver(resolverGroup)

    val promise = Promise[ResponseData]()
    pureNettyClient
      // written by the caller, with other cases: only the ones of the plugin go to the backend
      .headers { h =>
        h.add("x-client-cert-pem", "from the caller")
        h.add("X-CLIENT-CERT-DNS", "from the caller")
        h.add("X-Client-Cert-Chain", "from the caller")
      }
      .get()
      .uri("/").asInstanceOf[reactor.netty.http.client.HttpClient.ResponseReceiver[?]]
      .response()
      .doOnNext(response => {
        val headers = scala.collection.mutable.Map[String, String]()
        response
          .responseHeaders()
          .entries()
          .forEach(entry => {
            headers.put(entry.getKey, entry.getValue)
          })
        val code    = response.status().code()
        code mustBe status
        promise.success(ResponseData(code, headers.toMap))
      })
      .doOnError(error => promise.failure(error))
      .subscribe()
    promise.future
  }

  def afterEach() = instance.stop()

  def onlySendPEM() = {
    def test(req: HttpRequest, headerName: String) = {
      req.headers.exists(_.name == headerName) mustBe true
      req.headers.exists(_.name.equalsIgnoreCase("X-Client-Cert-DNs")) mustBe false
      req.headers.exists(_.name.equalsIgnoreCase("X-Client-Cert-Chain")) mustBe false

      req.headers
        .find(_.name === headerName)
        .get
        .value()
        .contains("-----BEGIN CERTIFICATE-----") mustBe true
      req.headers
        .find(_.name === headerName)
        .get
        .value()
        .contains("-----END CERTIFICATE-----") mustBe true

      (200, "", List.empty)
    }
    for {
      _      <- beforeEach()
      route  <- createRouteWithConfig(
                  NgClientCertChainHeaderConfig(
                    sendPem = true,
                    pemHeaderName = "pem-header"
                  ),
                  rawResult = req => test(req, "pem-header")
                )
      route2 <- createRouteWithConfig(
                  NgClientCertChainHeaderConfig(
                    sendPem = true,
                    pemHeaderName = "X-Client-Cert-Pem"
                  ),
                  rawResult = req => test(req, "X-Client-Cert-Pem")
                )
      _      <- callRoute(route, Status.OK)
      _      <- callRoute(route2, Status.OK)
      _      <- afterEach()
    } yield {}
  }

  def onlySendDNs() = {
    def test(req: HttpRequest, headerName: String) = {
      req.headers.exists(_.name.equalsIgnoreCase("X-Client-Cert-Pem")) mustBe false
      req.headers.exists(_.name == headerName) mustBe true
      req.headers.exists(_.name.equalsIgnoreCase("X-Client-Cert-Chain")) mustBe false

      req.headers
        .find(_.name === headerName)
        .get
        .value()
        .contains(
          Json.stringify(
            Json.arr(JsString(DN("C=FR, ST=Paris, L=Paris, O=Client, OU=Dev, CN=test-client").stringify))
          )
        ) mustBe true

      (200, "", List.empty)
    }
    for {
      _      <- beforeEach()
      route  <- createRouteWithConfig(
                  NgClientCertChainHeaderConfig(
                    sendDns = true
                  ),
                  rawResult = req => test(req, "X-Client-Cert-DNs")
                )
      route2 <- createRouteWithConfig(
                  NgClientCertChainHeaderConfig(
                    sendDns = true,
                    dnsHeaderName = "custom-name"
                  ),
                  rawResult = req => test(req, "custom-name")
                )
      _      <- callRoute(route, Status.OK)
      _      <- callRoute(route2, Status.OK)
      _      <- afterEach()
    } yield {}
  }

  def onlySendChain() = {
    def test(req: HttpRequest, headerName: String) = {
      req.headers.exists(_.name.equalsIgnoreCase("X-Client-Cert-Pem")) mustBe false
      req.headers.exists(_.name.equalsIgnoreCase("X-Client-Cert-DNs")) mustBe false
      req.headers.exists(_.name == headerName) mustBe true

      val chain = Json
        .parse(
          req.headers
            .find(_.name === headerName)
            .get
            .value()
        )
        .asInstanceOf[JsArray]
        .value
        .head

      val expected = Json.obj(
        "subjectDN"    -> "ST=Paris, OU=Dev, O=Client, L=Paris, CN=test-client, C=FR",
        "issuerDN"     -> "ST=Paris, OU=Dev, O=TestCA, L=Paris, CN=TestCA, C=FR",
        "notAfter"     -> 4919050627000L,
        "notBefore"    -> 1765450627000L,
        "serialNumber" -> "f778ebb4e219c51743105e1b2b28c86516af71e",
        "subjectCN"    -> "test-client",
        "issuerCN"     -> "TestCA"
      )

      chain.selectAsString("subjectDN") mustBe expected.selectAsString("subjectDN")
      chain.selectAsString("issuerDN") mustBe expected.selectAsString("issuerDN")
      chain.selectAsLong("notAfter") mustBe expected.selectAsLong("notAfter")
      chain.selectAsLong("notBefore") mustBe expected.selectAsLong("notBefore")
      chain.selectAsString("serialNumber") mustBe expected.selectAsString("serialNumber")
      chain.selectAsString("subjectCN") mustBe expected.selectAsString("subjectCN")
      chain.selectAsString("issuerCN") mustBe expected.selectAsString("issuerCN")

      (200, "", List.empty)
    }
    for {
      _      <- beforeEach()
      route  <- createRouteWithConfig(
                  NgClientCertChainHeaderConfig(
                    sendChain = true
                  ),
                  rawResult = req => test(req, "X-Client-Cert-Chain")
                )
      route2 <- createRouteWithConfig(
                  NgClientCertChainHeaderConfig(
                    sendChain = true,
                    chainHeaderName = "custom-name"
                  ),
                  rawResult = req => test(req, "custom-name")
                )
      _      <- callRoute(route, Status.OK)
      _      <- callRoute(route, Status.OK)
      _      <- afterEach()
    } yield {}
  }
}
