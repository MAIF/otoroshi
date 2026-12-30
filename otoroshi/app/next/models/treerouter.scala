package otoroshi.next.models

import com.github.blemale.scaffeine.Scaffeine
import otoroshi.env.Env
import otoroshi.models.{ClientConfig, EntityLocation}
import otoroshi.netty.NettyRequestKeys
import otoroshi.next.extensions.HttpListenerNames
import otoroshi.utils.cache.types.UnboundedTrieMap
import otoroshi.utils.http.RequestImplicits.EnhancedRequestHeader
import otoroshi.utils.syntax.implicits.*
import otoroshi.utils.{RegexPool, TypedMap}
import play.api.Logger
import play.api.libs.json.*
import play.api.libs.typedmap
import play.api.mvc.request.{RemoteConnection, RequestTarget}
import play.api.mvc.{Headers, RequestHeader}

import java.net.{InetAddress, URI}
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicLong
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*

sealed trait RoutingStrategy {
  def json: JsValue
}
object RoutingStrategy       {
  case object Tree       extends RoutingStrategy { def json: JsValue = JsString("tree")       }
  case object StartsWith extends RoutingStrategy { def json: JsValue = JsString("startswith") }
  def parse(value: String): RoutingStrategy = value.toLowerCase() match {
    case "startswith" => StartsWith
    case _            => Tree
  }
}

case class NgMatchedRoutes(
    routes: Seq[NgRoute],
    path: String = "",
    pathParams: scala.collection.mutable.HashMap[String, String] = scala.collection.mutable.HashMap.empty,
    noMoreSegments: Boolean
) {
  def find(
      f: (NgRoute, String, scala.collection.mutable.HashMap[String, String], Boolean) => Boolean
  ): Option[NgMatchedRoute] = {
    routes.find(r => f(r, path, pathParams, noMoreSegments)).map { r =>
      // TODO: find a solution to cleanup the map from non desirable path params names
      // for request on /api/contracts/123/foo/foo on router like
      //   - /api/contracts/:id/foo/bar
      //   - /api/contracts/:cid/foo/foo
      // we want only Map(cid -> 123) and not Map(cid -> 123, id -> 123)
      NgMatchedRoute(r, path, pathParams, noMoreSegments)
    }
  }
}
case class NgMatchedRoute(
    route: NgRoute,
    path: String = "",
    pathParams: scala.collection.mutable.HashMap[String, String] = scala.collection.mutable.HashMap.empty,
    noMoreSegments: Boolean = false
) {
  def json: JsValue = Json.obj(
    "route_id"         -> route.id,
    "path"             -> path,
    "path_params"      -> pathParams,
    "no_more_segments" -> noMoreSegments
  )
}

object NgTreeRouter {
  def empty = NgTreeRouter(new UnboundedTrieMap[String, NgTreeNodePath](), scala.collection.mutable.ListBuffer.empty)
  def build(routes: Seq[NgRoute]): NgTreeRouter = {
    val root = NgTreeRouter.empty
    routes.foreach { route =>
      route.frontend.domains.foreach { dpath =>
        if (dpath.domainLowerCase.contains("*")) {
          root.wildcards.+=(NgRouteDomainAndPathWrapper(route, dpath.domainLowerCase, dpath.path))
        }
        val ptree = root.tree.getOrElseUpdate(dpath.domainLowerCase, NgTreeNodePath.empty)
        ptree.addSubRoutes(dpath.path.split("/").toSeq.filterNot(_.trim.isEmpty), route)
      }
    }
    // the most specific wildcard domain first, findWildcard takes the first one that matches
    root.copy(wildcards = root.wildcards.sortWith((r1, r2) => r1.domain.length.compareTo(r2.domain.length) > 0))
  }
}

case class NgRouteDomainAndPathWrapper(route: NgRoute, domain: String, path: String)

