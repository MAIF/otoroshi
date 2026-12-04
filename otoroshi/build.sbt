import xerial.sbt.Sonatype._

name := """otoroshi"""
organization := "fr.maif"
version := "18.3.0-dev"
scalaVersion := scalaLangVersion
maintainer := "mathieu.ancelin@serli.com"

ThisBuild / evictionErrorLevel := Level.Warn

inThisBuild(
  List(
    description := "Lightweight api management on top of a modern http reverse proxy",
    startYear := Some(2017),
    // organization := "fr.maif",
    homepage := Some(url("https://github.com/MAIF/otoroshi")),
    licenses := List("Apache-2.0" -> url("http://www.apache.org/licenses/LICENSE-2.0")),
    sonatypeProfileName := "fr.maif",
    scmInfo := Some(
      ScmInfo(
        url("https://github.com/MAIF/otoroshi"),
        "scm:git@github.com:MAIF/otoroshi.git"
      )
    ),
    // publishMavenStyle := true,
    developers := List(
      Developer(
        "mathieuancelin",
        "Mathieu Ancelin",
        "mathieu.ancelin@serli.com",
        url("https://github.com/mathieuancelin")
      ),
      Developer(
        "quentinovega",
        "Quentin Aubert",
        "",
        url("https://github.com/quentinovega")
      ),
      Developer(
        "Zwiterrion",
        "Etienne Anne",
        "",
        url("https://github.com/Zwiterrion")
      ),
      Developer(
        "baudelotphilippe",
        "Philippe Baudelot",
        "",
        url("https://github.com/baudelotphilippe")
      )
    )
  )
)

lazy val root = (project in file("."))
  .enablePlugins(PlayScala, PlayPekkoHttp2Support)
  .disablePlugins(PlayFilters)

lazy val scalaLangVersion        = "3.8.4"
lazy val metricsVersion          = "4.2.39"
lazy val acme4jVersion           = "5.1.0"
lazy val prometheusVersion       = "0.16.0"
lazy val playJsonVersion         = "3.0.6"
lazy val webAuthnVersion         = "2.9.0"
lazy val kubernetesVersion       = "27.0.0"
lazy val bouncyCastleVersion     = "1.85"
lazy val bouncyCastleExtVersion  = "1.78.1"
lazy val pulsarVersion           = "2.12.0.1"
lazy val openTelemetryVersion    = "1.65.0"
lazy val openTelemetryZipkinVersion = "1.64.0"// zipkin exporter not in 1.65 because the project ended in favor of otlp exporter
lazy val jacksonVersion             = "2.22.2"
lazy val jacksonAnnotationVersion   = "2.22" // jackson-annotations is versioned at the minor level only

lazy val pekkoVersion               = "1.6.0"
lazy val pekkoHttpVersion           = "1.4.0"
lazy val pekkoConnectorsS3Version   = "1.3.0"
lazy val pekkoConnectorsKafkaVersion = "1.1.0"
lazy val reactorNettyVersion         = "1.3.6"
lazy val nettyVersion                     = "4.2.17.Final"
lazy val nettyIncubatorTransportVersion   = "0.0.26.Final"
lazy val scramVersion                     = "3.4"
lazy val brotli4jVersion                  = "1.23.0"

lazy val excludesJackson         = Seq(
  ExclusionRule(organization = "com.fasterxml.jackson.core"),
  ExclusionRule(organization = "com.fasterxml.jackson.datatype"),
  ExclusionRule(organization = "com.fasterxml.jackson.dataformat")
)
lazy val excludeScalaJava8Compat = Seq(
  ExclusionRule(organization = "org.scala-lang.modules")
)
lazy val excludeSlf4jAndJackson  = excludesJackson ++ Seq(
  ExclusionRule(organization = "org.slf4j")
)
lazy val excludeSlf4jAndJacksonAndPlayJson  = excludeSlf4jAndJackson ++ Seq(
  ExclusionRule(organization = "org.playframework", name = "play-json"),
)

scalacOptions ++= Seq(
  // accept Scala 2.13 syntax (e.g. un-parenthesized typed lambda params) as warnings during the
  // migration, to keep the diff minimal instead of rewriting hundreds of call-sites
  //"-source:3.0-migration",
  //"-rewrite",
  //"-source:3.8-migration",
  "-explain",
  "-feature",
  "-explain-cyclic",
  "-language:higherKinds",
  "-language:implicitConversions",
  "-language:existentials",
  "-language:postfixOps",
  // scala3-library_3 declares `scala.caps` as both a package and an object
  "-Wconf:msg=package scala contains object and package with same name:s",
)

// Pekko 1.6 upstream is used directly (no more patched akka-stream from the lib directory):
// the TLS 1.3 handshake session fix has been part of Pekko since 1.1.0.

