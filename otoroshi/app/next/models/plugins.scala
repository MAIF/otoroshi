package otoroshi.next.models

import otoroshi.env.Env
import otoroshi.netty.NettyRequestKeys
import otoroshi.next.catalogs.RemoteCatalogJob
import otoroshi.next.extensions.HttpListenerNames
import otoroshi.next.plugins.{OverrideHost, RequestBodyLengthLimiter, ResponseBodyLengthLimiter, WasmJob}
import otoroshi.next.plugins.api.*
import otoroshi.next.proxy.{NgExecutionReport, NgReportPluginSequence, NgReportPluginSequenceItem}
import otoroshi.next.workflow.WorkflowJob
import otoroshi.utils.TypedMap
import otoroshi.utils.http.RequestImplicits.*
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import play.api.mvc.RequestHeader

import scala.concurrent.ExecutionContext
import scala.reflect.ClassTag
import scala.util.{Failure, Success, Try}

case class NgPluginInstanceConfig(raw: JsObject = Json.obj()) extends AnyVal {
  def json: JsValue = raw
}

case class PluginIndex(
    sink: Option[Double] = None,
    preRoute: Option[Double] = None,
    validateAccess: Option[Double] = None,
    transformRequest: Option[Double] = None,
    transformResponse: Option[Double] = None,
    matchRoute: Option[Double] = None,
    handlesTunnel: Option[Double] = None,
    handlesWebsocket: Option[Double] = None,
    handlesWebsocketBackend: Option[Double] = None,
    callBackend: Option[Double] = None
) {
  def json: JsValue = PluginIndex.format.writes(this)
}

object PluginIndex {
  val format = new Format[PluginIndex] {
    override def reads(json: JsValue): JsResult[PluginIndex] = Try {
      PluginIndex(
        sink = json.select("sink").asOpt[Int].map(_.toDouble).orElse(json.select("sink").asOpt[Double]),
        preRoute = json.select("pre_route").asOpt[Int].map(_.toDouble).orElse(json.select("pre_route").asOpt[Double]),
        validateAccess = json
          .select("validate_access")
          .asOpt[Int]
          .map(_.toDouble)
          .orElse(json.select("validate_access").asOpt[Double]),
        transformRequest = json
          .select("transform_request")
          .asOpt[Int]
          .map(_.toDouble)
          .orElse(json.select("transform_request").asOpt[Double]),
        transformResponse = json
          .select("transform_response")
          .asOpt[Int]
          .map(_.toDouble)
          .orElse(json.select("transform_response").asOpt[Double]),
        matchRoute =
          json.select("match_route").asOpt[Int].map(_.toDouble).orElse(json.select("match_route").asOpt[Double]),
        handlesTunnel =
          json.select("handles_tunnel").asOpt[Int].map(_.toDouble).orElse(json.select("handles_tunnel").asOpt[Double]),
        handlesWebsocket = json
          .select("handles_websocket")
          .asOpt[Int]
          .map(_.toDouble)
          .orElse(json.select("handles_websocket").asOpt[Double]),
        handlesWebsocketBackend = json
          .select("handles_websocket_backend")
          .asOpt[Int]
          .map(_.toDouble)
          .orElse(json.select("handles_websocket_backend").asOpt[Double]),
        callBackend =
          json.select("call_backend").asOpt[Int].map(_.toDouble).orElse(json.select("call_backend").asOpt[Double])
      )
    } match {
      case Failure(e) => JsError(e.getMessage())
      case Success(v) => JsSuccess(v)
    }
    override def writes(o: PluginIndex): JsValue             = Json
      .obj()
      .applyOnWithOpt(o.sink)((o, v) => o ++ Json.obj("sink" -> JsNumber(v)))
      .applyOnWithOpt(o.preRoute)((o, v) => o ++ Json.obj("pre_route" -> JsNumber(v)))
      .applyOnWithOpt(o.validateAccess)((o, v) => o ++ Json.obj("validate_access" -> JsNumber(v)))
      .applyOnWithOpt(o.transformRequest)((o, v) => o ++ Json.obj("transform_request" -> JsNumber(v)))
      .applyOnWithOpt(o.transformResponse)((o, v) => o ++ Json.obj("transform_response" -> JsNumber(v)))
      .applyOnWithOpt(o.matchRoute)((o, v) => o ++ Json.obj("match_route" -> JsNumber(v)))
      .applyOnWithOpt(o.handlesTunnel)((o, v) => o ++ Json.obj("handles_tunnel" -> JsNumber(v)))
      .applyOnWithOpt(o.handlesWebsocket)((o, v) => o ++ Json.obj("handles_websocket" -> JsNumber(v)))
      .applyOnWithOpt(o.handlesWebsocketBackend)((o, v) => o ++ Json.obj("handles_websocket_backend" -> JsNumber(v)))
      .applyOnWithOpt(o.callBackend)((o, v) => o ++ Json.obj("call_backend" -> JsNumber(v)))
  }
}

