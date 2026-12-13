# StreamRS

StreamRS is a read-only, remotely configurable filter for RuneLite gameplay events. The server selects supported events, predicates, and reporting callbacks. A rule can send a matching observation, request eligible evidence, or report a windowed summary. The plugin uses the webhook URL the player approves. The server handles debouncing, correlation, scoring, and onward notifications. [Roadmap](RUNELITE-ROADMAP.md) · [Config reference](design/07-rc-config-reference.md) · [Consumer contract](design/03-consumer-integration-contract.md)

## Run the development client

Use JDK 11. The build targets RuneLite **1.13.10**. Use `-PruneliteVersion=<version>` to select a different client version.

| Command | What it does |
| --- | --- |
| `.\gradlew.bat test` | Runs the config, consent, and HTTP recorder integration tests. |
| `configStub` Gradle task | Serves a JSON config, records POSTs, and saves screenshot attachments from a standalone loopback process. |
| `run` Gradle task | Launches the development client with StreamRS installed. The filtered command below connects it to the fixture. |

On macOS and Linux, use `./gradlew`. To build against an existing RuneLite launcher cache, add `-PruneliteCache=<absolute path to repository2>`. The cache must contain the client, runtime API, and injected client JARs for the selected version.

**Sharing is off by default.** Enter an HTTPS config URL and select **Load event**. Once logged in, select **Review sharing**, check the categories you want, and click **Allow until shown time**. The receiver gets a permission snapshot after approval. Use **Refresh config** to load new rules for the approved event.

## Run the loopback fixture on Windows

Start the fixture server in one terminal. Select `fixtures/screenshot.json` for the screenshot test or `fixtures/smoke.json` for the full filter test.

```powershell
.\gradlew.bat --quiet --console=plain configStub "-PfixtureConfig=fixtures/screenshot.json" 2>&1 |
    ForEach-Object {
        if ($_ -is [System.Management.Automation.ErrorRecord]) {
            [Console]::Error.WriteLine($_.ToString())
        } elseif ($_ -match '^(StreamRS |POST |Player completed )') {
            $_
        }
    }
```

Launch RuneLite in a second terminal. Its StreamRS sidebar starts with the specified config URL and a fresh local consent store.

```powershell
.\gradlew.bat --quiet --console=plain run "-PruneliteCache=$env:USERPROFILE\.runelite\repository2" "-PfixtureUrl=http://127.0.0.1:8765/config" 2>&1 |
    ForEach-Object {
        if ($_ -is [System.Management.Automation.ErrorRecord]) {
            [Console]::Error.WriteLine($_.ToString())
        } elseif ($_ -match '^StreamRS ') {
            $_
        }
    }
```

The server rereads the file on each config request. Edit the file and choose **Refresh config** in the sidebar. Use a new `configNonce` when the contents change. To serve a different file or restart the server after a code change, press **Ctrl+C** in the server terminal and confirm with **Y** if prompted. Rerun the server command and refresh in RuneLite. If you use `-PfixturePort=8766`, match that port in both the config's `uploadUrl` and RuneLite's `-PfixtureUrl`. Watch the server terminal for POSTs and saved screenshot paths. RuneLite queues authorized uploads locally during a receiver outage within its delivery limits. Pass the same `-PfixtureState=<directory>` and `-PfixtureUrl` to replay that developer queue after restarting RuneLite. [Oak fixture](fixtures/oak.json) · [Bark fixture](fixtures/bark.json)

## Release candidate verification

Use `fixtures/rc-reference.json` with the two-terminal launch above. To start with a clean RuneLite installation directory, create an empty directory and pass `-PruneliteHome=<directory>` to the `run` task. This overrides RuneLite's home for that launch while `-PruneliteCache` still supplies the installed client JARs. Use a fresh `-PfixtureState=<directory>` to test clean StreamRS consent. Reuse both paths when checking restart or expiry.