// Pin every Pekko artifact to the same version to avoid mixed-version conflicts.
dependencyOverrides ++= Seq(
  "org.apache.pekko" %% "pekko-actor"                 % pekkoVersion,
  "org.apache.pekko" %% "pekko-stream"                % pekkoVersion,
  "org.apache.pekko" %% "pekko-slf4j"                 % pekkoVersion,
  "org.apache.pekko" %% "pekko-actor-typed"           % pekkoVersion,
  "org.apache.pekko" %% "pekko-serialization-jackson" % pekkoVersion,
  "org.apache.pekko" %% "pekko-protobuf-v3"           % pekkoVersion,
  "org.apache.pekko" %% "pekko-http"                  % pekkoHttpVersion,
  "org.apache.pekko" %% "pekko-http-core"             % pekkoHttpVersion,
  "org.apache.pekko" %% "pekko-http-xml"              % pekkoHttpVersion,
  "org.apache.pekko" %% "pekko-parsing"               % pekkoHttpVersion,
  "org.scala-lang.modules" %% "scala-xml"             % "2.3.0",
  // netty 4.2 split netty-codec: io.netty.handler.codec.{DefaultHeaders,ByteToMessageDecoder,...}
  // now live in netty-codec-base. Some deps (artemis-core-client, awssdk netty-nio-client) still
  // ask for netty-codec 4.1.x, which ships those same class names with the 4.1 signatures and
  // shadows netty-codec-base on the classpath -> NoSuchMethodError DefaultHeaders.containsAny at
  // runtime. Keep netty-codec on nettyVersion so only the 4.2 copies are loaded.
  "io.netty"               % "netty-codec"             % nettyVersion,
  // diffson-play-json 4.7.0 asks for play-json 3.1.0-M9, where JsBoolean.unapply returns Some
  // instead of Option: code compiled against it breaks (NoSuchMethodError) when the 3.0.x copy
  // is the one shipped. Pin play-json so compile and runtime agree.
  "org.playframework"      %% "play-json"               % playJsonVersion
)