object NgPluginInstance {
  def default = NgPluginInstance(
    plugin = s"cp:${classOf[OverrideHost].getName}",
    pluginIndex = Some(PluginIndex(transformRequest = Some(0)))
  )
  def readFrom(obj: JsValue): NgPluginInstance = {
    NgPluginInstance(
      plugin = obj.select("plugin").asString,
      debug = obj.select("debug").asOpt[Boolean].getOrElse(false),
      enabled = obj.select("enabled").asOpt[Boolean].getOrElse(true),
      include = obj.select("include").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
      exclude = obj.select("exclude").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
      boundListeners = obj.select("bound_listeners").asOpt[Seq[String]].getOrElse(Seq.empty).toSeq,
      config = NgPluginInstanceConfig(obj.select("config").asOpt[JsObject].getOrElse(Json.obj())),
      pluginIndex = obj.select("plugin_index").asOpt(using PluginIndex.format)
    )
  }
}

case class NgPluginInstance(
    plugin: String,
    enabled: Boolean = true,
    debug: Boolean = false,
    include: Seq[String] = Seq.empty,
    exclude: Seq[String] = Seq.empty,
    config: NgPluginInstanceConfig = NgPluginInstanceConfig(),
    pluginIndex: Option[PluginIndex] = None,
    instanceId: Int = -1,
    boundListeners: Seq[String] = Seq.empty
) {
  def json: JsValue = Json
    .obj(
      "enabled"         -> enabled,
      "debug"           -> debug,
      "plugin"          -> plugin,
      "include"         -> include,
      "exclude"         -> exclude,
      "config"          -> config.json,
      "bound_listeners" -> boundListeners
    )
    .applyOnWithOpt(pluginIndex)((o, v) => o ++ Json.obj("plugin_index" -> v.json))
  def matches(request: RequestHeader): Boolean = {
    if (!(include.isEmpty && exclude.isEmpty)) {
      val uri        = request.thePath
      val canpass    = if (include.isEmpty) true else include.exists(p => otoroshi.utils.RegexPool.regex(p).matches(uri))
      val cannotpass =
        if (exclude.isEmpty) false else exclude.exists(p => otoroshi.utils.RegexPool.regex(p).matches(uri))
      canpass && !cannotpass
    } else {
      true
    }
  }
  def getPlugin[A](using ec: ExecutionContext, env: Env, ct: ClassTag[A]): Option[A] = {
    env.scriptManager.getAnyScript[NgNamedPlugin](plugin) match {
      case Right(validator) if ct.runtimeClass.isAssignableFrom(validator.getClass) => validator.asInstanceOf[A].some
      case _                                                                        => None
    }
  }
}