case class NgTreeRouter(
    tree: TrieMap[String, NgTreeNodePath],
    wildcards: scala.collection.mutable.ListBuffer[NgRouteDomainAndPathWrapper]
) {

  def json: JsValue = Json.obj(
    "tree"      -> JsObject(tree.toMap.view.mapValues(_.json).toMap),
    "wildcards" -> JsArray(wildcards.map(r => JsString(r.route.name)))
  )

  def findRoute(request: RequestHeader, attrs: TypedMap)(using env: Env): Option[NgMatchedRoute] = {
    // declared domains are lower cased when the tree is built, a forwarded host or another server may not be
    find(request.theDomain.toLowerCase, request.thePath, env.trailingSlashMeansExactSegments)
      .flatMap { routes =>
        val forCurrentListenerOnly = request.attrs
          .get(NettyRequestKeys.ListenerExclusiveKey)
          .orElse(attrs.get(otoroshi.plugins.Keys.ForCurrentListenerOnlyKey))
          .getOrElse(false)
        val _finalRoutes           = request.attrs.get(NettyRequestKeys.ListenerIdKey) match {
          case None                                     =>
            // println("should display on standard listener")
            routes.copy(routes =
              routes.routes
                .filter(r =>
                  r.notBoundToListener || r.boundToListener(HttpListenerNames.Standard) || r.boundToListener(
                    HttpListenerNames.Experimental
                  )
                )
                .sortBy(item => !(item.frontend.query.nonEmpty || item.frontend.headers.nonEmpty))
            )
          case Some(listener) if forCurrentListenerOnly =>
            // println("should display on exclusive")
            routes.copy(routes = routes.routes.filter(r => r.boundToListener(listener)))
          case Some(listener)                           =>
            // println("should display on non exclusive")
            routes.copy(routes = routes.routes.filter(r => r.notBoundToListener || r.boundToListener(listener)))
        }
        val finalRoutes            =
          if (_finalRoutes.routes.size < 2) _finalRoutes
          else
            _finalRoutes.copy(routes = _finalRoutes.routes.sortWith { case (routeA, routeB) =>
              val routeAWeight =
                routeA.frontend.cookies.size + routeA.frontend.query.size + routeA.frontend.headers.size
              val routeBWeight =
                routeB.frontend.cookies.size + routeB.frontend.query.size + routeB.frontend.headers.size
              routeAWeight > routeBWeight
            })
        val routeIds               = finalRoutes.routes.map(_.cacheableId)
        attrs.put(otoroshi.next.plugins.Keys.MatchedRoutesKey -> routeIds)
        finalRoutes.find((r, matchedPath, pathParams, noMoreSegments) =>
          r.matches(
            request,
            attrs,
            matchedPath,
            pathParams,
            noMoreSegments = noMoreSegments,
            skipDomainVerif = true,
            skipPathVerif = true
          )
        )
      }
  }

  /**
   * Whether any route serves that domain, exactly or through one of the wildcard domains. Domain only, no
   * path: unlike find / findWildcard, the answer does not depend on the path a route is mounted under.
   */
  def servesDomain(domain: String): Boolean = {
    val lower = domain.trim.toLowerCase
    tree.contains(lower) || wildcards.exists(route => RegexPool(route.domain).matches(lower))
  }

  // the same, without the routes that take any domain: they say nothing about this one
  def namesDomain(domain: String): Boolean = {
    val lower = domain.trim.toLowerCase
    tree.contains(lower) || wildcards.exists(route =>
      route.domain.exists(_.isLetterOrDigit) && RegexPool(route.domain).matches(lower)
    )
  }

  def find(domain: String, path: String, trailingSlashMeansExactSegments: Boolean): Option[NgMatchedRoutes] = {
    tree.get(domain) match {
      case Some(ptree) =>
        ptree.find(
          path.split("/").filterNot(_.trim.isEmpty).toIndexedSeq,
          path.endsWith("/"),
          "",
          scala.collection.mutable.HashMap.empty,
          trailingSlashMeansExactSegments
        )
      case None        => findWildcard(domain, path, trailingSlashMeansExactSegments)
    }
  }

  def findWildcard(domain: String, path: String, trailingSlashMeansExactSegments: Boolean): Option[NgMatchedRoutes] = {
    wildcards
      .find { route =>
        RegexPool(route.domain).matches(domain)
      }
      .flatMap(route => find(route.domain, path, trailingSlashMeansExactSegments))
  }
}

