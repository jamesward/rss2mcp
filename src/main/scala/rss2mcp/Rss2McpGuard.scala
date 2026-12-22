package rss2mcp

import com.jamesward.zio_http_guard.guard.*
import com.jamesward.ziohttp.mcp.McpEvents
import zio.*
import zio.http.*
import zio.json.*
import zio.json.ast.Json
import zio.schema.*
import zio.schema.codec.JsonCodec

/**
 * rss2mcp's configuration of zio-http-guard, applied outermost to every route.
 *
 * - `new-key` limits each client (by IP) to `GUARD_FEED_NEW_KEYS_PER_CLIENT` (default 60) reads of
 *   a feed that isn't cached per `GUARD_FEED_NEW_KEYS_WINDOW` (default 10m), and answers the rest
 *   with `429` without blocking its other requests. Such a read is an outbound fetch and parse of
 *   up to 5 MiB from a host the caller names. The MCP requests that read a feed are a `tools/call`
 *   of `get_item` and `events/subscribe`, `events/poll` and `events/stream` of
 *   `feed.item.published`, each judged by its `feedUrl` argument ([[feedRead]]). A cached feed, or
 *   one backing off after failures, isn't fetched, so it doesn't count. The checks a subscription
 *   runs after its request (webhook deliveries, push streams) aren't requests, so the guard doesn't
 *   see them: they share the feed cache, one fetch a minute per feed.
 * - `probe` answers scanner paths (`.env`, `.php`, `wp-admin`, …; `Probe.suspectPath`) with a `404`
 *   and flags the client for `GUARD_FLAG_FOR`.
 * - `client-hints` blocks requests whose Chrome client hints contradict their User-Agent.
 *
 * `GET /health` is heroku-ops's probe: no detector judges it and it always passes, even from a
 * flagged client. Thresholds, actions and the mode are `GUARD_*` config vars (zio-http-guard's README).
 */
object Rss2McpGuard:

  private given CanEqual[Method, Method] = CanEqual.derived

  val feedSettings: NewKeyPerClient.Settings = NewKeyPerClient.Settings(perClient = 60, window = 10.minutes)

  /** The JSON-RPC requests that read a feed: their method and the tool or event name. */
  private val feedReads: Set[(String, String)] = Set(
    "tools/call"                    -> Rss2Mcp.GetItemName,
    McpEvents.SubscribeMethod.value -> ItemEvents.Name,
    McpEvents.PollMethod.value      -> ItemEvents.Name,
    McpEvents.StreamMethod.value    -> ItemEvents.Name,
  )

  /** What the guard reads of a JSON-RPC request; the MCP server ignores the rest too. */
  private final case class Call(method: String, params: Call.Params) derives Schema

  private object Call:
    final case class Params(name: String, arguments: Arguments) derives Schema
    final case class Arguments(feedUrl: FeedUrl) derives Schema
    given JsonDecoder[Call] = JsonCodec.jsonDecoder(summon[Schema[Call]])

  def isHealth(request: Request): Boolean = request.path.segments.toList == List("health")

  /** The MCP endpoint is `POST /` (`McpServer.mountedAt("/")`). */
  private def isMcp(request: Request): Boolean = request.method == Method.POST && request.path.segments.isEmpty

  /**
   * The feed an MCP request would read, if any. The guard sees the request before the MCP server
   * does; zio-http aggregates request bodies (at most 100 KiB, the server's default), so reading it
   * here doesn't consume it. The body is parsed as the MCP server parses it (a JSON object, then
   * the fields), so a duplicate key or an extra field reads the same for both.
   */
  def feedRead(request: Request): UIO[Option[FeedUrl]] =
    if !isMcp(request) || !request.body.isComplete then ZIO.none
    else
      request.body.asString.option.map: body =>
        for
          message <- body.flatMap(_.fromJson[Json.Obj].toOption)
          call    <- message.as[Call].toOption
          if feedReads.contains(call.method -> call.params.name)
        yield call.params.arguments.feedUrl

  // MCP clients' OAuth discovery tries `.well-known` under the endpoint too
  // (`/mcp/.well-known/oauth-protected-resource`), which `Probe.suspectPath` allows only as the
  // first segment: judge the path without its `.well-known` segments, so an MCP client isn't flagged.
  private def isProbe(path: Path): Boolean =
    Probe.suspectPath(path.segments.filterNot(_ == ".well-known").foldLeft(Path.root)(_ / _))

  private def skipHealth(detector: Detector): Detector =
    detector.copy(check = (request, client) => if isHealth(request) then ZIO.none else detector.check(request, client))

  /** @param wouldFetch whether reading a feed now would fetch it ([[Feeds.wouldFetch]]). */
  def make(wouldFetch: FeedUrl => UIO[Boolean], feeds: NewKeyPerClient.Settings = feedSettings)
    : ZIO[Scope, Config.Error, Guard] =
    for
      config   <- ZIO.config(GuardConfig.config())
      settings <- ZIO.config(NewKeyPerClient.settings("GUARD_FEED", feeds))
      // The key is the request: which feed it reads takes reading its body, an effect, as `isCostly` may be.
      perFeed  <- NewKeyPerClient.make[Request](settings, request => Option.when(isMcp(request))(request),
                    request => feedRead(request).flatMap(_.fold(ZIO.succeed(false))(wouldFetch)))
      guard    <- Guard.make(
                    config,
                    Chunk(Probe.path(isProbe), perFeed, ClientHints.detector).map(skipHealth),
                    actionFor = (_, request) => Option.when(isHealth(request))(Action.Pass),
                  )
    yield guard

  val layer: ZLayer[Feeds, Config.Error, Guard] =
    ZLayer.scoped(ZIO.serviceWithZIO[Feeds](feeds => make(feeds.wouldFetch)))