libraryDependencies ++= Seq(
  ws,
  filters,
  "com.softwaremill.macwire"        %% "macros"                               % "2.6.7"  % "provided",
  "org.playframework"               %% "play-json"                            % playJsonVersion,
  "org.playframework"               %% "play-json-joda"                       % playJsonVersion,
  "io.github.rediscala"             %% "rediscala"                            % "2.1.0",
  ("com.github.gphat"               %% "censorinus"                           % "2.1.16").cross(CrossVersion.for3Use2_13),
  "org.apache.pekko"                %% "pekko-actor"                          % pekkoVersion,
  "org.apache.pekko"                %% "pekko-stream"                         % pekkoVersion,
  "org.apache.pekko"                %% "pekko-slf4j"                          % pekkoVersion,
  "org.apache.pekko"                %% "pekko-actor-typed"                    % pekkoVersion,
  "org.apache.pekko"                %% "pekko-serialization-jackson"          % pekkoVersion,
  "org.apache.pekko"                %% "pekko-http"                           % pekkoHttpVersion,
  "org.apache.pekko"                %% "pekko-http-xml"                       % pekkoHttpVersion,
  "org.apache.pekko"                %% "pekko-connectors-kafka"               % pekkoConnectorsKafkaVersion,
  "org.apache.pekko"                %% "pekko-connectors-s3"                  % pekkoConnectorsS3Version,
  "com.spotify.metrics"              % "semantic-metrics-core"                % "1.2.0",
  "io.dropwizard.metrics"            % "metrics-jmx"                          % metricsVersion excludeAll (excludesJackson: _*), // Apache 2.0
  "io.dropwizard.metrics"            % "metrics-json"                         % metricsVersion excludeAll (excludesJackson: _*), // Apache 2.0
  "io.prometheus"                    % "simpleclient_common"                  % prometheusVersion excludeAll (excludesJackson: _*), // Apache 2.0
  "io.prometheus"                    % "simpleclient_dropwizard"              % prometheusVersion excludeAll (excludesJackson: _*), // Apache 2.0
  "com.auth0"                        % "java-jwt"                             % "4.6.0" excludeAll (excludesJackson: _*),
  "com.auth0"                        % "jwks-rsa"                             % "0.24.1" excludeAll (excludesJackson: _*), // https://github.com/auth0/jwks-rsa-java
  "com.nimbusds"                     % "nimbus-jose-jwt"                      % "10.9.1",
  "de.svenkubiak"                    % "jBCrypt"                              % "0.4.3",
  "io.github.classgraph"             % "classgraph"                           % "4.8.192" excludeAll (excludesJackson: _*),
  "com.comcast"                     %% "ip4s-core"                            % "3.8.0",
  "com.yubico"                       % "webauthn-server-core"                 % webAuthnVersion excludeAll (excludesJackson: _*),
  "com.yubico"                       % "webauthn-server-attestation"          % webAuthnVersion excludeAll (excludesJackson: _*),
  "com.yubico"                       % "yubico-util"                          % webAuthnVersion excludeAll (excludesJackson: _*),
  "com.maxmind.geoip2"               % "geoip2"                               % "5.2.0",
  "com.blueconic"                    % "browscap-java"                        % "1.5.1",
  "javax.xml.bind"                   % "jaxb-api"                             % "2.3.1", // https://stackoverflow.com/questions/48204141/replacements-for-deprecated-jpms-modules-with-java-ee-apis/48204154#48204154
  "com.sun.xml.bind"                 % "jaxb-core"                            % "4.0.9",
  "com.github.blemale"              %% "scaffeine"                            % "5.3.0",
  "org.shredzone.acme4j"             % "acme4j-client"                        % acme4jVersion excludeAll (excludeSlf4jAndJackson: _*),
  "com.arakelian"                    % "java-jq"                              % "2.0.0" excludeAll (excludesJackson: _*),
  // lettuce 7.x and vertx 5.x both require netty 4.2 (they use
  // io.netty.channel.MultiThreadIoEventLoopGroup, absent from 4.1): keep them in sync with
  // nettyVersion. Both are covered by functional.LettuceDatastoreSpec / functional.PgDatastoreSpec,
  // which boot otoroshi on a real redis / postgresql started with testcontainers.
  "io.lettuce"                       % "lettuce-core"                         % "7.7.0.RELEASE" excludeAll (excludesJackson: _*),
  "io.vertx"                         % "vertx-pg-client"                      % "5.1.6",
  // vertx-pg-client declares scram-client as an optional dependency, so it has to be added
  // explicitly, otherwise SCRAM-SHA-256 auth (the default on modern postgresql) fails with
  // "Scram authentication not supported, missing com.ongres.scram:scram-client"
  "com.ongres.scram"                 % "scram-common"                         % scramVersion,
  "com.ongres.scram"                 % "scram-client"                         % scramVersion,
  "com.jayway.jsonpath"              % "json-path"                            % "3.0.0",
  "com.cronutils"                    % "cron-utils"                           % "9.2.1",
  "org.apache.commons"               % "commons-lang3"                        % "3.20.0",
  "org.apache.commons"               % "commons-text"                         % "1.15.0",
  "com.datastax.oss"                 % "java-driver-core"                     % "4.17.0" excludeAll (excludesJackson: _*),
  "org.gnieh"                       %% "diffson-play-json"                    % "4.7.0" excludeAll ExclusionRule(organization = "org.apache.pekko"),
  "io.kubernetes"                    % "client-java"                          % kubernetesVersion excludeAll (excludesJackson: _*),
  "io.kubernetes"                    % "client-java-extended"                 % kubernetesVersion excludeAll (excludesJackson: _*),
  "org.bouncycastle"                 % "bcpkix-jdk18on"                       % bouncyCastleVersion excludeAll (excludesJackson *),
  "org.bouncycastle"                 % "bcprov-ext-jdk18on"                   % bouncyCastleExtVersion excludeAll (excludesJackson *),
  "org.bouncycastle"                 % "bcprov-jdk18on"                       % s"$bouncyCastleVersion.2" excludeAll (excludesJackson *),
  // pulsar4s-play-json pulls the legacy com.typesafe.play:play-json (same play.api.libs.json
  // package, different groupId so never evicted): its JsBoolean$ shadows ours in the fat jar.
  "com.clever-cloud.pulsar4s"       %% "pulsar4s-play-json"                   % pulsarVersion excludeAll ((excludesJackson :+ ExclusionRule(organization = "com.typesafe.play")): _*),
  "com.clever-cloud.pulsar4s"       %% "pulsar4s-core"                        % pulsarVersion excludeAll (excludesJackson: _*),
  "com.clever-cloud.pulsar4s"       %% "pulsar4s-pekko-streams"               % pulsarVersion excludeAll (excludesJackson: _*),
  "org.jsoup"                        % "jsoup"                                % "1.23.1",
  "org.biscuitsec"                   % "biscuit"                              % "4.0.1",
  "org.opensaml"                     % "opensaml-core"                        % "4.0.1",
  "org.opensaml"                     % "opensaml-saml-api"                    % "4.0.1",
  "org.opensaml"                     % "opensaml-saml-impl"                   % "4.0.1",
  "org.openjdk.jol"                  % "jol-core"                             % "0.17",
  "org.typelevel"                   %% "squants"                              % "1.8.3" excludeAll (excludesJackson: _*),
  // fix multiple CVEs
  "com.fasterxml.jackson.core"       % "jackson-core"                         % jacksonVersion,
  "com.fasterxml.jackson.core"       % "jackson-annotations"                  % jacksonAnnotationVersion,
  "com.fasterxml.jackson.core"       % "jackson-databind"                     % jacksonVersion,
  "com.fasterxml.jackson.dataformat" % "jackson-dataformat-yaml"              % jacksonVersion,
  "com.fasterxml.jackson.dataformat" % "jackson-dataformat-cbor"              % jacksonVersion,
  "com.fasterxml.jackson.datatype"   % "jackson-datatype-jdk8"                % jacksonVersion,
  "com.fasterxml.jackson.module"    %% "jackson-module-scala"                 % jacksonVersion,
  "org.yaml"                         % "snakeyaml"                            % "2.6" excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-api"                    % openTelemetryVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-bom"                    % openTelemetryVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-context"                % openTelemetryVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-sdk"                    % openTelemetryVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-sdk-common"             % openTelemetryVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-sdk-logs"               % openTelemetryVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-sdk-metrics"            % openTelemetryVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-sdk-trace"              % openTelemetryVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-exporter-logging"       % openTelemetryVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-exporter-otlp"          % openTelemetryVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-exporter-zipkin"        % openTelemetryZipkinVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry"                 % "opentelemetry-exporter-sender-okhttp" % openTelemetryVersion excludeAll (excludesJackson: _*),
  "io.opentelemetry.instrumentation" % "opentelemetry-logback-appender-1.0"   % "2.30.0-alpha" excludeAll (excludesJackson: _*),
  "com.amazonaws"                    % "aws-java-sdk-secretsmanager"          % "1.12.797" excludeAll (excludesJackson: _*),
  "org.apache.logging.log4j"         % "log4j-api"                            % "2.26.1",
  "org.sangria-graphql"             %% "sangria"                              % "4.2.19",
  "org.bigtesting"                   % "routd"                                % "1.0.7",
  // brotli4j picks its native library through maven os profiles, so a plain dependency only brings the
  // one of the machine that resolves it: the ci runner for otoroshi.jar, and then the multi-arch docker
  // image built from that jar. The native of each platform otoroshi ships to is listed, so the same jar
  // loads brotli on all of them (elsewhere the brotli plugin sends responses uncompressed).
  "com.aayushatharva.brotli4j"       % "brotli4j"                             % brotli4jVersion,
  "com.aayushatharva.brotli4j"       % "native-linux-x86_64"                  % brotli4jVersion,
  "com.aayushatharva.brotli4j"       % "native-linux-aarch64"                 % brotli4jVersion,
  "com.aayushatharva.brotli4j"       % "native-linux-armv7"                   % brotli4jVersion,
  //"com.aayushatharva.brotli4j"       % "native-linux-s390x"                   % brotli4jVersion,
  //"com.aayushatharva.brotli4j"       % "native-linux-ppc64le"                 % brotli4jVersion,
  "com.aayushatharva.brotli4j"       % "native-linux-riscv64"                 % brotli4jVersion,
  "com.aayushatharva.brotli4j"       % "native-osx-x86_64"                    % brotli4jVersion,
  "com.aayushatharva.brotli4j"       % "native-osx-aarch64"                   % brotli4jVersion,
  //"com.aayushatharva.brotli4j"       % "native-windows-x86_64"                % brotli4jVersion,
  //"com.aayushatharva.brotli4j"       % "native-windows-aarch64"               % brotli4jVersion,
  "io.azam.ulidj"                    % "ulidj"                                % "2.0.0",
  "fr.maif"                         %% "wasm4s"                               % "5.0.3" classifier "bundle",
  "com.google.crypto.tink"           % "tink"                                 % "1.23.0",
  "com.google.auth"                  % "google-auth-library-oauth2-http"      % "1.50.0",
  "io.swagger.core.v3"               % "swagger-core-jakarta"                 % "2.2.54" excludeAll (excludeSlf4jAndJacksonAndPlayJson *),
  // swagger-scala-module dropped: no Scala 3 build and pulls Akka. We keep the Java swagger-core
  // above; case classes are introspected through jackson-module-scala (see ResourceVersion.modelConverters).
  "org.scala-lang.modules"          %% "scala-java8-compat"                   % "1.0.2",
  // new http stack ;)
  "io.projectreactor.netty"          % "reactor-netty-core"                        % reactorNettyVersion,
  "io.projectreactor.netty"          % "reactor-netty-http"                        % reactorNettyVersion,
  "io.netty"                         % "netty-transport-native-kqueue"             % nettyVersion,
  "io.netty"                         % "netty-transport-native-kqueue"             % nettyVersion classifier "osx-aarch_64" classifier "osx-x86_64",
  "io.netty"                         % "netty-transport-native-epoll"              % nettyVersion,
  "io.netty"                         % "netty-transport-native-epoll"              % nettyVersion classifier "linux-x86_64" classifier "linux-aarch_64",
  // "io.netty.incubator"               % "netty-incubator-transport-native-io_uring" % nettyIncubatorTransportVersion,
  // "io.netty.incubator"               % "netty-incubator-transport-native-io_uring" % nettyIncubatorTransportVersion classifier "linux-x86_64" classifier "linux-aarch_64",
  // quic/http3 graduated out of io.netty.incubator into netty proper with 4.2: same classes, new
  // packages (io.netty.incubator.codec.{quic,http3} -> io.netty.handler.codec.{quic,http3}) and
  // versioned with netty itself, so they can no longer drift from the core.
  "io.netty"                         % "netty-codec-native-quic"                   % nettyVersion,
  "io.netty"                         % "netty-codec-native-quic"                   % nettyVersion classifier "linux-x86_64" classifier "linux-aarch_64" classifier "osx-x86_64" classifier "osx-aarch_64",
  "io.netty"                         % "netty-codec-http3"                         % nettyVersion,
  "io.netty"                         % "netty-pkitesting"                          % nettyVersion,
  // tests
  "org.scalatestplus.play"          %% "scalatestplus-play"                   % "7.0.2"  % Test,
  "com.networknt"                    % "json-schema-validator"                % "3.0.6" excludeAll (excludeSlf4jAndJackson *),
  "jakarta.jms"                      % "jakarta.jms-api"                      % "3.1.0",
  "org.apache.activemq"              % "artemis-jakarta-client"               % "2.55.0" excludeAll (excludeSlf4jAndJackson *),
  "com.dimafeng"                    %% "testcontainers-scala-scalatest"       % "0.44.1" % Test,
  // pinned to 1.44.0: 1.47.0+ crashes at browser/context teardown with
  // "Cannot find module './../../package.json'" (getPlaywrightVersion in
  // HarTracer.stop), which hangs the JVM test forever. See microsoft/playwright#35727.
  "com.microsoft.playwright"         % "playwright"                           % "1.62.0" % Test
)

