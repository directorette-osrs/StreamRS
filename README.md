# StreamRS

StreamRS is a read-only, remotely configurable filter for RuneLite gameplay events. The server selects supported events, predicates, and reporting callbacks. A rule can send a matching observation, request eligible evidence, or report a windowed summary. The plugin uses the webhook URL the player approves. The server handles debouncing, correlation, scoring, and onward notifications. [Roadmap](RUNELITE-ROADMAP.md) · [Config reference](design/07-rc-config-reference.md) · [Consumer contract](design/03-consumer-integration-contract.md)

## Live WebSocket events

Keep the initial HTTPS event URL. To opt in, serve a schema 2 config with an approved `wss://` upload URL. [Protocol, loopback example and 149-client measurements](design/live.md). Existing schema 1 receivers continue using POST.

## Create and check rules offline

Use [`$config-creator`](skills/config-creator/SKILL.md) to translate a gameplay goal into a StreamRS config. For example, ask “Use $config-creator to count willow cuts per minute over WSS and check that oak messages don't count.” The [worked config](skills/config-creator/assets/example.json) uses a placeholder receiver.

With JDK 11 and the local Gradle and RuneLite caches, run this in one PowerShell terminal from the repository root.

```powershell
.\gradlew.bat --offline --quiet --console=plain "-PruneliteCache=$HOME\.runelite\repository2" checkConfig "-PconfigFile=skills/config-creator/assets/example.json" "-PcasesFile=skills/config-creator/assets/cases.json"
```

Expect `StreamRS cases passed: 8`. Replace the paths to test your own files. Omit `-PcasesFile` to compile only. Add `-Ploopback` for a development fixture such as `fixtures/barrows.json`. The checker evaluates [synthetic inputs](skills/config-creator/references/checks.md#offline-checks) without starting RuneLite or contacting a receiver.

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

By default, the fixture rereads the served JSON on each POST. When the submitted nonce differs from the file's `configNonce`, the acknowledgment includes the file as `replacementConfig`. A heartbeat works even when no gameplay rule fires. Use a new nonce for changed content. Watch for a `config_receipt` with outcome `active` and the new `activeConfigNonce`. Expanded scope can require player approval. The optional `-PfixtureResponse` switches to explicit response options and disables automatic offers. **Refresh config** fetches the file directly if needed.

For a live swap, copy `fixtures/fishing-loot.json` to `build/live-config.json` and use `-PfixtureConfig=build/live-config.json` in the server command. Once the client reports `fishing-1`, run `Copy-Item .\fixtures\redwood.json .\build\live-config.json -Force` from the repository root in another PowerShell window. Leave both processes running. After the receipt for `redwood-1`, a 350 Firemaking XP gain reports `redwood-burn`. This checks XP only.

To serve a different file or restart the server after a code change, press **Ctrl+C** in the server terminal and confirm with **Y** if prompted. Rerun the server command and wait for the next POST. If you use `-PfixturePort=8766`, match that port in both the config's `uploadUrl` and RuneLite's `-PfixtureUrl`. Watch the server terminal for POSTs and saved screenshot paths. RuneLite queues authorized uploads locally during a receiver outage within its delivery limits. Pass the same `-PfixtureState=<directory>` and `-PfixtureUrl` to replay that developer queue after restarting RuneLite. [Oak fixture](fixtures/oak.json) · [Bark fixture](fixtures/bark.json)

### VarPlayer changes

Serve [varplayer.json](fixtures/varplayer.json), log in and approve **VarPlayer changes**. With run energy available, toggle running on and off. Look for `StreamRS diagnostic.run` in the server terminal with `varplayer_id` 173 and `value` 1 then 0. To monitor another VarPlayer (varp), change the ID filter, rule ID and config nonce. Varbit sharing is independent.

### Varbit changes

Serve [varbit.json](fixtures/varbit.json), log in and approve **varbit changes**. Toggle Thick Skin on and off with prayer points available. Look for `StreamRS diagnostic.thick-skin` in the server terminal with `varbit_id` 4104 and `value` 1 then 0. To monitor another varbit, change the ID filter, rule ID and config nonce.

### Barrows activity loot

Serve [barrows.json](fixtures/barrows.json) using the two PowerShell terminals above. Enable RuneLite Loot Tracker, log in and approve **activity loot**. The sidebar shows Loot Tracker status. A Barrows reward callback prints `StreamRS diagnostic.barrows` with the source. If the chest includes Ahrim pieces, the same observation includes only those stacks under `ahrim`. Remove the diagnostic rule and change the nonce to send only qualifying chests. [Supported sources and limits](design/07-rc-config-reference.md#activity-loot)

### Cow and calf within ten seconds

Serve [cow-and-calf.json](fixtures/cow-and-calf.json) or copy it over the running fixture's live config. Wait for `cow-and-calf-1` to become active. The recorder prints `Player completed cow-and-calf` once per event and participant when RuneLite reports adult and calf ground loot within 10 seconds inclusive, in either order. The interval uses the observation timestamps. Loot can arrive later than the death animation. No pickup is needed.

The fixture recognizes paired rule IDs `pair.<seconds>.<tile>.a` and `pair.<seconds>.<tile>.b` with a window of 1–9999 seconds and a tile name using letters, digits, hyphens or underscores. Use mutually exclusive rules. Each side must come from a different observation under the same event, participant and matched config nonce. The server keeps pending matches and completions in memory until restart. Other rule IDs still score individually.

### Cow and calf with equipment checks

Serve [cow-gear.json](fixtures/cow-gear.json) from the updated recorder. Approve local NPC combat, equipment changes (including full worn snapshots), and NPC loot. Keep the charged Eye of Ayak (31113) equipped until damage registers on the calf and the charged toxic blowpipe (12926) until damage registers on the adult. Either order works. The two death observations must be at most ten seconds apart.

Rule IDs extend the pair format with `.<weaponId>.<npcId>.hit` and `.<weaponId>.<npcId>.death`. A local positive hit with the required item in slot 3 must match a targeted NPC death within one game tick and two seconds, in the same session, world, world view and NPC index. This estimates kill attribution. Gear swaps during projectile travel or another player finishing the same target can affect it. Full equipment is sent to the local recorder. The diagnostic loot rules send only NPC ID and never award completion. Compare hit, death and loot output to identify missing callbacks. A weapon value of -1 means no weapon was available in the snapshot.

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

Use `"schemaVersion": 1, "catalogVersion": 2` and a new nonce for HTTPS rules covering all eleven event types. See the [machine-readable HTTPS catalog](design/catalog-v2.json) and [Fishing and loot example](fixtures/fishing-loot.json). For remote use, replace the example's loopback upload URL with your approved HTTPS endpoint. Changing catalog versions requires separate sharing approval and clears the old delivery queue on approval. Version 1 retains the original Forestry restriction over HTTPS.

For local testing, use `-PfixtureConfig=fixtures/fishing-loot.json` in the server command above. After login and the initial snapshot, wait a game tick and catch shrimp. A Fishing XP increase reports `fishing`. The exact success message can independently report `catch`. A ground loot notification with at least 10 coins in one stack reports `coins`. The kill-count pattern illustrates numeric captures using synthetic text.

The following evidence combinations are available only in the loopback development launch. Omit evidence in HTTPS configs.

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
