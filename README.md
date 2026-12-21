# StreamRS

StreamRS is a read-only, remotely configurable filter for RuneLite gameplay events. The server selects supported events, predicates, and reporting callbacks. A rule can send a matching observation, request eligible evidence, or report a windowed summary. The plugin uses the webhook URL the player approves. The server handles debouncing, correlation, scoring, and onward notifications. [Roadmap](RUNELITE-ROADMAP.md) · [Config reference](design/07-rc-config-reference.md) · [Consumer contract](design/03-consumer-integration-contract.md)

## Live WebSocket events

Keep the initial HTTPS event URL. To opt in, serve a schema 2 config with an approved `wss://` upload URL. [Protocol, loopback example and 149-client measurements](design/live.md). Existing schema 1 receivers continue using POST.

## Create and check rules offline

Use [`$config-creator`](skills/config-creator/SKILL.md) to translate a gameplay goal into a StreamRS config. For example, ask “Use $config-creator to count willow cuts per minute over WSS and check that oak messages don't count.” The [worked config](skills/config-creator/assets/example.json) uses a placeholder receiver.

With JDK 11 and the local Gradle and RuneLite caches, run this in one PowerShell terminal from the repository root.

```powershell
.\tools\dev.ps1 check skills/config-creator/assets/example.json skills/config-creator/assets/cases.json
```

Expect `StreamRS cases passed: 8`. Replace the paths to test your own files. Omit the cases file to compile only. Add `-Ploopback` for a development fixture such as `fixtures/barrows.json`. The checker evaluates [synthetic inputs](skills/config-creator/references/checks.md#offline-checks) without starting RuneLite or contacting a receiver.

## Run the development client

Use JDK 11. The build targets RuneLite **1.13.10**. Use `-PruneliteVersion=<version>` to select a different client version.

| Command | What it does |
| --- | --- |
| `.\tools\dev.ps1 test` | Runs the config, consent, and HTTP recorder integration tests. |
| `.\tools\dev.ps1 serve <fixture>` | Serves a JSON config, records POSTs, and saves screenshot attachments from a standalone loopback process. |
| `.\tools\dev.ps1 run` | Launches the development client with StreamRS installed and connects it to the fixture. |
| `.\tools\dev.ps1 check <config> [cases]` | Compiles a config and replays cases offline. |
| `.\tools\dev.ps1 coverage` | Runs the tests under JaCoCo and prints plugin code coverage per class. The first run downloads JaCoCo 0.8.12 from Maven Central. |
| `.\tools\dev.ps1 live-check` | Runs the [TLS live checks](design/live.md#automated-checks). |
| `.\tools\dev.ps1 bump <version>` | Sets the plugin version. |

Extra arguments go to Gradle, so keep `-P` options quoted. On macOS and Linux, run the underlying `test`, `configStub`, `run` and `checkConfig` tasks with `./gradlew`. The build uses the RuneLite launcher cache in `~/.runelite/repository2` when it holds the client, runtime API, and injected client JARs for the selected version, and downloads them from the RuneLite repository otherwise. To use a cache elsewhere, add `-PruneliteCache=<absolute path to repository2>`.

**Sharing is off by default.** Enter an HTTPS config URL and select **Load event**. Once logged in, turn on the categories you are willing to share in the StreamRS plugin settings under **Data sharing**, then select **Review sharing** and click **Allow until shown time**. A server can only use categories you turned on, even ones it has not asked for yet. Later config changes that stay within the same receiver need no new review. Categories you left off stay inactive, and the sidebar lists them. Turning a setting on or off changes what the server may use and tells it. The receiver gets a permission snapshot after approval. Use **Refresh config** to load new rules for the approved event.

## Run the loopback fixture on Windows

Start the fixture server in one terminal. Select `fixtures/screenshot.json` for the screenshot test or `fixtures/smoke.json` for the full filter test.

```powershell
.\tools\dev.ps1 serve fixtures/screenshot.json
```

Launch RuneLite in a second terminal. Its StreamRS sidebar starts with the specified config URL and a fresh local consent store.

```powershell
.\tools\dev.ps1 run
```

By default, the fixture rereads the served JSON on each POST. When the submitted nonce differs from the file's `configNonce`, the acknowledgment includes the file as `replacementConfig`. A heartbeat works even when no gameplay rule fires. Use a new nonce for changed content. Watch for a `config_receipt` with outcome `active` and the new `activeConfigNonce`. Expanded scope can require player approval. The optional `-PfixtureResponse` switches to explicit response options and disables automatic offers. **Refresh config** fetches the file directly if needed.

To serve a different file or restart the server after a code change, press **Ctrl+C** in the server terminal and confirm with **Y** if prompted. Rerun the server command and wait for the next POST. If you add `"-PfixturePort=8766"` to `serve`, match that port in the config's `uploadUrl` and add `"-PfixtureUrl=http://127.0.0.1:8766/config"` to `run`. Watch the server terminal for POSTs and saved screenshot paths. RuneLite queues authorized uploads locally during a receiver outage within its delivery limits. Pass the same `-PfixtureState=<directory>` and `-PfixtureUrl` to replay that developer queue after restarting RuneLite. [Oak fixture](fixtures/oak.json) · [Bark fixture](fixtures/bark.json)

## Manual test walkthroughs

[fixtures/README.md](fixtures/README.md) lists each fixture and has the in-game walkthroughs: live swap, fishing and loot, VarPlayer, varbit, Barrows, release candidate, Beta, Alpha and screenshots.

## Current catalog

Use `"schemaVersion": 1, "catalogVersion": 2` and a new nonce for HTTPS rules covering all eleven event types. See the [machine-readable HTTPS catalog](design/catalog-v2.json) and [Fishing and loot example](fixtures/fishing-loot.json). For remote use, replace the example's loopback upload URL with your approved HTTPS endpoint. Changing catalog versions requires separate sharing approval and clears the old delivery queue on approval. Version 1 covers the original nine events; activity loot, varbit and VarPlayer changes need version 2.

A rule may request the following evidence over HTTPS. Screenshots are multipart attachments, so WebSocket (schema 2) configs cannot request them.

| Event | Evidence and required selectors |
| --- | --- |
| `game_message` | `screenshot` with the required positive text filter. |
| `npc_hit` | `equipment` with a positive `npc_id` equality, `is_mine eq true`, and a predicate that requires positive `amount`. |
| `actor_death` | `equipment`, `inventory`, or `screenshot` with a positive `npc_id` equality. |
| `equipment_changed` | `equipment` with a positive `item_id` equality on the local worn container. |
| `inventory_changed` | `screenshot` with a positive `item_id` equality, `count_before eq 0`, and a predicate that requires positive `count_after`. |

A rule may add `watermark` wherever it also requests `screenshot`. Each snapshot action requires its corresponding category to be offered and allowed as well as local approval for full snapshots. Plugin Hub review of these evidence combinations is still outstanding.

Example config for an organizer serving JSON over HTTPS.

~~~json
{
  "schemaVersion": 1,
  "catalogVersion": 1,
  "eventId": "demo",
  "uploadUrl": "https://event.example/ingest",
  "configNonce": "oak-config-1",
  "offeredCategories": ["game_messages"],
  "rules": [
    {
      "id": "oak-tile",
      "event": "game_message",
      "where": [
        {"field": "text", "op": "eq", "value": "You get some oak logs."}
      ],
      "output": [
        {"field": "message_type", "path": ["source", "type"]}
      ]
    }
  ]
}
~~~

The tests switch to a second rule that extracts a bark quantity into a different payload. The recorder can simulate a lost acknowledgment. The standard plugin uses HTTPS for both exchanges.