PlayKeys.devSettings := Seq("play.server.http.port" -> "9999")

// Twirl 2.x still hardcodes `import scala.language.adhocExtensions` in generated template wrappers,
// but the marker val was removed from scala.runtime.stdLibPatches.language in Scala 3.8. Stripping
// the now-defunct import from the generated sources produces identical bytecode.
Compile / TwirlKeys.compileTemplates := {
  val generated = (Compile / TwirlKeys.compileTemplates).value
  generated.foreach { f =>
    val orig    = IO.read(f)
    val patched = orig.replace("import scala.language.adhocExtensions", "")
    if (patched != orig) IO.write(f, patched)
  }
  generated
}

// Maven Central enforces a monthly storage quota per namespace and a single otoroshi release used
// to weigh ~218Mb there, 157Mb of which was the scaladoc jar alone. Central still requires a
// -javadoc.jar for a deployment to validate, but explicitly allows a placeholder one, so document
// nothing: `doc` then produces an empty scaladoc and `packageDoc` a ~1Kb jar. Nothing else in the
// build consumes the scaladoc (the published manual is built by scripts/doc.sh).
Compile / doc / sources := Seq.empty

// sbt-sbom unconditionally appends the cyclonedx SBOM to packagedArtifacts, so publishSigned was
// uploading another ~850Kb to Central on every release. The SBOM is still generated by
// `Provided / makeBom` during the build and shipped as an asset of the github release, which is
// where consumers actually look for it.
packagedArtifacts := packagedArtifacts.value.filterNot { case (art, _) => art.`type` == "cyclonedx" }