case class NgPlugins(slots: Seq[NgPluginInstance]) extends AnyVal {

  def isEmpty: Boolean = slots.isEmpty

  def nonEmpty: Boolean = slots.nonEmpty

  def add(plugin: NgPluginInstance): NgPlugins = copy(slots = slots :+ plugin)

  def json: JsValue = JsArray(slots.map(_.json))

  def hasPlugin[A](using ct: ClassTag[A]): Boolean = getPluginByClass[A](using ct).isDefined

  def getPluginByClass[A](using ct: ClassTag[A]): Option[NgPluginInstance] = {
    val name = s"cp:${ct.runtimeClass.getName}"
    slots.find(pi => pi.plugin == name).filter(_.enabled)
  }

  def routerPlugins(
      request: RequestHeader
  )(using ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgRouter]] = {
    val pls                             = slots
      .filter(_.enabled)
      .filter(_.matches(request))
      .map(inst => (inst, inst.getPlugin[NgRouter]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndex, plsWithoutIndex) = pls.partition(_.instance.pluginIndex.exists(_.sink.isDefined))
    plsWithIndex.sortWith((a, b) =>
      a.instance.pluginIndex.get.sink.get.compareTo(b.instance.pluginIndex.get.sink.get) < 0
    ) ++ plsWithoutIndex
  }

  def requestSinkPlugins(
      request: RequestHeader
  )(using ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgRequestSink]] = {
    val pls                             = slots
      .filter(_.enabled)
      .filter(_.matches(request))
      .map(inst => (inst, inst.getPlugin[NgRequestSink]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndex, plsWithoutIndex) = pls.partition(_.instance.pluginIndex.exists(_.sink.isDefined))
    plsWithIndex.sortWith((a, b) =>
      a.instance.pluginIndex.get.sink.get.compareTo(b.instance.pluginIndex.get.sink.get) < 0
    ) ++ plsWithoutIndex
  }

  def routeMatcherPlugins(
      request: RequestHeader
  )(using ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgRouteMatcher]] = {
    val pls                             = slots
      .filter(_.enabled)
      .filter(_.matches(request))
      .map(inst => (inst, inst.getPlugin[NgRouteMatcher]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndex, plsWithoutIndex) = pls.partition(_.instance.pluginIndex.exists(_.matchRoute.isDefined))
    plsWithIndex.sortWith((a, b) =>
      a.instance.pluginIndex.get.matchRoute.get.compareTo(b.instance.pluginIndex.get.matchRoute.get) < 0
    ) ++ plsWithoutIndex
  }

  def transformerPlugins(
      request: RequestHeader
  )(using ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgRequestTransformer]] = {
    val pls                                = slots
      .filter(_.enabled)
      .filter(_.matches(request))
      .map(inst => (inst, inst.getPlugin[NgRequestTransformer]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndexAll, plsWithoutIndex) =
      pls.partition(_.instance.pluginIndex.exists(p => p.transformRequest.isDefined || p.transformResponse.isDefined))
    val plsReq                             = plsWithIndexAll
      .filter(v => v.instance.pluginIndex.exists(_.transformRequest.isDefined) && v.plugin.transformsRequest)
      .sortWith((a, b) =>
        a.instance.pluginIndex.get.transformRequest.get.compareTo(b.instance.pluginIndex.get.transformRequest.get) < 0
      )
    val plsResp                            = plsWithIndexAll
      .filter(v => v.instance.pluginIndex.exists(_.transformResponse.isDefined) && v.plugin.transformsResponse)
      .sortWith((a, b) =>
        a.instance.pluginIndex.get.transformResponse.get.compareTo(b.instance.pluginIndex.get.transformResponse.get) < 0
      )
    val plsErr                             = plsWithIndexAll
      .filter(v => v.instance.pluginIndex.exists(_.transformResponse.isDefined) && v.plugin.transformsError)
      .sortWith((a, b) =>
        a.instance.pluginIndex.get.transformResponse.get.compareTo(b.instance.pluginIndex.get.transformResponse.get) < 0
      )
    plsReq ++ plsResp ++ plsErr ++ plsWithoutIndex
  }

  def transformerPluginsThatTransformsError(
      request: RequestHeader
  )(using ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgRequestTransformer]] = {
    transformerPlugins(request).filter(_.plugin.transformsError)
  }

  def incomingRequestValidatorPlugins(
      request: RequestHeader
  )(using ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgIncomingRequestValidator]] = {
    val pls                             = slots
      .filter(_.enabled)
      .filter(_.matches(request))
      .map(inst => (inst, inst.getPlugin[NgIncomingRequestValidator]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndex, plsWithoutIndex) = pls.partition(_.instance.pluginIndex.exists(_.validateAccess.isDefined))
    plsWithIndex.sortWith((a, b) =>
      a.instance.pluginIndex.get.validateAccess.get.compareTo(b.instance.pluginIndex.get.validateAccess.get) < 0
    ) ++ plsWithoutIndex
  }

  // def allPlugins()(implicit ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgNamedPlugin]] = {
  //   slots
  //     .map(inst => (inst, inst.getPlugin[NgNamedPlugin]))
  //     .collect { case (inst, Some(plugin)) =>
  //       NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
  //     }
  // }
  // def transformerPluginsWithCallbacks(
  //     request: RequestHeader
  // )(implicit ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgRequestTransformer]] = {
  //   transformerPlugins(request).filter(_.plugin.usesCallbacks)
  // }
  // def transformerPluginsThatTransformsRequest(
  //     request: RequestHeader
  // )(implicit ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgRequestTransformer]] = {
  //   transformerPlugins(request).filter(_.plugin.transformsRequest)
  // }
  // def transformerPluginsThatTransformsResponse(
  //     request: RequestHeader
  // )(implicit ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgRequestTransformer]] = {
  //   transformerPlugins(request).filter(_.plugin.transformsResponse)
  // }
  // def preRoutePlugins(
  //     request: RequestHeader
  // )(implicit ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgPreRouting]] = {
  //   slots
  //     .filter(_.enabled)
  //     .filter(_.matches(request))
  //     .map(inst => (inst, inst.getPlugin[NgPreRouting]))
  //     .collect { case (inst, Some(plugin)) =>
  //       NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
  //     }
  // }
  // def accessValidatorPlugins(
  //     request: RequestHeader
  // )(implicit ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgAccessValidator]] = {
  //   slots
  //     .filter(_.enabled)
  //     .filter(_.matches(request))
  //     .map(inst => (inst, inst.getPlugin[NgAccessValidator]))
  //     .collect { case (inst, Some(plugin)) =>
  //       NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
  //     }
  // }
  // def tunnelHandlerPlugins(
  //     request: RequestHeader
  // )(implicit ec: ExecutionContext, env: Env): Seq[NgPluginWrapper[NgTunnelHandler]] = {
  //   slots
  //     .filter(_.enabled)
  //     .filter(_.matches(request))
  //     .map(inst => (inst, inst.getPlugin[NgTunnelHandler]))
  //     .collect { case (inst, Some(plugin)) =>
  //       NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
  //     }
  // }
}