object NgTreeNodePath {

  val logger = Logger("otoroshi-next-tree-node-path")

  def addSubRoutes(current: NgTreeNodePath, segments: Seq[String], route: NgRoute): Unit = {
    if (segments.isEmpty) {
      current.addRoute(route)
    } else {
      val sub = current.tree.getOrElseUpdate(segments.head, NgTreeNodePath.empty)
      if (segments.size == 1) {
        sub.addRoute(route)
      } else {
        addSubRoutes(sub, segments.tail, route)
      }
    }
  }

  def empty: NgTreeNodePath =
    NgTreeNodePath(scala.collection.mutable.ListBuffer.empty, new UnboundedTrieMap[String, NgTreeNodePath])
}

case class NgTreeNodePath(
    routes: scala.collection.mutable.ListBuffer[NgRoute],
    tree: TrieMap[String, NgTreeNodePath]
) {
  lazy val wildcardCache                         =
    Scaffeine().maximumSize(100).expireAfterWrite(10.seconds).build[String, Option[NgTreeNodePath]]()
  // for a segment, the sub tree whose key it starts with and whether a plain key was tried. nothing that depends on
  // the request goes in there: the matched path and the path params differ from one request to the next
  lazy val segmentStartsWithCache                =
    Scaffeine().maximumSize(100).expireAfterWrite(10.seconds).build[String, (Option[NgTreeNodePath], Boolean)]()
  lazy val isLeaf: Boolean                       = tree.isEmpty
  lazy val wildcardEntry: Option[NgTreeNodePath] =
    tree.get("*") // lazy should be good as once built the mutable map is never mutated again
  lazy val hasWildcardKeys: Boolean                                    = wildcardKeys.nonEmpty
  lazy val wildcardKeys: scala.collection.Set[String]                  = tree.keySet.filter(_.contains("*"))
  lazy val hasNamedKeys: Boolean                                       = namedKeys.nonEmpty
  lazy val namedKeys: scala.collection.Set[String]                     = tree.keySet.filter(_.startsWith(":"))
  lazy val hasRegexKeys: Boolean                                       = regexKeys.nonEmpty
  lazy val regexKeys: scala.collection.Set[String]                     = tree.keySet.filter(v => v.startsWith("$") && v.endsWith(">"))
  lazy val isEmpty                                                     = routes.isEmpty && isLeaf
  def wildcardEntriesMatching(segment: String): Option[NgTreeNodePath] = wildcardCache.get(
    segment,
    _ => wildcardKeys.find(str => RegexPool(str).matches(segment)).flatMap(key => tree.get(key))
  )
  def addRoute(route: NgRoute): NgTreeNodePath = {
    routes.+=(route)
    this
  }
  def addSubRoutes(segments: Seq[String], route: NgRoute): Unit = {
    NgTreeNodePath.addSubRoutes(this, segments, route)
  }
  def json: JsValue                                                    = Json.obj(
    "routes" -> routes.map(r => JsString(r.name)),
    "leaf"   -> isLeaf,
    "tree"   -> JsObject(tree.toMap.view.mapValues(_.json).toMap)
  )
  def find(
      segments: Seq[String],
      endsWithSlash: Boolean,
      path: String,
      pathParams: scala.collection.mutable.HashMap[String, String],
      trailingSlashMeansExactSegments: Boolean
  ): Option[NgMatchedRoutes] = {
    segments.headOption match {
      case None if routes.isEmpty => None
      case None                   => NgMatchedRoutes(routes.toSeq, path, pathParams, noMoreSegments = true).some
      case Some(head)             => {
        val mptree = tree
          .get(head)
          .applyOnWithPredicate(opt => if (opt.isEmpty) (hasNamedKeys || hasRegexKeys) else false) { _ =>
            // here is how to solve the case where the user do something like
            // - /api/contracts/:contract-id/items
            // - /api/contracts/:contract/fifou
            namedKeys.map(nk => pathParams.+=(nk.replaceFirst(":", "") -> head))
            val nroute = namedKeys
              .map(k => tree.get(k))
              .collect { case Some(ptree) => ptree }
              .fold(NgTreeNodePath.empty)((a, b) => a.copy(routes = a.routes ++ b.routes, tree = a.tree ++ b.tree))
            // handling regex path params like /api/contracts/$id<[0-9]+>/items
            val matchingRegexKeys = {
              regexKeys
                .map(k => (k, k.split("<").tail.mkString("<").init))
                .filter(reg => RegexPool.regex(reg._2).matches(head))
            }
            matchingRegexKeys.map(nk => pathParams.+=(nk._1.substring(1).split("<").head -> head))
            val rroute = matchingRegexKeys
              .map(k => tree.get(k._1))
              .collect { case Some(ptree) => ptree }
              .fold(NgTreeNodePath.empty)((a, b) => a.copy(routes = a.routes ++ b.routes, tree = a.tree ++ b.tree))
            // merge the tree. a segment matching no regex param falls through, like on a node without param keys
            if (namedKeys.isEmpty && matchingRegexKeys.isEmpty) None
            else
              NgTreeNodePath.empty.copy(routes = nroute.routes ++ rroute.routes, tree = nroute.tree ++ rroute.tree).some
          }
          .applyOnWithPredicate(opt => if (opt.isEmpty) hasWildcardKeys else false) { opt =>
            opt.orElse(wildcardEntriesMatching(head)).orElse(wildcardEntry)
          }
        mptree match {
          case None if endsWithSlash && routes.isEmpty              => None
          case None if endsWithSlash && routes.nonEmpty             =>
            // NgMatchedRoutes(routes.toSeq, s"$path/$head", pathParams, noMoreSegments = segments.isEmpty).some
            // head is not part of the matched path, so at least one segment is left after it
            NgMatchedRoutes(routes.toSeq, path, pathParams, noMoreSegments = false).some
          // no sub tree to choose from: what the prefix lookup below would find, without building its cache
          case None if !endsWithSlash && isLeaf && routes.isEmpty   => None
          case None if !endsWithSlash && isLeaf                     =>
            NgMatchedRoutes(routes.toSeq, path, pathParams, noMoreSegments = false).some
          case None if !endsWithSlash                               => {
            // here is one of the worst case scenario where the user wants to use '/api/999' to match calls on '/api/999-foo'
            segmentStartsWithCache.get(
              head,
              _ => {
                var sw       = false
                val mSubTree = tree.keySet.toSeq
                  .sortWith((r1, r2) => r1.length.compareTo(r2.length) > 0)
                  .find {
                    case key if key.contains("*") => RegexPool(key).matches(head)
                    case key                      =>
                      sw = true
                      head.startsWith(key)
                  }
                  .flatMap(key => tree.get(key))
                (mSubTree, sw)
              }
            ) match {
              case (mSubTree, sw) =>
                mSubTree match {
                  case None if routes.isEmpty => None
                  case None                   =>
                    // NgMatchedRoutes(routes.toSeq, s"$path/$head", pathParams, noMoreSegments = false).some
                    NgMatchedRoutes(routes.toSeq, path, pathParams, noMoreSegments = false).some
                  case Some(ptree)            =>
                    ptree
                      .applyOnIf(sw) { pt =>
                        // here returned matched routes can't have more possible segments or you will match anything
                        if (trailingSlashMeansExactSegments) {
                          pt.copy(
                            tree = TrieMap.empty,
                            routes = pt.routes.filterNot(_.frontend.domains.forall { domain =>
                              val pathNoLeadingSlash = domain.path.replaceFirst("/", "")
                              domain.pathEndsWithSlash || pathNoLeadingSlash.startsWith(head)
                            })
                          )
                        } else {
                          pt.copy(tree = TrieMap.empty)
                        }
                      }
                      .find(
                        segments.tail,
                        endsWithSlash,
                        s"$path/$head",
                        pathParams,
                        trailingSlashMeansExactSegments
                      ) match {
                      case None if routes.isEmpty => None
                      // the routes of this node take the request: their matched path stops before head
                      case None                   => NgMatchedRoutes(routes.toSeq, path, pathParams, noMoreSegments = false).some
                      // head only starts with the key of that sub tree: the request never is the exact route path
                      case Some(matched) if sw    => matched.copy(noMoreSegments = false).some
                      case s                      => s
                    }
                }
            }
          }
          case Some(ptree) if ptree.isEmpty && routes.isEmpty       => None
          case Some(ptree) if ptree.isEmpty && routes.nonEmpty      =>
            NgMatchedRoutes(routes.toSeq, path, pathParams, noMoreSegments = false).some
          case Some(ptree) if ptree.isLeaf && ptree.routes.isEmpty  => None
          case Some(ptree) if ptree.isLeaf && ptree.routes.nonEmpty =>
            NgMatchedRoutes(ptree.routes.toSeq, s"$path/$head", pathParams, noMoreSegments = segments.tail.isEmpty).some
          case Some(ptree)                                          =>
            ptree.find(
              segments.tail,
              endsWithSlash,
              s"$path/$head",
              pathParams,
              trailingSlashMeansExactSegments
            ) match {
              case None if routes.isEmpty => None
              // nothing below head: the routes of this node take the request, with their own matched path
              case None                   =>
                NgMatchedRoutes(routes.toSeq, path, pathParams, noMoreSegments = false).some
              case s                      => s
            }
          case other => throw new IllegalStateException(s"unreachable case: $other")
        }
      }
    }
  }
}