// scalafmtVersion in ThisBuild := "1.2.0"

Test / parallelExecution := false
//IntegrationTest / testForkedParallel := false
//IntegrationTest / fork := true

Test / javaOptions ++= Seq(
  "--add-opens=java.base/javax.net.ssl=ALL-UNNAMED",
  "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
  "--add-exports=java.base/sun.security.x509=ALL-UNNAMED",
  "--add-opens=java.base/sun.security.ssl=ALL-UNNAMED",
  "--enable-native-access=ALL-UNNAMED"
)

// Every spec that boots an otoroshi instance leaves process-global state behind
// (DynamicSSLEngineProvider, OtoroshiEnvHolder, ...), which is not reset when the instance stops.
// Two such specs in the same JVM make the second one fail on stale state - FrontendTlsSpec for
// instance times out waiting for its certificates. Give each suite its own forked JVM so a run
// covering several of them is meaningful. Forking is also what makes the --add-opens above apply.
Test / fork := true
Test / testGrouping := {
  // hoisted out of the map below: task `.value` calls are not allowed inside an
  // anonymous function (they are evaluated eagerly anyway, so this is equivalent).
  val forkOptions = ForkOptions().withRunJVMOptions((Test / javaOptions).value.toVector)
  (Test / definedTests).value.map { test =>
    Tests.Group(
      name = test.name,
      tests = Seq(test),
      runPolicy = Tests.SubProcess(forkOptions)
    )
  }
}
// With forked tests, ScalaTest ships its events back to the sbt JVM through a socket, as plain java
// serialization. sbt's default layering puts the scala library in its own layer, so the sbt side
// resolves scala.util.Left from scala-library 3.8.4 while the fork - a flat classpath where the
// wasm4s "bundle" jar comes first and vendors the whole scala 2.13.16 library - writes the 2.13 one.
// The serialVersionUIDs differ (-525309787470473293 vs 5957413767938667481), so the very first
// TestFailed event (the only kind carrying a Left, via TestFailedException.posOrStackDepthFun) dies
// on InvalidClassException. ScalaTest then closes the socket and waits forever in server.accept()
// (Framework.scala:906) for a client that never reconnects: sbt hangs until CI kills the job, and
// the failing test is never reported. Flat layering makes both sides read the same scala library.
Test / classLoaderLayeringStrategy := ClassLoaderLayeringStrategy.Flat