object NgPlugins {
  def default: NgPlugins = NgPlugins(Seq(NgPluginInstance.default))
  def empty: NgPlugins   = NgPlugins(Seq.empty)
  def readFrom(lookup: JsLookupResult): NgPlugins = {
    lookup.asOpt[JsArray] match {
      case None      => NgPlugins(Seq.empty)
      case Some(arr) =>
        NgPlugins(
          slots = arr.asOpt[Seq[JsValue]].map(_.map(NgPluginInstance.readFrom)).getOrElse(Seq.empty).toSeq
        )
    }
  }
}

case class NgContextualPlugins(
    route: NgRoute,
    plugins: NgPlugins,
    global_plugins: NgPlugins,
    request: RequestHeader,
    nextPluginsMerge: Boolean,
    attrs: TypedMap,
    _env: Env,
    _ec: ExecutionContext,
    // empty for the chain of a route, which (route, plugin, index) identifies on its own. Set when
    // the engine composes a chain per call from the plan and the plugins of an apikey, so that the
    // config caches of two callers landing on the same slot of the same route stay apart.
    cacheDiscriminator: String = ""
) {

  implicit val env: Env             = _env
  implicit val ec: ExecutionContext = _ec

  lazy val currentListener = request.attrs.get(NettyRequestKeys.ListenerIdKey).getOrElse(HttpListenerNames.Standard)

  lazy val (enabledPlugins, disabledPlugins) = (global_plugins.slots ++ plugins.slots)
    .map(inst => (inst, inst.getPlugin[NgPresetPlugin]))
    .flatMap {
      case (slot, Some(preset)) if slot.enabled =>
        preset.expand(
          NgPresetPluginContext(
            request = request,
            config = slot.config.raw,
            attrs = attrs,
            route = route
          )
        )
      case (slot, _)                            => Seq(slot)
    }
    .zipWithIndex
    .map { case (plugin, idx) => plugin.copy(instanceId = idx) }
    .partition(_.enabled)

  lazy val whitelistedPlugins = enabledPlugins
    .applyOnIf(env.blacklistedPlugins.nonEmpty) { eps =>
      eps.filterNot(p => env.blacklistedPlugins.contains(p.plugin))
    }

  lazy val currentListenerPLugin = whitelistedPlugins.filter {
    case plugin if plugin.boundListeners.isEmpty => true
    case plugin                                  => plugin.boundListeners.contains(currentListener)
  }

  lazy val (allPlugins, filteredPlugins) = currentListenerPLugin
    .filterNot(_.plugin.endsWith(classOf[WasmJob].getName))
    .filterNot(_.plugin.endsWith(classOf[WorkflowJob].getName))
    .filterNot(_.plugin.endsWith(classOf[RemoteCatalogJob].getName))
    .partition(_.matches(request))

  lazy val requestSinkPlugins = {
    val pls                             = allPlugins
      .map(inst => (inst, inst.getPlugin[NgRequestSink]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndex, plsWithoutIndex) = pls.partition(_.instance.pluginIndex.exists(_.sink.isDefined))
    plsWithIndex.sortWith((a, b) =>
      a.instance.pluginIndex.get.sink.get.compareTo(b.instance.pluginIndex.get.sink.get) < 0
    ) ++ plsWithoutIndex
  }

  lazy val transformerPlugins = {
    val pls                                = allPlugins
      .map(inst => (inst, inst.getPlugin[NgRequestTransformer]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndexAll, plsWithoutIndex) =
      pls.partition(_.instance.pluginIndex.exists(p => p.transformRequest.isDefined || p.transformResponse.isDefined))
    val plsReq                             = plsWithIndexAll
      .filter(v => v.instance.pluginIndex.exists(_.transformRequest.isDefined) && v.plugin.transformsRequest)
      .sortWith((a, b) =>
        a.instance.pluginIndex.get.transformRequest.get.compareTo(b.instance.pluginIndex.get.transformRequest.get) < 0
      )
    val plsResp                            = plsWithIndexAll
      .filter(v => v.instance.pluginIndex.exists(_.transformResponse.isDefined) && v.plugin.transformsResponse)
      .sortWith((a, b) =>
        a.instance.pluginIndex.get.transformResponse.get.compareTo(b.instance.pluginIndex.get.transformResponse.get) < 0
      )
    val plsErr                             = plsWithIndexAll
      .filter(v => v.instance.pluginIndex.exists(_.transformResponse.isDefined) && v.plugin.transformsError)
      .sortWith((a, b) =>
        a.instance.pluginIndex.get.transformResponse.get.compareTo(b.instance.pluginIndex.get.transformResponse.get) < 0
      )
    val ordered                            = (plsReq ++ plsResp ++ plsErr).distinct ++ plsWithoutIndex
    val (limiters, others)                 = ordered.partition(isGlobalBodyLimiter)
    if (limiters.isEmpty) ordered else limiters ++ others
  }

  // the body size limits of the danger zone: they run before the plugins of the route, that can read a whole body in
  // memory. The ones with an index stay where it puts them
  private def isGlobalBodyLimiter(wrapper: NgPluginWrapper.NgSimplePluginWrapper[NgRequestTransformer]): Boolean =
    wrapper.plugin match {
      case _: RequestBodyLengthLimiter | _: ResponseBodyLengthLimiter =>
        val instance = wrapper.instance
        !instance.pluginIndex.exists(i => i.transformRequest.isDefined || i.transformResponse.isDefined) &&
        global_plugins.slots.exists(slot => slot.copy(instanceId = instance.instanceId) == instance)
      case _                                                          => false
    }

  lazy val (transformerPluginsWithCallbacks, tpwoCallbacks)    = transformerPlugins.partition(_.plugin.usesCallbacks)
  lazy val (transformerPluginsThatTransformsRequest, tpwoRequest) = {
    val (plugs, b) = transformerPlugins.partition(_.plugin.transformsRequest)

    if (nextPluginsMerge && plugs.size > 1) {
      val new_plugins = plugs
        .foldLeft((true, Seq.empty[NgPluginWrapper[NgRequestTransformer]])) {
          case ((latestAsync, coll), plug) => {
            if (plug.plugin.isTransformRequestAsync) {
              (true, coll :+ plug)
            } else {
              if (!latestAsync) {
                coll.last match {
                  case wrap @ NgPluginWrapper.NgSimplePluginWrapper(_, _)               =>
                    (false, coll.init :+ NgPluginWrapper.NgMergedRequestTransformerPluginWrapper(Seq(wrap, plug)))
                  case NgPluginWrapper.NgMergedRequestTransformerPluginWrapper(plugins) =>
                    (false, coll.init :+ NgPluginWrapper.NgMergedRequestTransformerPluginWrapper(plugins :+ plug))
                  case _                                                                => (true, coll :+ plug)
                }
              } else {
                (false, coll :+ plug)
              }
            }
          }
        }
        ._2
      (new_plugins, b)
    } else {
      (plugs, b)
    }
  }
  lazy val (transformerPluginsThatTransformsResponse, tpwoResponse) = {
    val (plugs, b) = transformerPlugins.partition(_.plugin.transformsResponse)
    if (nextPluginsMerge && plugs.size > 1) {
      val new_plugins = plugs
        .foldLeft((true, Seq.empty[NgPluginWrapper[NgRequestTransformer]])) {
          case ((latestAsync, coll), plug) => {
            if (plug.plugin.isTransformResponseAsync) {
              (true, coll :+ plug)
            } else {
              if (!latestAsync) {
                coll.last match {
                  case wrap @ NgPluginWrapper.NgSimplePluginWrapper(_, _)                =>
                    (false, coll.init :+ NgPluginWrapper.NgMergedResponseTransformerPluginWrapper(Seq(wrap, plug)))
                  case NgPluginWrapper.NgMergedResponseTransformerPluginWrapper(plugins) =>
                    (false, coll.init :+ NgPluginWrapper.NgMergedResponseTransformerPluginWrapper(plugins :+ plug))
                  case _                                                                 => (true, coll :+ plug)
                }
              } else {
                (false, coll :+ plug)
              }
            }
          }
        }
        ._2
      (new_plugins, b)
    } else {
      (plugs, b)
    }
  }
  lazy val (transformerPluginsThatTransformsError, tpwoErrors) = transformerPlugins.partition(_.plugin.transformsError)

  lazy val preRoutePlugins = {
    val plugs = {
      val pls                             = allPlugins
        .map(inst => (inst, inst.getPlugin[NgPreRouting]))
        .collect { case (inst, Some(plugin)) =>
          NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
        }
      val (plsWithIndex, plsWithoutIndex) = pls.partition(_.instance.pluginIndex.exists(_.preRoute.isDefined))
      plsWithIndex.sortWith((a, b) =>
        a.instance.pluginIndex.get.preRoute.get.compareTo(b.instance.pluginIndex.get.preRoute.get) < 0
      ) ++ plsWithoutIndex
    }
    if (nextPluginsMerge && plugs.size > 1) {
      val new_plugins = plugs
        .foldLeft((true, Seq.empty[NgPluginWrapper[NgPreRouting]])) {
          case ((latestAsync, coll), plug) => {
            if (plug.plugin.isPreRouteAsync) {
              (true, coll :+ plug)
            } else {
              if (!latestAsync) {
                coll.last match {
                  case wrap @ NgPluginWrapper.NgSimplePluginWrapper(_, _)       =>
                    (false, coll.init :+ NgPluginWrapper.NgMergedPreRoutingPluginWrapper(Seq(wrap, plug)))
                  case NgPluginWrapper.NgMergedPreRoutingPluginWrapper(plugins) =>
                    (false, coll.init :+ NgPluginWrapper.NgMergedPreRoutingPluginWrapper(plugins :+ plug))
                  // case _                                                        => (true, coll :+ plug)
                }
              } else {
                (false, coll :+ plug)
              }
            }
          }
        }
        ._2
      new_plugins
    } else {
      plugs
    }
  }

  lazy val accessValidatorPlugins = {
    val plugs = {
      val pls                             = allPlugins
        .map(inst => (inst, inst.getPlugin[NgAccessValidator]))
        .collect { case (inst, Some(plugin)) =>
          NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
        }
      val (plsWithIndex, plsWithoutIndex) = pls.partition(_.instance.pluginIndex.exists(_.validateAccess.isDefined))
      plsWithIndex.sortWith((a, b) =>
        a.instance.pluginIndex.get.validateAccess.get.compareTo(b.instance.pluginIndex.get.validateAccess.get) < 0
      ) ++ plsWithoutIndex
    }
    if (nextPluginsMerge && plugs.size > 1) {
      val new_plugins = plugs
        .foldLeft((true, Seq.empty[NgPluginWrapper[NgAccessValidator]])) {
          case ((latestAsync, coll), plug) => {
            if (plug.plugin.isAccessAsync) {
              (true, coll :+ plug)
            } else {
              if (!latestAsync) {
                coll.last match {
                  case wrap @ NgPluginWrapper.NgSimplePluginWrapper(_, _)            =>
                    (false, coll.init :+ NgPluginWrapper.NgMergedAccessValidatorPluginWrapper(Seq(wrap, plug)))
                  case NgPluginWrapper.NgMergedAccessValidatorPluginWrapper(plugins) =>
                    (false, coll.init :+ NgPluginWrapper.NgMergedAccessValidatorPluginWrapper(plugins :+ plug))
                  // case _                                                             => (true, coll :+ plug)
                }
              } else {
                (false, coll :+ plug)
              }
            }
          }
        }
        ._2
      new_plugins
    } else {
      plugs
    }
  }

  lazy val routeMatcherPlugins = {
    val pls                             = allPlugins
      .map(inst => (inst, inst.getPlugin[NgRouteMatcher]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndex, plsWithoutIndex) = pls.partition(_.instance.pluginIndex.exists(_.matchRoute.isDefined))
    plsWithIndex.sortWith((a, b) =>
      a.instance.pluginIndex.get.matchRoute.get.compareTo(b.instance.pluginIndex.get.matchRoute.get) < 0
    ) ++ plsWithoutIndex
  }

  lazy val tunnelHandlerPlugins = {
    val pls                             = allPlugins
      .map(inst => (inst, inst.getPlugin[NgTunnelHandler]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndex, plsWithoutIndex) = pls.partition(_.instance.pluginIndex.exists(_.handlesTunnel.isDefined))
    plsWithIndex.sortWith((a, b) =>
      a.instance.pluginIndex.get.handlesTunnel.get.compareTo(b.instance.pluginIndex.get.handlesTunnel.get) < 0
    ) ++ plsWithoutIndex
  }

  lazy val websocketPlugins = {
    val pls                             = allPlugins
      .map(inst => (inst, inst.getPlugin[NgWebsocketPlugin]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndex, plsWithoutIndex) = pls.partition(_.instance.pluginIndex.exists(_.handlesWebsocket.isDefined))
    plsWithIndex.sortWith((a, b) =>
      a.instance.pluginIndex.get.handlesWebsocket.get.compareTo(b.instance.pluginIndex.get.handlesWebsocket.get) < 0
    ) ++ plsWithoutIndex
  }

  lazy val websocketBackendPlugins = {
    val pls                             = allPlugins
      .map(inst => (inst, inst.getPlugin[NgWebsocketBackendPlugin]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndex, plsWithoutIndex) =
      pls.partition(_.instance.pluginIndex.exists(_.handlesWebsocketBackend.isDefined))
    plsWithIndex.sortWith((a, b) =>
      a.instance.pluginIndex.get.handlesWebsocketBackend.get
        .compareTo(b.instance.pluginIndex.get.handlesWebsocketBackend.get) < 0
    ) ++ plsWithoutIndex
  }

  lazy val hasWebsocketPlugins        = websocketPlugins.nonEmpty
  lazy val hasNoWebsocketPlugins      = websocketPlugins.isEmpty
  lazy val hasWebsocketBackendPlugins = websocketBackendPlugins.nonEmpty
  lazy val hasTunnelHandlerPlugin     = tunnelHandlerPlugins.nonEmpty
  lazy val tunnelHandlerPlugin        = tunnelHandlerPlugins.head
  lazy val tunnelHandlerPluginOption  = tunnelHandlerPlugins.headOption

  lazy val backendCallPlugins = {
    val pls                             = allPlugins
      .map(inst => (inst, inst.getPlugin[NgBackendCall]))
      .collect { case (inst, Some(plugin)) =>
        NgPluginWrapper.NgSimplePluginWrapper(inst, plugin)
      }
    val (plsWithIndex, plsWithoutIndex) = pls.partition(_.instance.pluginIndex.exists(_.callBackend.isDefined))
    plsWithIndex.sortWith((a, b) =>
      a.instance.pluginIndex.get.callBackend.get.compareTo(b.instance.pluginIndex.get.callBackend.get) < 0
    ) ++ plsWithoutIndex
  }

  lazy val hasBackendCallPlugin    = backendCallPlugins.nonEmpty
  lazy val backendCallPlugin       = backendCallPlugins.head
  lazy val backendCallPluginOption = backendCallPlugins.headOption
}

object NgContextualPlugins {
  def empty(request: RequestHeader)(using env: Env, ec: ExecutionContext): NgContextualPlugins = {
    NgContextualPlugins(
      plugins = NgPlugins.empty,
      global_plugins = NgPlugins.empty,
      request = request,
      nextPluginsMerge = true,
      attrs = TypedMap.empty,
      route = NgRoute.empty,
      _env = env,
      _ec = ec
    )
  }
}
