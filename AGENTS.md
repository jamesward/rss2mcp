# rss2mcp

An MCP server, written in Blood on [blood-mcp](https://github.com/jamesward/blood-mcp), that serves new RSS and Atom feed items as MCP Events (`feed.item.published`, SEP-3415) plus a `get_item` tool. [README.md](README.md) describes the event type, the cursor and the security limits.

This is a Blood package (`package.blood` + `.blood` files, namespace `rss`). Run `blood guide` for syntax, `blood guide std` for the standard library, and `blood guide list` for all topics.

## Build, Test & Dev Workflow

- `blood check`, `blood lint` and `blood test` after every edit; all three stay clean before a commit.
- `blood build rss.main -o bin/rss` builds the executable; `PORT=18080 bin/rss` serves it, and an `initialize` or `server/discover` POSTed to `http://localhost:18080/` smoke-tests it.
- `flake.nix` (blood-nix `v0.11.0`) gives `nix build` and `nix develop` with the toolchain `package.blood` pins. Each blood-nix release raises the oldest Blood it accepts, so move its input together with the toolchain, never ahead of it.
- Dependencies from Git, pinned by `package.lock`: `mcp` (blood-mcp), `feed` (blood-feed, RSS and Atom, which brings blood-html) and `fetch` (blood-fetch, SSRF checks, limits, and its own TLS 1.2 client for hosts that refuse TLS 1.3). After a change in one is pushed, run `blood pkg update <name>` here. Fix parsing or fetching bugs in those libraries, with a test there, not here.
- `rss.main` provides `tls.Unaudited` and `crypto.Unaudited` (Blood 0.0.27 made `tls.Tls` and `crypto.Crypto` explicit services; these are Blood's own pure-Blood backends, which it calls unaudited), and each test root provides them too: `fetch.get` needs `tls.Tls`, and `mcpx.Webhooks.Memory` needs both.
- Tests need no network: `feeds_tests.blood` and `server_tests.blood` serve feeds from an in-process HTTP server (with `allow_private: true`, since the production check refuses localhost), and `server_tests.blood` runs the whole server over loopback with blood-mcp's client. `interop_tests.blood` runs the TypeScript SDK's Events client against it in Docker (poll, push and webhook) and returns early without a daemon.

| File | What |
|---|---|
| `main.blood` | The program: settings and wiring |
| `domain.blood` | Feed URLs, items, payloads, errors |
| `feed_parser.blood` | A feed's items as rss2mcp uses them, from `feed.parse` |
| `feeds.blood` | Fetching (with `fetch.get`), caching and its limits, backoff, the hosts that need TLS 1.2 |
| `item_events.blood` | The `feed.item.published` event type |
| `tools.blood` | `get_item` |
| `health.blood` | `GET /health`, the routes, and the request log |
| `home.blood` | The page a browser gets at `/`: what rss2mcp is, and how to add it to the agents that support MCP Events |
| `log.blood` | JSON log lines |

## The page at `/`

- A browser's `GET /` (one whose `Accept` lacks `text/event-stream`) gets `rss.home_page`; an MCP client's is MCP's. blood-mcp routes it to `rss.Routes`.
- Give instructions only for agents tried with this server, and keep the caveats current: Claude Code (push), ChatGPT in Dot (webhook) and opencode v2 (push, automations). Others are named, without instructions, with a link to mcpclients.dev. Recheck the requirements against each agent's docs when changing the page.

## Webhooks

- Webhook subscriptions are anonymous (`mcpx.WebhookConfig { anonymous: true }`): rss2mcp has no sign-in, and its feeds are public. The server sets `events_compatibility: .KnownClients`, which gives ChatGPT its draft dialect (the spec default would not). In ChatGPT, subscribe from Dot: a Work chat's task receives events but its messages don't appear. Claude Code subscribes by push (`events/stream`), not by webhook, so its subscriptions don't show in `/health`'s `webhookSubscriptions`.
- `mcpx.Webhooks.Memory` keeps subscriptions in memory, so a restart (Heroku cycles dynos daily) loses them. Granted TTLs are at most 15 minutes, so a client's next refresh resubscribes with its cursor and the feed replays what it missed: items arrive up to 15 minutes late, and are lost only if more were posted than the feed lists. Run one dyno: a second would deliver a refreshed subscription twice.
- To check a restart in the logs: after it, `events/subscribe granted` logs `refreshed: false` with a non-null `cursor_in`, then `Feed check found new items` for what was missed.

## Production

- Heroku app `rss2mcp`, served at `https://rss2mcp.jamesward.dev/`, one `web` dyno, with the buildpack `https://github.com/jamesward/buildpack-blood` (`Procfile`: `web: bin/rss`). Heroku deploys each push to GitHub `main` itself: never push to Heroku. Check a deploy with `heroku releases -a rss2mcp` (the release names the commit) and `heroku logs -a rss2mcp`. The limits per client key on the client's IP address from the last `X-Forwarded-For` entry, which Heroku's router appends (`trusted_proxies: 1` in `rss.http_config()`); behind any other number of proxies, change it. Config vars: `LOG_LEVEL` (optional). heroku-ops watches it (log drain, webhook, a probe of `GET /health`, which reports each feed's subscriptions and fetches; README) and fires the `rss2mcp maintenance` routine on an incident.
- Logs are one JSON object per line on stdout (`rss.JsonLog`, which blood-mcp's lines go through too), with `timestamp`, `level`, `target`, `message` and the fields at the top level. `LOG_LEVEL` sets the floor (`INFO` when unset). At `INFO` the logs show each request's MCP headers (`Request received`), each feed fetch, feed checks that find items, `get_item`, and from blood-mcp (target `mcpx.webhooks`) every `events/subscribe` and `events/unsubscribe` and webhook POST. `DEBUG` adds every feed check. `Feed fetched` has `tls12: true` when a feed was read over TLS 1.2.
- `request_id` (the router's `X-Request-ID`) is on `Request received` and on the lines an MCP request writes: `get_item`, the feed checks of `events/poll` and `events/stream`, the `Feed fetched`/`Feed fetch failed` of a fetch it starts (a read that shares another's fetch logs that one's id), and blood-mcp's `events/subscribe` lines and verification POST. The id comes from `ctx.http_request_id` and `req.http_request_id` and goes to `rss.Feeds.items` in `rss.Caller`; `rss.in_request` adds it. It's absent when the header is, or isn't in Heroku's form (`mcpx.request_id_of`). blood-mcp f1ed426 doesn't pass it to the first check of `events/subscribe`, so that check's lines have none. Feed checks and webhook POSTs of the background loops are outside any request and have none.
- Levels: a feed that can't be read (`Feed fetch failed`, `Feed check failed`, `get_item failed`) is `WARN`, since it's the publisher's problem and the fetch backs off; rss2mcp has no dependency of its own, so no rule turns it into `ERROR`. `ERROR` is for a server that can't listen or stops serving (`Can't listen`, `Serving stopped`), which then exits 1. Nothing logs `FATAL`: there's no credential or required config var.
- rss2mcp logs feed URLs (`feed`, and the URL in `error`) and callback URLs without their query, which can carry a token, as `/health` shows them, and a session id as its first 8 characters. blood-mcp's `events/subscribe` lines log only `argument_names` and the callback's scheme and host, though a refusal's `error` can still hold the feed URL whole.
- Heroku Labs `log-runtime-metrics` is on.

## Maintenance routine

`.factory/MAINTENANCE.md`, weekly, following the `zen-of-projects` Skill.

## Exceptions

- `rss.JsonLog` and `rss.log_line` stay: `pkg/log` writes JSON lines only to standard error, with another shape (`ts`, `msg`, fields nested under `fields`, lowercase level), and the Heroku log drain and heroku-ops read rss2mcp's (`timestamp`, `message`, top-level fields) on standard output.
- `rss.level_named` stays: `pkg/log`'s `log.Filter.Spec.parse(name).default_level` gives the same level for every `LOG_LEVEL` name (its v0.0.30 source, unchanged since v0.0.28; `server_tests.blood` checks ours on those names), but depending on `pkg/log` means granting it `Clock`, `Env`, `Fs` and `Stdio` for one pure function.
- `rss.shorten` stays: `std.text` has no cut to a number of code points with an ellipsis (`std.text.char_count` only counts them, and `otel.truncate_utf8` cuts bytes, without one). Length checks use `std.text.char_count`.
- The feed cache in `feeds.blood` (`FeedsState`, `least_recent`, `sweep`) stays: `pkg/cache`'s `Cache` and `Loading` pick victims by their policy alone, while a feed being fetched must not be dropped, and an entry also holds the feed's fetch state, failure count and `/health` stats.
- `rss.FeedsConfig.backoff_after` stays: `pkg/schedule`'s `Driver` is a stateful schedule stepped per attempt, while a feed's wait comes from its count of failures in a row, kept in the cache entry (`schedule.sat_shl_u64` would only replace the shift, which is capped at 30 already).