usePgpKeyHex("4EFDC6FC2DEC936B13B7478C2F8C0F4E1D397E7F")
sonatypeProjectHosting := Some(GitHubHosting("MAIF", "otoroshi", "mathieu.ancelin@serli.com"))
sonatypeRepository := "https://ossrh-staging-api.central.sonatype.com/service/local/"
sonatypeCredentialHost := sonatypeCentralHost
// sbt-ci-release 1.11.0 points publishTo at its own local staging directory (target/sona-staging),
// which only sbt-sonatype 4's sonaRelease knows how to read. We release with sonatypeBundleRelease
// from sbt-sonatype 3.12.2, so publishSigned must write into sonatypeBundleDirectory instead
// (target/sonatype-staging/<version>-bundle). Without this, the release fails with BUNDLE_ZIP_ERROR.
publishTo := sonatypePublishToBundle.value
licenses += ("Apache-2.0", url("https://opensource.org/licenses/Apache-2.0"))
//githubOwner := "MAIF"
//githubRepository := "otoroshi"
// githubTokenSource := TokenSource.Environment("GITHUB_PACKAGES_TOKEN")

// assembly
assembly / mainClass := Some("play.core.server.ProdServerStart")
assembly / test := {}
assembly / assemblyJarName := "otoroshi.jar"
assembly / fullClasspath += Attributed.blank(PlayKeys.playPackageAssets.value)
assembly / assemblyMergeStrategy := { e =>
  e match {
    case path if path.contains("com/upokecenter/util")                  => MergeStrategy.first
    case path if path.contains("org/slf4j/impl")                        => MergeStrategy.first
    case path if path.contains("edu/umd/cs/findbugs/annotations")       => MergeStrategy.first
    // The wasm4s "bundle" jar vendors an entire scala library (2.13.16 base + its own scala 3
    // runtime): 3430 of its classes collide with scala-library 3.8.4 and every one of them differs
    // byte-wise. That jar sorts before scala-library on the classpath, so MergeStrategy.first was
    // packing wasm4s's stdlib into otoroshi.jar instead of ours - scala/runtime/LazyVals$ and
    // scala/collection/immutable/List included. The bundle is still required for org.extism.sdk
    // (the plain wasm4s jar does not ship it), so keep the jar but never take scala/** from it.
    // MergeStrategy.last would not do: scala-reflect 2.13.0 also ships scala/** and would win.
    // "library.properties" is scala-library's own version stamp, at the root of the jar rather
    // than under scala/, hence the second case.
    case PathList("scala", _*) | "library.properties"                   =>
      CustomMergeStrategy("preferRealScalaLibrary") { deps =>
        val fromScalaLib = deps.find(
          _.module.exists { m =>
            // scala-reflect 2.13.0 is deliberately not in here: it also ships scala/**
            m.organization == "org.scala-lang" &&
            (m.name == "scala-library" || m.name.startsWith("scala3-library"))
          }
        )
        val chosen = fromScalaLib.getOrElse(deps.head)
        Right(Vector(JarEntry(chosen.target, chosen.stream)))
      }
    case PathList("org", "apache", "commons", "logging", xs @ _*)       => MergeStrategy.first
    case PathList("org", "apache", "commons", "lang", xs @ _*)          => MergeStrategy.first
    case PathList("org", "apache", "commons", "collections", xs @ _*)   => MergeStrategy.first
    case PathList(
          "org",
          "apache",
          "maven",
          "surefire",
          "shade",
          "org",
          "apache",
          "maven",
          "shared",
          "utils",
          "StringUtils.class"
        ) =>
      MergeStrategy.first
    case PathList("io", "sundr", xs @ _*)                               => MergeStrategy.first
    case PathList("com", "sun", "xml", xs @ _*)                         => MergeStrategy.first
    case PathList("com", "sun", "istack", xs @ _*)                      => MergeStrategy.first
    case PathList("com", "sun", "activation", xs @ _*)                  => MergeStrategy.first
    case PathList(ps @ _*) if ps.last == "io.netty.versions.properties" => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("reference-overrides.conf")   => MergeStrategy.concat
    case PathList(ps @ _*) if ps.contains("field_mask.proto")           => MergeStrategy.first // ???
    case PathList(ps @ _*) if ps.contains("plugin.proto")               =>
      MergeStrategy.first // ??? not sure if it uses the latest version for biscuit
    case PathList(ps @ _*) if ps.contains("descriptor.proto")           =>
      MergeStrategy.first // ??? not sure if it uses the latest version for biscuit
    case PathList(ps @ _*) if ps.contains("mailcap.default")            => MergeStrategy.first // ???
    case PathList(ps @ _*) if ps.contains("module-info.class")          => MergeStrategy.first // ???
    case PathList(ps @ _*) if ps.contains("ModuleUtil.class")           => MergeStrategy.first // ???
    case PathList(ps @ _*) if ps.contains("GuardedBy.class")            => MergeStrategy.first // ???
    case PathList(ps @ _*) if ps.contains("nowarn$.class")              => MergeStrategy.first // ???
    case PathList(ps @ _*) if ps.contains("nowarn.class")               => MergeStrategy.first // ???
    case PathList(ps @ _*) if ps.contains("reflection-config.json")     => MergeStrategy.first // ???
    case PathList(ps @ _*) if ps.contains("metadata.json")              => MergeStrategy.first // ??? hope webauthn comes first
    case PathList(ps @ _*) if ps.contains("version.conf")               => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("any.proto")                  => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("api.proto")                  => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("duration.proto")             => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("empty.proto")                => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("struct.proto")               => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("type.proto")                 => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("timestamp.proto")            => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("wrappers.proto")             => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("source_context.proto")       => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("native-image.properties")    => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("library.properties")         => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("public-suffix-list.txt")     => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("jna")                        => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("findbugsExclude.xml")        => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("okio.kotlin_module")         => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("reflect-config.json")        => MergeStrategy.first
    case PathList(ps @ _*) if ps.contains("okhttp.kotlin_module")       => MergeStrategy.first
    case PathList("META-INF", "MANIFEST.MF")                            => MergeStrategy.discard
    case PathList(ps @ _*) if ps.contains("MANIFEST.MF")                => MergeStrategy.first
    case path if path.contains("pekko/stream")                          => MergeStrategy.first
    case path if path.contains("org/bouncycastle")                      => MergeStrategy.first
    case path if path.contains("net/jpountz")                           => MergeStrategy.first
    case path if path.contains("play/api/libs/functional")              => MergeStrategy.first
    case path if path.contains("play/api/libs/json")                    => MergeStrategy.first
    case path if path.startsWith("okhttp3")                             => MergeStrategy.first
    case PathList("javax", xs @ _*)                                     => MergeStrategy.first
    case x                                                              =>
      val oldStrategy = (assembly / assemblyMergeStrategy).value
      oldStrategy(x)
  }
}

