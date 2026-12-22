# rss2mcp

An MCP server, built on [zio-http-mcp](https://github.com/jamesward/zio-http-mcp), that serves new RSS and Atom feed items as MCP Events (`feed.item.published`, SEP-3415) plus a `get_item` tool. [README.md](README.md) describes the event type, the cursor and the security limits.

## Skills

- Follow the `zen-of-projects` Skill. This file records only project facts and exceptions.
- For Scala 3 and ZIO code (writing or reviewing it), follow `zen-of-scala`.
- For design, domain modeling, effects and testing strategy, follow `zen-of-james`.

Extract them with `./sbta extractSkillsJars` into the gitignored `.kiro/skills/`, and read the relevant ones before working.

## MCP

The MCP server is `sbta` (this build's `./sbta --mcp`), configured in `.kiro/settings/mcp.json` and `.mcp.json` and approved in `.claude/settings.json`. Its tools are deferred in Claude Code: load them with ToolSearch (search `sbta`). Logs: `project/target/sbta/mcp.log` and `project/target/sbta/boot.log`.

## Build, Test & Dev Workflow

- Use the MCP server `sbta` (this build's `./sbta --mcp`) for all sbt work: build, test and run
  with `compile`, `test` (`tests` for specific classes, `full` for all), `run`, `clean` and
  `publish-local`; inspect the build with `projects`, `test-names`, `main-classes`, `dependencies` and
  `show`. Use `sbt-task` for any other command (e.g. `reload`) and `list-tasks` to find tasks. Don't run
  `sbt` or `./sbta` in a shell while the MCP tools are available; if the server is unavailable, say so and
  fall back to `./sbta <command>`.
- After editing Scala 3 sources, check them with `check` (pass the edited files: a fast type check
  without compiling; `"scope":"module"` after changing an API), then run `compile` and `test` before
  declaring the work done.
- For Scala symbols use `glob-search` (find or list), `inspect` (members and signatures) and
  `symbol-location` (source location) rather than text search or guessing APIs. JavaDoc/ScalaDoc
  lookups are the proxied javadocs.dev tools of the same server.
- Full validation: `./sbta "Test / compile; testFull; stage"`. For the startup smoke test, run
  `PORT=18080 target/out/jvm/scala-3.10.1/rss2mcp/universal/stage/bin/rss2mcp` and POST an
  `initialize` to `http://localhost:18080/`.
- Dev: `./sbta run` serves `http://localhost:8080/` (`PORT` overrides it); `./sbta "~runReload"` restarts on changes.
  The server has no service dependencies, so there is no `AppTest`.
- Tests need no Docker and no network: `FeedsSpec` serves feeds from an in-process zio-http server
  (with `HostGuard.allowAll`, since the production guard refuses localhost), and `Rss2McpSpec` runs the
  MCP server over loopback against an in-memory `Feeds`.
- To work on zio-http-mcp together with this project, check it out at `../zio-http-mcp` and list it in the
  gitignored `.local-deps` (sbt-local-deps): the build then uses that checkout instead of the published artifact.

## Webhooks

- Webhook subscriptions are anonymous (`McpWebhookConfig(anonymous = true)`): rss2mcp has no sign-in, and its
  feeds are public. The server uses zio-http-mcp's `McpEventsCompatibility.KnownClients`, which gives ChatGPT its draft dialect (the default, `Spec`, would not). In ChatGPT, subscribe from Dot: a Work chat's task receives events but its messages don't appear. Claude Code (experimental MCP Events) subscribes by push (`events/stream`), not by webhook, so its subscriptions don't show in the webhook store or in `/health`'s `webhookSubscriptions`.
- `InMemoryWebhookStore` keeps subscriptions in a `Ref`, so a restart (Heroku cycles dynos daily) loses them.
  Granted TTLs are at most 15 minutes, so a client's next refresh resubscribes with its cursor and the feed
  replays what it missed: items arrive up to 15 minutes late, and are lost only if more were posted than the
  feed lists. Run one dyno: a second would start a second delivery worker for a refreshed subscription.
- To check a restart in the logs: after it, `events/subscribe` logs `refreshed=false` with a non-null
  `cursor_in`, then `Feed check found new items` for what was missed.

## Production

- Heroku app `rss2mcp`, served at `https://rss2mcp.jamesward.dev/`, one `web` dyno, with the buildpacks
  `heroku/jvm` and `https://github.com/jamesward/buildpack-scala`. Deploy with
  `git push https://git.heroku.com/rss2mcp.git main`. Config vars: `LOG_LEVEL` (optional), `GUARD_*` (optional, see Guard below). heroku-ops watches it
  (log drain, webhook, a probe of `GET /health`, which reports each feed's subscriptions and fetches; README) and
  fires the `rss2mcp maintenance` routine on an incident. Heroku Labs `log-runtime-metrics` is on.
- Logs are one JSON object per line on stdout (`zio-logging` console JSON logger with the SLF4J bridge,
  `AppLogging`), with `request_id` from `X-Request-ID` on every entry made during a request. `LOG_LEVEL`
  sets the floor (`INFO` when unset; Java libraries stay at `INFO` or above). At `INFO` the logs show each
  request's MCP headers (`Request received`), each feed fetch, feed checks that find items, `get_item`, and,
  from zio-http-mcp, every events method and webhook POST. `DEBUG` adds every feed check, each HTTP hop of a
  fetch, and webhook watermarks. Request bodies, tokens and webhook secrets are never logged; a session id is
  logged as its first 8 characters.
- Guard: zio-http-guard (`Rss2McpGuard`) is outermost on every route, MCP and `/health` included, with the
  request logger inside it (its lines carry `client_ip`, `guard_tier`, `guard_reason`) and `request_id`
  outside it (so `guard_blocked` lines carry it too). A path no route has is a `404` route inside the guard,
  since middleware applies only to matched routes. It budgets reads of a feed that would be fetched (not
  cached, not backing off; `Feeds.wouldFetch`): `tools/call` of `get_item` and `events/subscribe`,
  `events/poll` and `events/stream` of `feed.item.published`, judged by the body's `feedUrl`, per client IP,
  `GUARD_FEED_NEW_KEYS_PER_CLIENT` (default 60) per `GUARD_FEED_NEW_KEYS_WINDOW` (default 10m), then `429`.
  Checks a subscription runs after its request (webhook deliveries, push streams) aren't requests and
  aren't budgeted. Scanner probes (`Probe.suspectPath`, judged without `.well-known` segments for MCP OAuth
  discovery) are a `404` that flags the client; `ClientHints.detector` too. `GET /health` is never judged
  and always passes. Other thresholds and the mode (`GUARD_MODE=observe`) are zio-http-guard's `GUARD_*`
  vars. Tests: `GuardSpec`.

## Maintenance routine

`.factory/MAINTENANCE.md`, weekly, following the `zen-of-projects` Skill.

## Exceptions

- `sbt.version` stays at 2.1.2 (2.1.3 is out). With 2.1.3, `testFull` fails reproducibly: `FeedsSpec`'s "a feed served with a certificate the JDK doesn't trust isn't read" hits its 1 minute timeout, while `testFull` passes with 2.1.2 and all other bumps (2026-12-18). Try the next sbt release and drop this exception once the test passes.
