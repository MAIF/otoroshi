package otoroshi.statefulclients

import io.vertx.pgclient.PgConnectOptions
import io.vertx.sqlclient.{Pool, PoolOptions}
import otoroshi.utils.http.MtlsConfig
import otoroshi.utils.pg.PgClientOptions
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.{JsObject, JsValue}

import java.util.concurrent.atomic.AtomicBoolean

object PgStatefulClientConfig {
  def apply(obj: JsObject) = new PgStatefulClientConfig(
    obj.select("uri").asString,
    obj.select("poolSize").asOpt[Int].getOrElse(10),
    MtlsConfig.read(obj.select("mtlsConfig").asOpt[JsValue])
  )
  // the apply of the client before it had tls settings, for the code compiled against it
  def apply(uri: String, poolSize: Int): PgStatefulClientConfig = new PgStatefulClientConfig(uri, poolSize)
}

/**
 * A pool on a postgresql database. The uri gives the tls mode (`sslmode`), `mtlsConfig` the certificates to trust or to
 * present: see [[PgClientOptions]].
 */
case class PgStatefulClientConfig(uri: String, poolSize: Int = 10, mtlsConfig: MtlsConfig = MtlsConfig())
    extends StatefulClientConfig[Pool] {

  // the constructor and the copy of the client before it had tls settings, for the code compiled against them: a default
  // value is resolved where the code is compiled, so a new field changes the signature of the generated ones. A copy
  // written by hand replaces the generated one, so the full copy is written too
  def this(uri: String, poolSize: Int) = this(uri, poolSize, MtlsConfig())

  def copy(uri: String, poolSize: Int): PgStatefulClientConfig = new PgStatefulClientConfig(uri, poolSize, mtlsConfig)

  def copy(
      uri: String = this.uri,
      poolSize: Int = this.poolSize,
      mtlsConfig: MtlsConfig = this.mtlsConfig
  ): PgStatefulClientConfig = new PgStatefulClientConfig(uri, poolSize, mtlsConfig)

  private val open = new AtomicBoolean(false)

  override def start(env: otoroshi.env.Env): Pool = {
    val connectOptions = PgClientOptions.withTls(PgConnectOptions.fromUri(uri), mtlsConfig)(using env)
    val poolOptions    = new PoolOptions().setMaxSize(poolSize)
    val pool           = Pool.pool(connectOptions, poolOptions)
    open.set(true)
    pool
  }

  override def stop(client: Pool): Unit = {
    open.set(false)
    client.close()
  }

  override def isOpen(client: Pool): Boolean = open.get()

  override def isSameConfig(other: StatefulClientConfig[?]): Boolean = other match {
    case p: PgStatefulClientConfig => p.uri == uri && p.poolSize == poolSize && p.mtlsConfig == mtlsConfig
    case _                         => false
  }
}