lazy val packageAll = taskKey[Unit]("PackageAll")
packageAll := {
  (Compile / dist).value
  (Compile / assembly).value
}

import play.sbt.PlayImport.PlayKeys._

publish / packagedArtifacts := {
  val artifacts: Map[sbt.Artifact, java.io.File] = (publishLocal / packagedArtifacts).value
  val assets: java.io.File                       = (Compile / playPackageAssets).value
  artifacts + (Artifact(moduleName.value, "jar", "jar", "assets") -> assets)
}

resolvers += Resolver.mavenLocal

bashScriptExtraDefines += """
addJava "--add-opens=java.base/javax.net.ssl=ALL-UNNAMED"
addJava "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED"
addJava "--add-opens=java.base/sun.net.www.protocol.file=ALL-UNNAMED"
addJava "--add-exports=java.base/sun.security.x509=ALL-UNNAMED"
addJava "--add-opens=java.base/sun.security.ssl=ALL-UNNAMED"
addJava "--enable-native-access=ALL-UNNAMED"
addJava "-Dlog4j2.formatMsgNoLookups=true"
"""

Revolver.enableDebugging(port = Integer.parseInt(sys.props.getOrElse("otoroshi.sbt.port", "5005")), suspend = false)

// CVE check settings
// import net.nmoncho.sbt.dependencycheck.settings._
// dependencyCheckNvdApi := NvdApiSettings(apiKey = sys.env.getOrElse("NVD_API_KEY", "NVD_API_KEY"))