For a live run with an existing RuneLite login setup, omit `-PruneliteHome` and use a dedicated `-PfixtureState` directory. Log into the game in the Gradle-launched client. RuneLite provides a Jagex account panel in developer mode if the client needs its initial login setup. [RuneLite Jagex account setup](https://github.com/runelite/runelite/wiki/Using-Jagex-Accounts)

For a response update, pass `-PfixtureResponse=build/rc-response.json` to the server and initialize the file to `{}` before starting it. In RuneLite, approve the offered scope and chop an oak. After the recorder shows `oak-message`, copy `fixtures/rc-replacement-response.json` to `build/rc-response.json`. The next submission or heartbeat triggers the response. Look for an `active` config receipt with `candidateConfigNonce` and `activeConfigNonce` both set to `rc-reference-2`. Chop an oak again and then a willow. The replacement only reports `willow-message` and requests a screenshot when screenshots are allowed and capture budget is available. [Config reference](design/07-rc-config-reference.md) · [Review and verification](design/08-rc-review.md)

## Beta loopback verification

Use [the Beta fixture](fixtures/beta.json) with the Windows launcher above. Enable StreamRS, sign into OSRS, then use **Review sharing** to approve combat, equipment, backpack, and screenshots. The consent dialog discloses full container snapshots when a config requests them. An approval for the Alpha change observations needs additional local review before StreamRS can send full snapshots.

[Beta verification record](design/06-beta-verification.md)

| Live exercise | Expected recorder output |
| --- | --- |
| Deal two positive hits on NPC 2793 (a cow) with different gear equipped | Each `hit-with-gear` observation carries the gear worn at the time of that hit. |
| Equip a bronze axe | `bronze-axe-equipped` carries the worn slots at the time of the change. |
| Kill NPC 2793 while it is targeting you or you are targeting it | `death-evidence` and `death-gear` share one observation with backpack, equipment, and one PNG. The watermark on the PNG carries the observation ID and frame capture time in UTC. |
| Start with zero oak logs, acquire one, make an unrelated backpack change, remove the logs, and reacquire one | Two `first-oak-log` observations. Allow 60 seconds after earlier captures if you want two images after the death check. With the capture budget spent, the later observation still arrives. |
| Keep the approved client running for a minute | A heartbeat carries `pluginVersion` and the active `configNonce`. |

For response-config and restart checks, start the server with `-PfixtureResponse=<path to JSON file>` and RuneLite with `-PfixtureState=<directory>`. The server rereads the response file after each POST. Put a complete config with the same `eventId` and `uploadUrl` and a new nonce under `replacementConfig`. The next eligible request uses the new nonce. Set the response file to `{"loseAcknowledgment":true}` to record a message and drop its reply. Close RuneLite after the recorder prints the POST, change the file to `{}`, then restart RuneLite with the same fixture settings and sign into the same account. Compare the replayed message ID, UTC time, and attachment with the first POST. Keep the same fixture server running during this check so the recorder can recognize duplicate IDs.

## Alpha RuneLite verification

Run the replay tests with `./gradlew test --tests io.streamrs.StreamSessionTest` or use `gradlew.bat` on Windows. The tests load [the smoke config](fixtures/smoke.json) through the normal config compiler, approve its categories, replay RuneLite inputs, and inspect the recorded submissions. They cover `eq`, `ne`, `lt`, `lte`, `gt`, `gte`, and `matches`, including typed captures, matching and ignored inputs, and selected fields. The inventory replay also changes the target from oak to willow through a config refresh.

To exercise the filters with live gameplay, follow the two-terminal launch above and serve `fixtures/smoke.json`.

Enable StreamRS and log into OSRS. PowerShell prints `StreamRS config loaded` when the config is active. The fixture automatically approves eligible categories when the prefilled config URL and its receiver are on localhost. Wait for the `permission_snapshot` POST, then try an action from the table. Each observation carries the matching rule IDs. Use the sidebar to block categories or stop sharing during the run. A config with a different URL or a remote receiver requires **Review sharing**.

| Rule | Live action and expected output |
| --- | --- |
| `oak-message` | Chop an oak that yields the exact oak-log success message. The observation carries the message type. |
| `yew-message` | Chop yews and tally the success messages. Check the observations against that tally and record the Game chat filter setting and observed message type. Starting a chop, unrelated XP, and player chat with the same text stay silent for this rule. |
| `bark-award` | Receive Anima-infused bark. The observation carries the award quantity. |
| `oak-inventory` | Add oak logs to your backpack. The observation carries the item ID and positive count change. Removing logs stays silent. |
| `equip-bronze-axe` | Equip a bronze axe when none is equipped. The observation carries its item ID. |
| `woodcutting-xp` | Gain Woodcutting XP. The observation carries the XP gain. |
| `region-entry` | Cross into the overworld region containing Lumbridge Castle (12850) from a neighboring region. The observation carries both region IDs. |
| `instance-region-entry` | Enter or move between template regions in a real instance. Check the previous and current template region IDs and `instanced: true`. Staying in the same region produces zero transitions. |
| `local-hit` | Deal repeated hits of 1–99 damage to one NPC. Each matching hit carries its own ID, damage, and selected combat context. Hop worlds and verify the first new observation has a fresh session ID and starts at sequence 1. |
| `nearby-death` | Kill an NPC while you or the NPC is still targeting the other. Check the NPC ID, index, world, tick, and world view when available. Disable the hit rule to exercise death reporting independently. |
| `npc-loot` | Kill an NPC that produces a ground drop recognized by RuneLite. The observation carries the NPC ID and the item stacks. |
| `server-npc-loot` | Receive a script-reported NPC drop. Look for `server_npc_loot` with the NPC ID and item stacks. Some successful pickpockets use this event too. |

Run both loot checks with Loot Tracker disabled. Check that repeated matching callbacks have distinct IDs. Block the loot category, remove one source rule, and try a predicate that excludes the tested NPC to verify each form of suppression. Record the RuneLite version, world or instance, NPC or activity, game and client settings, and the relevant recorder lines for each test. Use the [screenshot smoke test](#screenshot-smoke-test) for chat visibility and layout checks.

[Alpha verification record](design/05-alpha-verification.md)

## Current catalog

Catalog version 1 in the regular plugin exposes `game_messages` with the `game_message` event. The loopback development launch also enables the Alpha sources listed above and the Beta evidence combinations in the table below. The game-message adapter recognizes woodcutting log messages and Anima-infused bark awards from RuneLite's `GAMEMESSAGE` and `SPAM` sources. Each rule needs an `eq` or full-string RE2/J `matches` condition on normalized text. A rule can project `message_type` and bound captures of `quantity` (1–1,000,000) or `item_kind` (a compiled list of log kinds). Text is filter-only. Use an empty or omitted evidence list for a regular plugin config.

| Loopback event | Evidence and required selectors |
| --- | --- |
| `game_message` | `screenshot` with the required positive text filter. |
| `npc_hit` | `equipment` with a positive `npc_id` equality, `is_mine eq true`, and a predicate that requires positive `amount`. |
| `actor_death` | `equipment`, `inventory`, or `screenshot` with a positive `npc_id` equality. |
| `equipment_changed` | `equipment` with a positive `item_id` equality on the local worn container. |
| `inventory_changed` | `screenshot` with a positive `item_id` equality, `count_before eq 0`, and a predicate that requires positive `count_after`. |

A rule may add `watermark` wherever it also requests `screenshot`. Each snapshot action requires its corresponding category to be offered and allowed as well as local approval for full snapshots. The Beta evidence combinations remain loopback-only pending Plugin Hub review.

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

## Screenshot smoke test

Serve `fixtures/screenshot.json` with the [two-terminal launch above](#run-the-loopback-fixture-on-windows).

Enable StreamRS and log into OSRS. In the StreamRS sidebar, select **Allow screenshots**, then chop an oak that produces the configured game message. The client sends the PNG from memory with the observation. The server saves it as `<attachmentId>.png` in `build/recorded-submissions/screenshots/` and prints the full path in the server terminal. With screenshots blocked, the game message still produces its observation. [Screenshot fixture](fixtures/screenshot.json)

StreamRS keeps the dimensions of RuneLite's rendered frame when the PNG fits. Each submission can be up to 4 MiB, with 16 KiB reserved from the per-image limit for the observation and multipart framing. Larger PNGs are resized to fit.

In RuneLite's **StreamRS** plugin settings, **Chat in screenshots** defaults to **Hide Split PMs**. You can also choose **Show All** or **Hide All**. The setting belongs to your RuneLite profile. Like Dink, StreamRS hides the selected chat widgets for the next frame and restores them after capture. RuneLite supplies the rendered frame, including in Stretched Mode. If a capture is omitted, the fixture logs `StreamRS screenshot omitted` with the reason and sends the observation alone. [Dink capture implementation](https://github.com/pajlads/DinkPlugin/blob/master/src/main/java/dinkplugin/util/Utils.java#L311-L324)

The Beta fixture also exercises screenshot eligibility for selected NPC deaths and first acquisitions.
