# Fixtures

Each file is a config for the loopback fixture server unless noted. From the repository root, start the server in one terminal with `.\tools\dev.ps1 serve fixtures/<file>`, then run `.\tools\dev.ps1 run` in a second terminal ([details](../README.md#run-the-loopback-fixture-on-windows)). Check a config offline with `.\tools\dev.ps1 check fixtures/<file> -Ploopback`; leave out `-Ploopback` for `rc-public.json`.

| Fixture | What it is | What to test with it |
| --- | --- | --- |
| [bark.json](bark.json) | Anima-infused bark award message | Receiving bark reports the award quantity. |
| [barrows.json](barrows.json) | Barrows activity loot | Barrows rewards and Ahrim item filtering. |
| [beta.json](beta.json) | Gear, death and acquisition evidence | Hit-time gear, equipment snapshots and screenshots. |
| [fishing-loot.json](fishing-loot.json) | Fishing XP, catch message and ground loot | Numeric captures, and the live swap to `redwood.json`. |
| [live.json](live.json) | WebSocket (schema 2) willow config | The [live receiver demo](../design/live.md) and live tests. |
| [oak.json](oak.json) | Oak log message | A minimal end-to-end upload check. |
| [rc-public.json](rc-public.json) | Public forestry config for release candidate checks | Oak counts and bark awards under production rules. |
| [rc-reference.json](rc-reference.json) | Loopback catalog config for release candidate checks | Integer filters, evidence and overlapping rules. |
| [rc-replacement-response.json](rc-replacement-response.json) | A server response, not a config | Pass as the response file to replace the active config. |
| [redwood.json](redwood.json) | Firemaking XP gain | The config to swap in during a live swap. |
| [screenshot.json](screenshot.json) | Oak log message with a screenshot | Screenshot capture, blocking and chat hiding. |
| [smoke.json](smoke.json) | One rule per basic filter | The full live filter table and replay tests. |
| [varbit.json](varbit.json) | Varbit change (Thick Skin) | Varbit reporting. |
| [varplayer.json](varplayer.json) | VarPlayer change (run toggle) | VarPlayer reporting. |

## Live config swap

For a live swap, copy `fixtures/fishing-loot.json` to `build/live-config.json` and run `.\tools\dev.ps1 serve build/live-config.json`. Once the client reports `fishing-1`, run `Copy-Item .\fixtures\redwood.json .\build\live-config.json -Force` from the repository root in another PowerShell window. Leave both processes running. After the receipt for `redwood-1`, a 350 Firemaking XP gain reports `redwood-burn`. This checks XP only.

## Fishing and loot

For local testing, run `.\tools\dev.ps1 serve fixtures/fishing-loot.json`. After login and the initial snapshot, wait a game tick and catch shrimp. A Fishing XP increase reports `fishing`. The exact success message can independently report `catch`. A ground loot notification with at least 10 coins in one stack reports `coins`. The kill-count pattern illustrates numeric captures using synthetic text.

## VarPlayer changes

Serve [varplayer.json](varplayer.json), log in and approve **VarPlayer changes**. With run energy available, toggle running on and off. Look for `StreamRS diagnostic.run` in the server terminal with `varplayer_id` 173 and `value` 1 then 0. To monitor another VarPlayer (varp), change the ID filter, rule ID and config nonce. Varbit sharing is independent.

## Varbit changes

Serve [varbit.json](varbit.json), log in and approve **varbit changes**. Toggle Thick Skin on and off with prayer points available. Look for `StreamRS diagnostic.thick-skin` in the server terminal with `varbit_id` 4104 and `value` 1 then 0. To monitor another varbit, change the ID filter, rule ID and config nonce.

## Barrows activity loot

Serve [barrows.json](barrows.json) using the two PowerShell terminals above. Enable RuneLite Loot Tracker, log in and approve **activity loot**. The sidebar shows Loot Tracker status. A Barrows reward callback prints `StreamRS diagnostic.barrows` with the source. If the chest includes Ahrim pieces, the same observation includes only those stacks under `ahrim`. Remove the diagnostic rule and change the nonce to send only qualifying chests. [Supported sources and limits](../design/07-rc-config-reference.md#activity-loot)

## Release candidate verification

Use `fixtures/rc-reference.json` with the two-terminal launch above. To start with a clean RuneLite installation directory, create an empty directory and add `"-PruneliteHome=<directory>"` to `.\tools\dev.ps1 run`. This overrides RuneLite's home for that launch while the build still takes the client JARs from your launcher cache. Use a fresh `-PfixtureState=<directory>` to test clean StreamRS consent. Reuse both paths when checking restart or expiry.

For a live run with an existing RuneLite login setup, omit `-PruneliteHome` and use a dedicated `-PfixtureState` directory. Log into the game in the Gradle-launched client. RuneLite provides a Jagex account panel in developer mode if the client needs its initial login setup. [RuneLite Jagex account setup](https://github.com/runelite/runelite/wiki/Using-Jagex-Accounts)

For a response update, pass `-PfixtureResponse=build/rc-response.json` to the server and initialize the file to `{}` before starting it. In RuneLite, approve the offered scope and chop an oak. After the recorder shows `oak-message`, copy `fixtures/rc-replacement-response.json` to `build/rc-response.json`. The next submission or heartbeat triggers the response. Look for an `active` config receipt with `candidateConfigNonce` and `activeConfigNonce` both set to `rc-reference-2`. Chop an oak again and then a willow. The replacement only reports `willow-message` and requests a screenshot when screenshots are allowed and capture budget is available. [Config reference](../design/07-rc-config-reference.md) · [Review and verification](../design/08-rc-review.md)

## Beta loopback verification

Use [the Beta fixture](beta.json) with the Windows launcher above. Enable StreamRS, sign into OSRS, turn on combat, equipment, backpack, and screenshots under **Data sharing** in the plugin settings, then use **Review sharing**. The consent dialog discloses full container snapshots when a config requests them. An approval for the Alpha change observations needs additional local review before StreamRS can send full snapshots.

[Beta verification record](../design/06-beta-verification.md)

| Live exercise | Expected recorder output |
| --- | --- |
| Deal two positive hits on NPC 2793 (a cow) with different gear equipped | Each `hit-with-gear` observation carries the gear worn at the time of that hit. |
| Equip a bronze axe | `bronze-axe-equipped` carries the worn slots at the time of the change. |
| Kill NPC 2793 while it is targeting you or you are targeting it | `death-evidence` and `death-gear` share one observation with backpack, equipment, and one PNG. The watermark on the PNG carries the observation ID and frame capture time in UTC. |
| Start with zero oak logs, acquire one, make an unrelated backpack change, remove the logs, and reacquire one | Two `first-oak-log` observations. Allow 60 seconds after earlier captures if you want two images after the death check. With the capture budget spent, the later observation still arrives. |
| Keep the approved client running for a minute | A heartbeat carries `pluginVersion` and the active `configNonce`. |

For response-config and restart checks, start the server with `-PfixtureResponse=<path to JSON file>` and RuneLite with `-PfixtureState=<directory>`. The server rereads the response file after each POST. Put a complete config with the same `eventId` and `uploadUrl` and a new nonce under `replacementConfig`. The next eligible request uses the new nonce. Set the response file to `{"loseAcknowledgment":true}` to record a message and drop its reply. Close RuneLite after the recorder prints the POST, change the file to `{}`, then restart RuneLite with the same fixture settings and sign into the same account. Compare the replayed message ID, UTC time, and attachment with the first POST. Keep the same fixture server running during this check so the recorder can recognize duplicate IDs.

## Alpha RuneLite verification

Run the replay tests with `.\tools\dev.ps1 test --tests io.streamrs.StreamSessionTest`, or `./gradlew test --tests io.streamrs.StreamSessionTest` on macOS and Linux. The tests load [the smoke config](smoke.json) through the normal config compiler, approve its categories, replay RuneLite inputs, and inspect the recorded submissions. They cover `eq`, `ne`, `lt`, `lte`, `gt`, `gte`, and `matches`, including typed captures, matching and ignored inputs, and selected fields. The inventory replay also changes the target from oak to willow through a config refresh.

To exercise the filters with live gameplay, follow the two-terminal launch above and serve `fixtures/smoke.json`.

Enable StreamRS and log into OSRS. PowerShell prints `StreamRS config loaded` when the config is active. The fixture automatically approves eligible categories when the prefilled config URL and its receiver are on localhost. Wait for the `permission_snapshot` POST, then try an action from the table. Each observation carries the matching rule IDs. Use the plugin settings to turn categories off, or the sidebar to stop sharing, during the run. A config with a different URL or a remote receiver requires **Review sharing**.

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

Run both loot checks with Loot Tracker disabled. Check that repeated matching callbacks have distinct IDs. Turn off the loot category in the plugin settings, remove one source rule, and try a predicate that excludes the tested NPC to verify each form of suppression. Record the RuneLite version, world or instance, NPC or activity, game and client settings, and the relevant recorder lines for each test. Use the [screenshot smoke test](#screenshot-smoke-test) for chat visibility and layout checks.

[Alpha verification record](../design/05-alpha-verification.md)

## Screenshot smoke test

Serve `fixtures/screenshot.json` with the [two-terminal launch above](../README.md#run-the-loopback-fixture-on-windows).

Enable StreamRS and log into OSRS. In the StreamRS sidebar, turn on **Screenshots** in the plugin settings, then chop an oak that produces the configured game message. The client sends the PNG from memory with the observation. The server saves it as `<attachmentId>.png` in `build/recorded-submissions/screenshots/` and prints the full path in the server terminal. With screenshots blocked, the game message still produces its observation. [Screenshot fixture](screenshot.json)

StreamRS keeps the dimensions of RuneLite's rendered frame when the PNG fits. Each submission can be up to 4 MiB, with 16 KiB reserved from the per-image limit for the observation and multipart framing. Larger PNGs are resized to fit.

In RuneLite's **StreamRS** plugin settings, **Chat in screenshots** defaults to **Hide Split PMs**. You can also choose **Show All** or **Hide All**. The setting belongs to your RuneLite profile. Like Dink, StreamRS hides the selected chat widgets for the next frame and restores them after capture. RuneLite supplies the rendered frame, including in Stretched Mode. If a capture is omitted, the fixture logs `StreamRS screenshot omitted` with the reason and sends the observation alone. [Dink capture implementation](https://github.com/pajlads/DinkPlugin/blob/master/src/main/java/dinkplugin/util/Utils.java#L311-L324)

The Beta fixture also exercises screenshot eligibility for selected NPC deaths and first acquisitions.