object NgTreeRouter_Test {

  case object NgFakeRemoteConnection extends RemoteConnection {
    override def remoteAddress: InetAddress                           = InetAddress.getLocalHost
    override def secure: Boolean                                      = false
    override def clientCertificateChain: Option[Seq[X509Certificate]] = None
  }

  case class NgFakeRequestTarget(path: String) extends RequestTarget {
    private val _uri                                = new URI(path)
    private val _query                              = Map.empty[String, Seq[String]]
    override def uri: URI                           = _uri
    override def uriString: String                  = path
    override def queryMap: Map[String, Seq[String]] = _query
  }

  class NgFakeRequestHeader(domain: String, path: String, _method: String = "GET") extends RequestHeader {

    private val _attrs      = typedmap.TypedMap.empty
    private val _target     = NgFakeRequestTarget(path)
    private val _connection = NgFakeRemoteConnection
    private val _headers    = Headers("Host" -> domain)

    override def method: String  = _method
    override def version: String = "HTTP/1.1"

    override def connection: RemoteConnection = _connection
    override def target: RequestTarget        = _target
    override def attrs: typedmap.TypedMap     = _attrs
    override def headers: Headers             = _headers
  }

  object NgFakeRoute {
    def route(id: String): NgRoute = {
      NgRoute(
        location = EntityLocation.default,
        id = id,
        name = id,
        description = id,
        tags = Seq.empty,
        metadata = Map.empty,
        enabled = true,
        capture = false,
        debugFlow = false,
        exportReporting = false,
        groups = Seq("default"),
        frontend =
          NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(s"test-tree-router-next-gen.oto.tools/api/$id"))),
        backend = NgBackend.empty
          .copy(
            root = s"/id/${id}",
            targets = Seq(NgTarget("localhost", "127.0.0.1", 8081, tls = false, backup = false))
          ),
        backendRef = None,
        plugins = NgPlugins(Seq.empty)
      )
    }
    def routeFromPath(rpath: String): NgRoute = {
      val id     = rpath
      val parts  = rpath.split("/").toSeq.filter(_.trim.nonEmpty)
      val domain = parts.head
      val path   = parts.tail.mkString("/", "/", "")
      NgRoute(
        location = EntityLocation.default,
        id = id,
        name = id,
        description = id,
        tags = Seq.empty,
        metadata = Map.empty,
        enabled = true,
        capture = false,
        debugFlow = false,
        exportReporting = false,
        groups = Seq("default"),
        frontend = NgFrontend.empty.copy(domains = Seq(NgDomainAndPath(rpath)), stripPath = false),
        backend = NgBackend.empty
          .copy(root = s"/", targets = Seq(NgTarget("localhost", "127.0.0.1", 8081, tls = false, backup = false))),
        backendRef = None,
        plugins = NgPlugins(Seq.empty)
      )
    }
  }

  def testFindRoute(env: Env): Unit = {

    val routes      = (0 to 1000000).map(idx => NgFakeRoute.route(s"$idx"))
    val router      = NgTreeRouter.build(routes)
    val test_domain = "test-tree-router-next-gen.oto.tools"
    val counter     = new AtomicLong(0L)
    val sum         = new AtomicLong(0L)

    val attrs = TypedMap.empty

    def clear(): Unit = {
      counter.set(0L)
      sum.set(0L)
    }

    def printStats(iteration: String): Unit = {
      val duration = sum.get().nanos.toMillis
      val avg      = sum.get() / counter.get()
      println(s"$iteration - duration: ${duration} ms, for ${counter.get()} iterations, avg iteration is: ${avg} nanos")
    }

    def findRoute(print: Boolean): Unit = {
      val idx                    = Math.round(Math.random() * 1000000).toString
      val path                   = s"/api/${idx}/foo"
      val request: RequestHeader = new NgFakeRequestHeader(test_domain, path)
      val start_ns               = System.nanoTime()
      val f_route                = router.findRoute(request, attrs)(using env)
      val duration_ns            = System.nanoTime() - start_ns
      counter.incrementAndGet()
      sum.addAndGet(duration_ns)
      if (print) {
        val found = f_route.isDefined && f_route.map(_.route.name).contains(idx)
        println((path, found, duration_ns.toString + " nanos", duration_ns.nanos.toMillis.toString + " ms"))
      }
    }

    for (idx <- 1 to 100) {
      for (_ <- 1 to 100000) {
        findRoute(false)
      }
      printStats(s"warmup-${idx}")
      clear()
    }

    clear()
    for (_ <- 1 to 1000000) {
      findRoute(false)
    }
    printStats("run-no-print")
    clear()

    for (_ <- 1 to 100) {
      findRoute(true)
    }
    printStats("run-print")
    clear()
  }

  def testFindRoutes(): Unit = {

    val routes      = (0 to 1000000).map(idx => NgFakeRoute.route(s"$idx"))
    val router      = NgTreeRouter.build(routes)
    val test_domain = "test-tree-router-next-gen.oto.tools"
    val counter     = new AtomicLong(0L)
    val sum         = new AtomicLong(0L)

    def clear(): Unit = {
      counter.set(0L)
      sum.set(0L)
    }

    def printStats(iteration: String): Unit = {
      val duration = sum.get().nanos.toMillis
      val avg      = sum.get() / counter.get()
      println(s"$iteration - duration: ${duration} ms, for ${counter.get()} iterations, avg iteration is: ${avg} nanos")
    }

    def findRoutes(print: Boolean): Unit = {
      val idx         = Math.round(Math.random() * 1000000).toString
      val path        = s"/api/${idx}/foo"
      val start_ns    = System.nanoTime()
      val f_routes    = router.find(test_domain, path, trailingSlashMeansExactSegments = true)
      val duration_ns = System.nanoTime() - start_ns
      counter.incrementAndGet()
      sum.addAndGet(duration_ns)
      if (print) {
        val found =
          f_routes.isDefined && f_routes.exists(_.routes.size == 1) && f_routes.map(_.routes.head.name).contains(idx)
        println((path, found, duration_ns.toString + " nanos", duration_ns.nanos.toMillis.toString + " ms"))
      }
    }

    for (idx <- 1 to 100) {
      for (_ <- 1 to 100000) {
        findRoutes(false)
      }
      printStats(s"warmup-${idx}")
      clear()
    }

    clear()
    for (_ <- 1 to 1000000) {
      findRoutes(false)
    }
    printStats("run-no-print")
    clear()

    for (_ <- 1 to 100) {
      findRoutes(true)
    }
    printStats("run-print")
    clear()
  }

  def testPathParams(): Unit = {
    val routes = Seq(
      NgFakeRoute.route("contracts/:id/items"),
      NgFakeRoute.route("contracts/:contract/items"),
      NgFakeRoute.route("contracts/:contractid/items/bar")
    )
    val router = NgTreeRouter.build(routes)
    router.json.prettify.debugPrintln
    router
      .find("test-tree-router-next-gen.oto.tools", "/api/contracts/1234/items", trailingSlashMeansExactSegments = true)
      .map { mroute =>
        println(mroute.path)
        println(mroute.pathParams)
      }
    println("-------")
    router
      .find(
        "test-tree-router-next-gen.oto.tools",
        "/api/contracts/1234/items/foo/bar",
        trailingSlashMeansExactSegments = true
      )
      .map { mroute =>
        println(mroute.path)
        println(mroute.pathParams)
      }
  }

  def testRealLifeRouter(): Unit = {
    val routesStr = Json
      .parse(java.nio.file.Files.readString(new java.io.File("../test-resources/paths.json").toPath()))
      .as[Seq[String]]
    val routes    = routesStr.map(path => NgFakeRoute.routeFromPath(path))
    val router    = NgTreeRouter.build(routes)

    val counter = new AtomicLong(0L)
    val sum     = new AtomicLong(0L)

    def clear(): Unit = {
      counter.set(0L)
      sum.set(0L)
    }

    def printStats(iteration: String): Unit = {
      val duration = sum.get().nanos.toMillis
      val avg      = sum.get() / counter.get()
      println(s"$iteration - duration: ${duration} ms, for ${counter.get()} iterations, avg iteration is: ${avg} nanos")
    }

    def run(print: Boolean): Unit = {
      routesStr.foreach { rpath =>
        val parts       = rpath.split("/").toSeq.filter(_.trim.nonEmpty)
        val domain      = parts.head
        val path        = parts.tail.mkString("/", "/", "")
        val start_ns    = System.nanoTime()
        val f_routes    = router.find(domain, path, trailingSlashMeansExactSegments = true)
        val duration_ns = System.nanoTime() - start_ns
        counter.incrementAndGet()
        sum.addAndGet(duration_ns)
        if (print) {
          val found = f_routes.isDefined && f_routes
            .exists(_.routes.size == 1) && f_routes.map(_.routes.head.name).contains(rpath)
          println((path, found, duration_ns.toString + " nanos", duration_ns.nanos.toMillis.toString + " ms"))
        }
      }
    }
    for (idx <- 1 to 100) {
      run(false)
      printStats(s"warmup-${idx}")
      clear()
    }

    run(true)
    printStats(s"run")
    clear()
  }

  def testWildcardDomainsRouter(): Unit = {
    val routes = Seq(NgFakeRoute.routeFromPath("*-wildcard-next-gen.oto.tools/api"))
    val router = NgTreeRouter.build(routes)

    println(router.json.prettify)

    router
      .find("foo-ildcard-next-gen.oto.tools", "/api", trailingSlashMeansExactSegments = true)
      .map(_.routes.map(_.name))
      .debugPrintln
    router
      .find("foo-wildcard-next-gen.oto.tools", "/api", trailingSlashMeansExactSegments = true)
      .map(_.routes.map(_.name))
      .debugPrintln
    router
      .find("foo1-wildcard-next-gen.oto.tools", "/api", trailingSlashMeansExactSegments = true)
      .map(_.routes.map(_.name))
      .debugPrintln
    router
      .find("foo2-wildcard-next-gen.oto.tools", "/api", trailingSlashMeansExactSegments = true)
      .map(_.routes.map(_.name))
      .debugPrintln
    router
      .find("foo-bar-wildcard-next-gen.oto.tools", "/api", trailingSlashMeansExactSegments = true)
      .map(_.routes.map(_.name))
      .debugPrintln
    router
      .find("foo-bar-quix-wildcard-next-gen.oto.tools", "/api", trailingSlashMeansExactSegments = true)
      .map(_.routes.map(_.name))
      .debugPrintln
  }
}