// SBOM settings
bomFileName := "otoroshi-server.cdx.json"
bomFormat := "json"
projectType := "application"
includeBomSerialNumber := true
includeBomTimestamp := true
includeBomToolVersion := true
includeBomHashes := true
includeBomExternalReferences := true
includeBomDependencyTree := true

// run with: ~reStart
reStart / mainClass := Some("play.core.server.ProdServerStart")
reStart / javaOptions ++= Seq(
  "-Xms2g",
  "-Xmx8g",
  //"-Djdk.tls.namedGroups=X25519MLKEM768,SecP256r1MLKEM768,SecP384r1MLKEM1024", // Hybrid PQC forced at jdk level
  "--add-opens=java.base/javax.net.ssl=ALL-UNNAMED",
  "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
  "--add-exports=java.base/sun.security.x509=ALL-UNNAMED",
  "--add-opens=java.base/sun.security.ssl=ALL-UNNAMED",
  "--enable-native-access=ALL-UNNAMED",
  "-Dlog4j2.formatMsgNoLookups=true",
  //"-Dapp.rootScheme=https",
  "-Dotoroshi.revolver=true",
  "-Dotoroshi.env=dev",
  "-Dotoroshi.http.port=9999",
  "-Dotoroshi.https.port=9998",
  "-Dotoroshi.liveJs=true",
  "-Dotoroshi.adminPassword=password",
  "-Dotoroshi.domain=oto.tools",
  "-Dotoroshi.events.maxSize=0",
  "-Dotoroshi.cluster.mode=Leader",
  "-Dotoroshi.cluster.leader.name=otoroshi-leader-dev",
  "-Dotoroshi.tunnels.enabled=false",
  "-Dotoroshi.tunnels.default.enabled=false",
  "-Dotoroshi.tunnels.default.url=http://127.0.0.1:9999",
  "-Dotoroshi.instance.name=dev",
  "-Dotoroshi.vaults.enabled=true",
  "-Dotoroshi.privateapps.session.enabled=true",
  //"-Dotoroshi.loggers.otoroshi-papps-session-manager=DEBUG",
  //"-Dotoroshi.privateapps.subdomain=otoroshi",
  "-Dotoroshi.ssl.fromOutside.clientAuth=Dynamic",
  //"-Dotoroshi.ssl.fromOutside.clientAuth=Need",
  "-Dotoroshi.inmemory.modern=true",
  "-Dotoroshi.wasm.cache.ttl=2000",
  "-Dotoroshi.next.experimental.netty-server.enabled=true",
  "-Dotoroshi.next.experimental.netty-server.accesslog=true",
  "-Dotoroshi.next.experimental.netty-server.wiretap=false",
  "-Dotoroshi.next.experimental.netty-server.http3.enabled=true",
  //"-Dotoroshi.loggers.otoroshi-wasm-debug=DEBUG",
  //"-Dotoroshi.loggers.otoroshi-wasm-vm-pool=DEBUG",
  //"-Dotoroshi.loggers.otoroshi-wasm-integration=DEBUG",
  //"-Dotoroshi.loggers.otoroshi-proxy-wasm=TRACE",
  //"-Dotoroshi.loggers.otoroshi-experimental-netty-http3-client=DEBUG",
  //"-Dotoroshi.loggers.otoroshi-experimental-netty-http3-server=DEBUG",
//  "-Dotoroshi.loggers.otoroshi-plugins-kubernetes-crds-sync=OFF",
//  "-Dotoroshi.loggers.otoroshi-plugins-kubernetes-cert-sync=OFF",
//  "-Dotoroshi.loggers.otoroshi-plugins-kubernetes-crds-controller-job=OFF",
  "-Dotoroshi.options.enable-json-media-type-with-open-charset=true",
  "-Dotoroshi.next.state-sync-interval=1000",
  // "-Dotoroshi.next.experimental.netty-server.native.driver=IOUring",
  "-DVAULT_VALUE=admin-api-apikey-secret",
  "-Dapp.redis.lettuce.pooling.enabled=true",
  "-Dotoroshi.storage=file"
  //"-Dotoroshi.storage=ext:foo",
//  "-Dotoroshi.storage=lettuce",
//  "-Dapp.redis.lettuce.uri=redis-sentinel://masterpassword@localhost:26379?sentinelMasterId=mymaster",
//  "-Dapp.redis.lettuce.sentinels.password=sentinelpassword",
//  "-Dapp.redis.lettuce.sentinels.username=default"
  //"-Dotoroshi.storage=inmemory",
  //"-Dotoroshi.storage=pg",
  //"-Dotoroshi.storage=redis",
)
