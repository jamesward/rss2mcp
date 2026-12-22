package rss2mcp

import com.jamesward.zio_http_guard.guard.{Guard, NewKeyPerClient}
import com.jamesward.ziohttp.mcp.*
import zio.*
import zio.http.*
import zio.json.*
import zio.json.ast.Json
import zio.test.*

import Fixtures.*

object GuardSpec extends ZIOSpecDefault:

  private given CanEqual[Status, Status] = CanEqual.derived

  private def feed(n: Int): FeedUrl = FeedUrl.parse(s"https://example.com/$n.xml").toOption.get

  private val ProtocolVersion = "2026-07-28"

  /** The MCP routes over in-memory feeds 1 to 9, behind a guard whose feed budget is `budget`. */
  private def routes(budget: Int) =
    for
      feeds  <- FakeFeeds.make((1 to 9).map(n => feed(n) -> Chunk(item("a", 1))).toMap)
      store  <- InMemoryWebhookStore.layer.build.map(_.get)
      env     = ZLayer.succeed[Feeds](feeds) ++ ZLayer.succeed(store)
      server <- Rss2Mcp.server(100.millis).provideSomeLayer[Scope](env)
      guard  <- Rss2McpGuard.make(feeds.wouldFetch, NewKeyPerClient.Settings(budget, 10.minutes))
      state  <- McpServer.State.default.build
    yield Rss2Mcp.routes(server).provideEnvironment(ZEnvironment[Feeds, McpWebhookStore, Guard](feeds, store, guard) ++ state)

  private def install(budget: Int) =
    routes(budget).flatMap(Server.install(_))

  /** A JSON-RPC request in the stateless 2026 protocol, from the client at `ip`. */
  private def rpc(ip: String, method: String, name: Option[String], params: (String, Json)*): Request =
    val meta = Json.Obj(
      "io.modelcontextprotocol/protocolVersion" -> Json.Str(ProtocolVersion),
      "io.modelcontextprotocol/clientCapabilities" -> Json.Obj("extensions" -> Json.Obj()),
    )
    val body = Json.Obj("jsonrpc" -> Json.Str("2.0"), "id" -> Json.Num(1), "method" -> Json.Str(method),
      "params" -> Json.Obj(Chunk.fromIterable(params) ++ name.map("name" -> Json.Str(_)) :+ ("_meta" -> meta)))
    val request = Request.post(URL.root, Body.fromString(body.toJson))
      .addHeader(Header.ContentType(MediaType.application.json))
      .addHeader("accept", "application/json, text/event-stream")
      .addHeader("mcp-protocol-version", ProtocolVersion)
      .addHeader("mcp-method", method)
      .addHeader("X-Forwarded-For", ip)
    name.fold(request)(request.addHeader("mcp-name", _))

  private def arguments(url: FeedUrl, more: (String, Json)*): (String, Json) =
    "arguments" -> Json.Obj(Chunk("feedUrl" -> Json.Str(url.value)) ++ Chunk.fromIterable(more))

  private def getItem(ip: String, url: FeedUrl): Request =
    rpc(ip, "tools/call", Some(Rss2Mcp.GetItemName), arguments(url, "itemId" -> Json.Str("a")))

  private def event(ip: String, method: McpMethodName, url: FeedUrl): Request =
    rpc(ip, method.value, Some(ItemEvents.Name), arguments(url))

  private def toolsList(ip: String): Request = rpc(ip, "tools/list", None)

  private def get(ip: String, path: String, headers: (String, String)*): Request =
    headers.foldLeft(Request.get(URL(Path.decode(path))).addHeader("X-Forwarded-For", ip))((r, h) => r.addHeader(h._1, h._2))

  private def send(port: Int, request: Request): ZIO[Client, Throwable, (Status, Headers, String)] =
    val url = URL.decode(s"http://localhost:$port${request.url.path.encode}").toOption.get
    ZClient.batched(request.copy(url = url)).flatMap(r => r.body.asString.map((r.status, r.headers, _)))

  /** Whether the MCP server answered: a JSON-RPC result, not the guard. */
  private def answered(response: (Status, Headers, String)): Boolean =
    response._1 == Status.Ok && response._3.fromJson[Json.Obj].toOption.exists(_.get("result").isDefined)

  def spec = suite("guard")(
    test("past its feed budget a client gets 429 for an uncached feed, by tool or event; its other requests and other clients pass"):
      ZIO.scoped:
        for
          port      <- install(budget = 2)
          first     <- send(port, getItem("203.0.113.1", feed(1)))
          second    <- send(port, event("203.0.113.1", McpEvents.PollMethod, feed(2)))
          overTool  <- send(port, getItem("203.0.113.1", feed(3)))
          overPoll  <- send(port, event("203.0.113.1", McpEvents.PollMethod, feed(3)))
          overSub   <- send(port, event("203.0.113.1", McpEvents.SubscribeMethod, feed(3)))
          overPush  <- send(port, event("203.0.113.1", McpEvents.StreamMethod, feed(3)))
          cached    <- send(port, getItem("203.0.113.1", feed(1)))
          cachedEv  <- send(port, event("203.0.113.1", McpEvents.PollMethod, feed(2)))
          listed    <- send(port, toolsList("203.0.113.1"))
          health    <- send(port, get("203.0.113.1", "/health"))
          other     <- send(port, getItem("198.51.100.7", feed(3)))
        yield assertTrue(
          answered(first),
          answered(second),
          Chunk(overTool, overPoll, overSub, overPush).forall(_._1 == Status.TooManyRequests),
          overTool._2.get(Header.RetryAfter).isDefined,
          answered(cached),
          answered(cachedEv),
          answered(listed),
          health._1 == Status.Ok,
          answered(other),
        )
    ,
    test("a probe path is a 404 and flags the client, whose later requests are blocked"):
      ZIO.scoped:
        for
          port    <- install(budget = 60)
          before  <- send(port, toolsList("203.0.113.2"))
          probe   <- send(port, get("203.0.113.2", "/.env"))
          php     <- send(port, get("203.0.113.2", "/wp-login.php"))
          after   <- send(port, toolsList("203.0.113.2"))
          other   <- send(port, toolsList("198.51.100.8"))
        yield assertTrue(answered(before), probe._1 == Status.NotFound, php._1 == Status.NotFound, !answered(after),
          answered(other))
    ,
    test("MCP OAuth discovery under the endpoint doesn't flag the client"):
      ZIO.scoped:
        for
          port  <- install(budget = 60)
          _     <- send(port, get("203.0.113.3", "/mcp/.well-known/oauth-protected-resource"))
          _     <- send(port, get("203.0.113.3", "/.well-known/oauth-protected-resource/mcp"))
          _     <- send(port, get("203.0.113.3", "/.well-known/oauth-authorization-server"))
          after <- send(port, toolsList("203.0.113.3"))
        yield assertTrue(answered(after))
    ,
    test("GET /health always passes: from a flagged client, and with client hints that contradict its User-Agent"):
      ZIO.scoped:
        for
          port     <- install(budget = 60)
          _        <- send(port, get("203.0.113.4", "/.env"))
          flagged  <- send(port, get("203.0.113.4", "/health"))
          blocked  <- send(port, toolsList("203.0.113.4"))
          lying     = Seq("User-Agent" -> "Mozilla/5.0 Chrome/131.0.0.0 Safari/537.36",
                        "Sec-CH-UA" -> "\"Chromium\";v=\"120\"")
          hinted   <- send(port, get("203.0.113.5", "/health", lying*))
          after    <- send(port, toolsList("203.0.113.5"))
          // The same hints on another route flag the client.
          elsewhere <- send(port, toolsList("203.0.113.9").addHeaders(Headers(lying.map(Header.Custom(_, _))*)))
        yield
          def report(r: (Status, Headers, String)) =
            r._1 == Status.Ok && r._3.fromJson[Json.Obj].toOption.exists(_.get("status").contains(Json.Str("ok")))
          assertTrue(report(flagged), !answered(blocked), report(hinted), answered(after), !answered(elsewhere))
    ,
    test("the request-served line carries request_id and the guard's annotations; a blocked line carries request_id"):
      ZIO.scoped:
        for
          routes  <- routes(budget = 60)
          _       <- routes.runZIO(toolsList("203.0.113.6").addHeader("X-Request-ID", "served-1"))
          _       <- routes.runZIO(get("203.0.113.6", "/.env").addHeader("X-Request-ID", "blocked-1"))
          entries <- ZTestLogger.logOutput
        yield
          val served  = entries.find(_.message() == "Http request served").map(_.annotations)
          val blocked = entries.find(_.message().startsWith("guard_blocked")).map(_.annotations)
          assertTrue(
            served.flatMap(_.get("request_id")).contains("served-1"),
            served.flatMap(_.get("client_ip")).contains("203.0.113.6"),
            served.flatMap(_.get("guard_tier")).contains("Regular"),
            blocked.flatMap(_.get("request_id")).contains("blocked-1"),
            blocked.flatMap(_.get("guard_reason")).contains("probe"),
          )
    ,
  ).provide(Server.defaultWithPort(0), Client.default) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
