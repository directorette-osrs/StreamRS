# StreamRS RuneLite Plugin Technical Requirements

StreamRS is a read-only, remotely configurable filter for RuneLite gameplay events. The server selects supported events, predicates, and output fields. For eligible matches, it can request a built-in action such as capturing a screenshot. StreamRS posts matching observations and available evidence to the configured webhook URL approved by the player. The receiving application owns debouncing, correlation, scoring, and onward notifications such as Discord messages. A local HTTP fixture supplies config, records requests, and returns test responses. Each milestone is verified against a named RuneLite client version.

## Bingo servers and webhook reporting

- The organizer's bingo server provides an event URL and publishes the event's webhook filters. Each rule has an organizer-defined ID and selects a supported event, predicates on documented fields, fields for the outgoing JSON, and compatible evidence actions. The organizer may choose the JSON field names and nesting within client limits. Values come from documented fields read by the client or from built-in evidence actions.
- The organizer can add or change rules mid-event on the same installed build. StreamRS validates config and evaluates its filters locally before sending matching observations to the approved webhook endpoint. The server owns tile definitions, encounter detection, pricing, and scoring. It can also use matches for announcements independent of tile scoring.
- The bingo server can post selected milestones, drops, or tile completions to Discord and include approved evidence when the event calls for it. The server manages the announcement destinations and content. Describe any intended Discord audience and what player information or evidence will appear there during event setup.

### Remote observation rules

Review the catalog as a reusable protocol. Agree with a RuneLite Plugin Hub reviewer on the catalog the build may expose, including any restrictions on combinations of events, predicates, and attachments. Expose exactly the agreed options and document the fields organizers can test and send, the supported comparisons, and the built-in evidence actions permitted for each event type. The organizer chooses which rules to deploy. The plugin validates and executes them within the player's approved scope and the client's capture and delivery limits. An event type can expose a change in state, such as the previous and current values of a count, so organizers can describe a threshold crossing with the same fields they use for a simple comparison. Assess the full catalog and delivery limits with every eligible rule enabled.

The organizer serves a JSON configuration containing a set of rules. Each rule has four parts in addition to its organizer-defined ID.

| Part | Purpose |
| --- | --- |
| Event | Select the documented event type to observe. |
| Conditions | Test exposed event fields. StreamRS evaluates the conditions locally on each applicable observation. |
| Output | Choose the exposed fields to send on a match and give them names and nesting in the outgoing payload. |
| Evidence | Request built-in attachments compatible with the event, subject to the player's approval and the client's capture limits. |
| Permission reason | Explain why this individual rule needs the permissions implied by its event, output, and evidence. The plugin derives the required categories from the validated rule; this text cannot add, remove, or redefine permissions. |

On a match, StreamRS sends the event type, observation ID, and matching rule IDs with the selected payload and any available evidence. It sends the observation on its own if a requested attachment is unavailable. The server maps rule IDs to its tile definitions, decides how to score the observation, and can return progress or evidence status for the sidebar.

Organizers can reuse event types and comparisons for new ideas by publishing a config update to the same installed build within the player's approved scope. Exposing a new source or field may require a plugin update and review.

Follow-up design work will define the formal rule grammar, how validated rules become filter objects, the exact event, field, predicate and attachment combinations, the size and depth limits for outgoing JSON, and a bounded plain-text `permissionReason` field on each rule. Show each rule's reason in its tooltip or detail view next to the permission categories derived by the plugin.

## Client safety and Plugin Hub review

Use gameplay state exposed by RuneLite about the local participant as the starting point for the catalog. Ask the Plugin Hub to review the full range of data the build can collect and export, including categories a server can activate later. Evaluate what the recipient can learn with every eligible rule enabled, including the fields sent, how often evidence arrives, and what a match or its timing reveals. The Plugin Hub evaluates the amount and frequency of export and separately restricts crowdsourcing data about other players. [RuneLite Plugin Hub rules](https://github.com/runelite/runelite/wiki/Rejected-or-Rolled-Back-Features)

Remote config selects from a compiled catalog of RuneLite event classes, JSON fields, filter operators, and evidence actions. For each event type, publish which fields rules may test, which fields observations may send, and which predicates may request each compatible evidence action. Keys select Java implementations included in the reviewed build. Reject configs containing unknown keys, unsupported fields, combinations of events, predicates, and actions outside the catalog, or filter definitions above the client’s published size and complexity limits. Apply the same validation and local approval checks to configs fetched from the event URL and replacements received in upload responses. Keep the last valid active config for the approved event when a replacement fails validation. Observation and capture handlers treat gameplay state as read-only. Screenshot capture can temporarily hide local chat widgets for the next frame to honor the player's visibility choice. Handlers expose no input injection, menu actions, game-state mutation, overlays, or in-game guidance. All evidence goes through one outbound uploader. [Jagex third-party client guidelines](https://secure.runescape.com/m=news/third-party-client-guidelines?oldschool=1)

### Screenshot eligibility

Agree with a RuneLite Plugin Hub reviewer on which events and predicates may request a screenshot and what capture limits apply. Assess the receiver's feed with every eligible rule enabled at once. Compare a configured item's count crossing a threshold with a predicate that matches every inventory update while the count meets the threshold. For combat triggers such as coming under attack, review eligibility for observation delivery and screenshot attachments separately. An observation without an image can still reveal combat timing.

Expose exactly the agreed screenshot options. Enforce eligibility during config validation and apply the capture budget before requesting a frame. The player chooses **Show All**, **Hide Split PMs** (default), or **Hide All** in the StreamRS plugin settings. **Hide Split PMs** hides private messages shown outside the chat box. **Hide All** hides the chat box and split private messages. Event configs may request an eligible screenshot. Only the player controls chat visibility. Send the eligible observation on its own if the selected visibility cannot be applied.

### User authorization and data scope

- Put category permission toggles in RuneLite's Plugin Settings, organized and described in the style of Dink's settings. These are local player choices and are never imported, overridden, or changed by a config URL or server response. Keep the event URL in StreamRS event setup. Loading an event URL with selected categories is the player's authorization to bind those categories to that RuneScape account, event ID, and exact approved upload destination; do not require a second repetitive confirmation dialog. A different account, event, or destination requires the player to load and authorize that binding. Keep the existing seven-day default expiry and explicit renewal.
- A rule's required categories are derived from its event source, selected output fields, and evidence actions. Each rule includes a bounded plain-text `permissionReason` explaining why those requirements are needed for the event's purpose. Display the plugin-derived category/data description separately from the organizer-authored reason. The reason is explanatory text only and cannot broaden the rule's actual data scope. Provide each rule's reason in a tooltip or detail view.
- A valid replacement may change rules without prompting when every resulting rule stays within the active binding's authorized categories. If a replacement introduces one or more rules requiring an unauthorized category, retain the current active config and stage the candidate. Show one persistent sidebar notice grouped by newly requested category, not one notice per rule; include the number of affected rules. Send at most one chat notification for that config update. Let the player inspect affected rules and their individual `permissionReason` tooltips. Enabling a requested category in Plugin Settings is the explicit local choice; then activate the pending config automatically and confirm it. Until enabled, rules requiring that category remain inactive and the current authorized config continues running. If multiple filters need the same category, group them in the same notice. A new receiver or destination still requires loading and authorizing the new binding.
- Disclose that the approved event server receives the initial permission state of each offered category and a notice for every subsequent local category permission change. Each notice identifies the changed category and whether sharing for it is now allowed or blocked. Apply local permission changes immediately and send notices in change order through the shared uploader, subject to the event authorization and its delivery limits. The server can use this state to identify tiles that cannot be verified with the available evidence.
- Bind each authorization and expiry to the RuneScape account, event, and approved destination. Wait until the active account is known before starting capture or uploads. On logout or account change, stop capture and cancel pending uploads for the departing account. Resume delivery of its queued data only when that account is active again and its authorization still covers the destination and queued data. Require the player to load and authorize an event if the active account has no valid binding for it. Reuse a returning account's existing valid binding. Keep the account identifier used for this local check on the client.
- Default to seven days of sharing from local approval. Show the exact expiration date and time, and let the player choose a duration or explicitly extend it in the sidebar. Persist the expiry across RuneLite restarts. Remote config cannot extend it. At expiry, stop capture and new uploads, including heartbeats and retries, and discard queued evidence. Prompt the player to renew in the sidebar. A dismissed prompt leaves sharing off.
- Send uploads only over HTTPS to the locally approved endpoint. Reject upload redirects. Permit plain HTTP only for the loopback test fixture in development builds. Disabling uploads cancels pending work and discards queued evidence. Evidence queued for one destination cannot be sent to another.
- Export only the documented evidence fields for the local participant and supported gameplay events. Keep chat matches limited to supported game-message categories, omit chat metadata and unmatched message text, and use explicit captures. Limit screenshots to the game frame and honor the player's screenshot chat setting before upload. Disclose that the game frame can contain visible chat, names, or other in-game context. Config cannot enable player-chat forwarding, bank dumps, other players’ inventory or gear, or continuous position and frame exports.

**Event setup disclosure for the full event catalog.** Show the destination, account, event, selected local categories, expiry, and concise access to the exact fields and limits before the player loads an event. Show only categories the installed build supports.

> **Load this event?**
>
> StreamRS will use your selected settings to share data with **[upload destination]** for **[event]**, on **[RuneScape account]**. Depending on the categories you enabled, rules may send matched game messages, loot, NPC hits and deaths, skilling and XP updates, region changes, equipment and inventory changes, and game screenshots. It also sends session and plugin status information.
>
> The event can change its filters within the categories you enabled. Each filter explains why it needs its data categories. New filters that need a category you have not enabled stay inactive until you enable it in Plugin Settings. The server receives your category choices and a notice each time you change one. Sharing ends on **[date and time]** unless you extend it. You can stop sharing at any time.
>
> The plugin can temporarily store unsent data, including approved screenshots, on this device. It can send that data after RuneLite restarts while this account is active and has valid approval for this server.

Provide **View exact fields and upload limits**, category toggles in Plugin Settings, and a clear **Load event** action that applies the selected categories to the displayed account, event, and receiver binding. Do not let remote config override these local settings.

### Client limits and batching

Use these provisional ceilings when testing the plugin. Assess the actual feed under the broadest valid config for Plugin Hub review before setting release limits. The limits apply across all configured rules and destinations per running RuneLite client. Config refreshes, nonce changes, world hops, and plugin toggles within that client process do not refill or reset the rolling windows. Remote config may narrow the scope within these ceilings.

| Limit | Initial ceiling |
| --- | --- |
| Observations admitted to the uploader | 180 per rolling minute |
| Submission attempts, including retries and heartbeats | 60 per rolling minute |
| Screenshot capture and upload | 2 per rolling minute and 20 per rolling hour, at most 4 MiB minus 16 KiB per encoded image |
| Outbound submission payload bytes, including images, multipart overhead, retries, and heartbeats | 16 MiB per rolling hour |
| Single submission | 4 MiB of serialized body and 64 messages |

Evaluate matching rules together for each incoming event. Emit one observation with the matching rule IDs and the union of permitted actions. Execute each action at most once for that observation. Apply observation and screenshot limits before capturing evidence. Batch matching observations and available evidence across event types for up to five seconds. Preserve each observation's ID and capture order through batching and retries. Include as many queued observations as fit in each submission within the request and byte limits. Use a bounded queue and preserve it across restarts as described in [durable delivery](#b-3-durable-delivery). If a limit prevents capture or delivery, expose a local count of dropped observations or omitted attachments and report that count on the next allowed submission or heartbeat, without including discarded evidence.

Assess these ceilings with every eligible rule enabled. For example, a message that reports only a rule ID can still reveal that an inventory threshold was crossed. Use stricter limits for a particular event type if the combined payloads or their timing expose too much of the player's activity at the proposed ceilings.

## MVP

| ID | Requirement | Acceptance |
| --- | --- | --- |
| MVP-1 | Provide RuneLite Plugin Settings category toggles and a sidebar event URL control. Fetch JSON when the player enters or changes the URL and on startup with a configured URL. Treat loading the URL with the selected local categories as authorization for the current account, event, and exact receiver binding; do not require a second repetitive consent dialog. Use one validation and activation path for URL fetches and future response-delivered configs. Apply an in-scope replacement as a unit. Keep a replacement requiring an unauthorized category pending while the current config runs. | A fresh install has a blank URL and all sharing off. Enter an event URL with selected categories and verify the event setup identifies the account, event, receiver, and scope before enabling uploads. Change the URL and verify the new binding requires a deliberate Load event action. Return malformed JSON and verify the previous valid filters still work. Return an in-scope replacement and verify it activates without prompting. Return a replacement requiring an unselected category and verify it stays pending. |
| MVP-2 | Subscribe to `net.runelite.api.events.ChatMessage`. Accept `ChatMessageType.GAMEMESSAGE` and `ChatMessageType.SPAM`. Match configured filters against normalized `getMessage()` text. Submit the rule ID, message type, and any configured captures. | On one plugin build, load two configs that match different game messages and emit different supported fields. The fixture receives the configured matches and receives zero events for unrelated text or the same text typed into player chat. |
| MVP-3 | When a matching rule requests a screenshot and screenshot uploads are enabled, schedule capture through `net.runelite.client.ui.DrawManager.requestNextFrameListener(Consumer<Image>)`. Apply the player's screenshot chat setting and attach the game frame to the same observation. Encode and upload off the game and render threads. | A live match produces one observation with a decodable image of the relevant game frame. Verify the default and all three visibility modes with ordinary chat and split private messages visible. Verify that a server config cannot change the player's setting. Disabled screenshots or a frame that cannot honor the setting produce the observation alone. |
| MVP-4 | Exercise config-driven forwarding with the local fixture acting as config publisher and webhook receiver. Serve a different filter and reload the config on the same plugin build. | The recorder receives an observation with the configured rule ID and selected fields for an eligible match under each config. After the reload, an input that matches only the old filter produces zero new observations. |

**Permission notice acceptance.** Load an event with selected categories and verify that the fixture receives the initial category permissions. Block an allowed category, then allow it again. Verify that the fixture receives both changes in order with the category and new state, and that the plugin suppresses that category's evidence while blocked. Return a replacement adding nine filters that require the same unselected category. Verify one persistent notice naming the category and nine filters, at most one chat notification, and individual filter reasons available in tooltips/details. Verify that the previous config stays active, the new filters remain inactive, and enabling the category in Plugin Settings activates the pending config and sends a bounded activation receipt. Verify organizer-authored reasons cannot change the plugin-derived permission requirements.

**Account authorization acceptance.** Load an event on one account and switch to an account without a binding for the same event. Verify that the fixture receives no uploads from the second account until the player loads and authorizes that binding, and no queued evidence from the first account after the switch. Return to the first account and verify that its own binding and expiry apply. Verify local category settings are never changed by a remote config or URL response.

RuneLite’s `ChatMessage` exposes the category and message text. Its Screenshot plugin uses `DrawManager` to capture a frame. [ChatMessage source](https://github.com/runelite/runelite/blob/master/runelite-api/src/main/java/net/runelite/api/events/ChatMessage.java) · [ScreenshotPlugin source](https://github.com/runelite/runelite/blob/master/runelite-client/src/main/java/net/runelite/client/plugins/screenshot/ScreenshotPlugin.java) · [DrawManager source](https://github.com/runelite/runelite/blob/master/runelite-client/src/main/java/net/runelite/client/ui/DrawManager.java)

## Alpha

Use RuneLite’s existing `EventBus` for every subscription. It dispatches by exact Java class and supports registration by class. Config selects from event classes compiled into the plugin, supplies predicates on documented fields, and chooses which observations to send. Serialize explicit JSON fields from each event and its context. Keep network work out of event callbacks. [EventBus source](https://github.com/runelite/runelite/blob/master/runelite-client/src/main/java/net/runelite/client/eventbus/EventBus.java)

Apply the configured predicates within the catalog's source boundaries, player consent, and shared limits. Evaluate each eligible source event independently and preserve repeated matches as separate observations. The receiver decides whether observations represent the same drop, action, or milestone. Keep adapter state for documented fields that require it, such as the previous XP, item count, or region. Session changes and baseline availability govern those fields. Delivery backoff and pauses govern sending.

### A-1 Item drops

Subscribe to `net.runelite.client.events.NpcLootReceived` for the initial NPC ground-loot path. RuneLite’s `LootManager` publishes it when it finds associated item stacks. Read `getNpc()` and `getItems()`, and submit the NPC ID plus item IDs and quantities from the stacks. Test the initial path with RuneLite’s Loot Tracker plugin disabled. [LootManager source](https://github.com/runelite/runelite/blob/master/runelite-client/src/main/java/net/runelite/client/game/LootManager.java) · [NpcLootReceived API](https://static.runelite.net/runelite-client/apidocs/net/runelite/client/events/NpcLootReceived.html)

Subscribe directly to `net.runelite.client.events.ServerNpcLoot` for script-reported NPC loot. Get the NPC ID from `getComposition()` and copy the item IDs and quantities from `getItems()`. Both loot sources use the `loot` category and selectable rules in the development catalog. RuneLite can emit `ServerNpcLoot` for pickpockets. Evaluate each loot callback using its own fields and the configured rule. The receiver handles source overlap, repeated drops, and how either signal affects scoring. [ServerNpcLoot source](https://github.com/runelite/runelite/blob/master/runelite-client/src/main/java/net/runelite/client/events/ServerNpcLoot.java) · [LootTrackerPlugin source](https://github.com/runelite/runelite/blob/master/runelite-client/src/main/java/net/runelite/client/plugins/loottracker/LootTrackerPlugin.java)

**Acceptance.** A known supported drop for each source forwards the observed NPC ID, item IDs, and quantities. Two identical matching callbacks produce two observations with distinct IDs, including when the plugin has observed zero hits on that NPC. Disabling the category, removing the source rule, or filtering out the NPC produces no loot observation for the same input.

### A-2 NPC combat and death observations

Propose live delivery of local hit observations and matching NPC deaths through the shared uploader and its batching limits. Include the exact fields, timing, and maximum cadence in Plugin Hub review. If reviewers flag a signal or delivery rate, address that specific objection when adjusting the catalog or client limits.

| RuneLite event | Filterable JSON fields |
| --- | --- |
| `net.runelite.api.events.HitsplatApplied` | Read `getActor()` and `getHitsplat()`. For NPC targets, expose NPC ID, NPC index, world-view ID, hitsplat type, amount, and the result of `Hitsplat.isMine()`. |
| `net.runelite.api.events.ActorDeath` | Read `getActor()`. For NPC actors, expose NPC ID, NPC index, and world-view ID. Run any matching config rule independently of previous hits. |

Include the current world, a session identifier renewed after login or world hop, a per-session event sequence, `Client.getTickCount()`, and observation ID on both event payloads. Use `NPC.getId()`, `NPC.getIndex()`, and `Actor.getWorldView().getId()` for NPC context. NPC indices identify client cache slots, so the receiver should use world, view, session, and ordering context when relating observations. [HitsplatApplied API](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/events/HitsplatApplied.html) · [ActorDeath API](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/events/ActorDeath.html) · [NPC API](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/NPC.html) · [WorldView API](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/WorldView.html) · [Client API](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/Client.html)

**Acceptance.** With a rule for positive local hits on one NPC ID, emit each matching hitsplat within the client limits, including repeated hits on the same NPC. With an independent death rule for that ID, emit a matching `ActorDeath` even if the plugin observed no earlier hit. A nonmatching actor or hit emits zero observations for that rule. A world hop starts a new session for subsequent observations.

### A-3 Skilling actions

Begin with a Woodcutting success observation from `ChatMessage.getMessage()`. RuneLite’s Woodcutting plugin counts a cut when the received text matches its success pattern. Match the configured success text for yew logs and emit one observation per matching message. Use `StatChanged.getSkill()` and `getXp()` for XP observations if enabled. XP updates and animations alone are insufficient to count successful chops. [WoodcuttingPlugin source](https://github.com/runelite/runelite/blob/master/runelite-client/src/main/java/net/runelite/client/plugins/woodcutting/WoodcuttingPlugin.java) · [StatChanged API](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/events/StatChanged.html)

**Acceptance.** Compare a real yew-cutting session with a hand tally of success messages. Starting a chop, failing to harvest, and getting unrelated XP each produce zero yew actions. Record the observed message type and required OSRS notification settings.

### A-4 Region detection

Subscribe to `net.runelite.api.events.GameTick` and `GameStateChanged`. While logged in, sample the local player's world point and call `WorldPoint.getRegionID()`. For instanced areas, convert the local location through `WorldPoint.fromLocalInstance(Client, LocalPoint)` and report the template region ID with an instance flag. Emit one transition when the configured region changes. Establish an initial baseline on login or world hop. [GameTick and GameStateChanged API](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/events/package-summary.html) · [WorldPoint source](https://github.com/runelite/runelite/blob/master/runelite-api/src/main/java/net/runelite/api/coords/WorldPoint.java)

**Acceptance.** Crossing a region boundary emits one transition with the previous and current region IDs. Remaining in the region emits zero transitions. Verify the baseline after hopping and the template ID in a real instance.

## Beta

### B-1 Configurable evidence callbacks

For each incoming event, evaluate config predicates against its documented fields. Serialize a matching event once and run the union of approved built-in actions from its matching rules. A match with no actions can forward the event fields alone. Actions attach evidence to the originating observation ID. Copy equipment and inventory at event time and attach the requested next-frame screenshot to that same observation, even when capture completes asynchronously.

**Proposed fixture rules for testing evidence actions.** Final combinations depend on the scope agreed in Plugin Hub review. See [screenshot eligibility](#screenshot-eligibility).

| RuneLite event | Example config predicate | Evidence actions |
| --- | --- | --- |
| `HitsplatApplied` | NPC ID matches the configured boss, `isMine` is true, and `amount > 0`. | `SendEquippedItems` on each admitted match. The proposal excludes screenshots for hitsplats. |
| `ActorDeath` | NPC ID matches the configured boss. | `SendInventory`, `SendScreenshot`, and optionally `SendEquippedItems` or `Watermark`. |
| `ItemContainerChanged` | Optional rule where `getContainerId()` equals `InventoryID.WORN`. The client permits only the local worn container for this binding. | `SendEquippedItems` to record observed changes between hits. |

For a death-time gear check, the server can configure a single `ActorDeath` rule with `SendEquippedItems` as its sole evidence action. The plugin attaches the current worn equipment to each matching death observation and submits it through the shared uploader.

The service can relate the observations and decide whether they satisfy an under-2-million-GP rule. An equipment snapshot attached to a hit describes equipment when the client observed that hit. A hit that lands after a weapon swap may show different equipment from the attack that produced it.

- `SendEquippedItems` and `SendInventory` copy slot, item ID, and quantity from `Client.getItemContainer(int)` using `net.runelite.api.gameval.InventoryID.WORN` and `InventoryID.INV` respectively. Record an unavailable container distinctly from an empty container. [Client API](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/Client.html) · [InventoryID constants](https://github.com/runelite/runelite/blob/master/runelite-api/src/main/java/net/runelite/api/gameval/InventoryID.java) · [ItemContainerChanged source](https://github.com/runelite/runelite/blob/master/runelite-api/src/main/java/net/runelite/api/events/ItemContainerChanged.java)
- `SendScreenshot` uses MVP frame capture. `Watermark` applies the observation ID and capture time to the outgoing image.

**Inventory acquisition example for review.** A rule on the local player's inventory could match when a configured item's count goes from zero to at least one. Initialize the count from the current inventory and evaluate the transition on an actual inventory change. If the agreed catalog allows screenshots for that trigger and predicate, the rule can attach one game frame under the shared screenshot budget and the player's chat visibility setting. The fixture can use any item supported by the rule. Watchdog supports item-count change alerts and can request screenshot attachments through Dink. [Watchdog inventory alerts](https://github.com/adamk33n3r/runelite-watchdog/wiki/Inventory-Alert) · [Watchdog's Dink action](https://github.com/adamk33n3r/runelite-watchdog/wiki/Dink-Notification)

**Acceptance.** Exercise the agreed bindings and verify that changing the configured bindings changes the attachments on the same inputs. For the proposed examples, two matching hits with different equipped gear produce two JSON observations with their respective snapshots. A matching death produces its configured inventory and screenshot evidence even when replayed by itself. If screenshots are approved for inventory acquisition, replay an acquisition of the configured item, unrelated changes while it remains present, and a later reacquisition after its count returns to zero. The two acquisitions each request one screenshot when budget is available. Unrelated changes and initializing the rule with the item already present produce zero screenshot requests. Repeat with the image budget exhausted and verify the acquisition observation still arrives without the image.

### B-2 Heartbeats and response-delivered config

- Send a periodic heartbeat while the plugin is active. Include plugin version and the active `configNonce`.
- Inspect **every submission response** for an optional replacement config. Each supplied config includes an opaque random nonce. Validate through the MVP config path and atomically activate the config and nonce once its upload scope is locally authorized. Every subsequent submission and heartbeat echoes the active `configNonce`.
- A response with no replacement, an invalid replacement, or the already active nonce leaves the config as it is. If requests overlap, a response to a request sent under a superseded nonce cannot overwrite the active config. Compare nonce values for equality.

**Acceptance.** Return a replacement config on an ordinary fixture submission that activates a previously unused but approved category. Verify it takes effect without prompting, and the next submission and heartbeat echo its nonce. Test absent, repeated, invalid, and out-of-order replacements. A replacement that requests a category outside the approved scope stays pending until locally approved, and the active config and nonce remain in use while authorization is valid.

### B-3 Durable delivery

Persist queued observations, available evidence, and permission notices in a bounded local queue so the uploader can resume delivery after RuneLite restarts. Keep each queued message until the server acknowledges it or sharing permissions or queue limits require its removal. Resume delivery within the shared client limits only when the originating RuneScape account is active and sharing is still authorized for the original destination and the data being sent. Purge affected queued data when a sharing category is blocked. Purge the event's remaining queue when sharing is disabled or expires, including when the plugin detects expiry on startup.

Give every outbound message a UTC timestamp when it is created, including each observation, permission notice, heartbeat, and submission. Use the original capture time for gameplay observations. Preserve the original timestamp and stable message ID through retries and rebatching so the receiver can tell when each message originated and process it once. Keep replayed observations in capture order and permission notices in change order.

**Acceptance.** Make the fixture unavailable, queue an observation with evidence, and restart RuneLite. Restore the endpoint and verify that delivery waits for the originating account and valid approval, then sends the queued observation with its original ID, timestamp, and evidence. Repeat with a lost acknowledgment and verify that the replay preserves the message ID, timestamp, and evidence and that the fixture acknowledges the replay as a duplicate. Verify that permission notices and heartbeats carry timestamps and that expired approvals, disabled sharing, blocked categories, and destination changes prevent replay of the affected data.

## Release candidate

### RC-1 Configurable reporting callbacks

Implement a small library of built-in reporting callbacks that organizers can attach to event filter rules. Run each callback after its rule matches and the event category passes the player's sharing checks. Use the same uploader, approval checks, queue, and delivery limits as ordinary observations.

| Callback | Behavior |
| --- | --- |
| `Webhook` | Takes a URL and a JSON object template. Populate the template from documented, exportable fields in the serialized event, preserving JSON types and allowing configured field names and nesting within the existing projection limits. The URL must match the exact endpoint approved by the player. |
| `Count` | Counts eligible rule matches in configurable, bounded time windows. |
| `Sum` | Totals one eligible numeric field per window. For example, sum `xp_delta` to report XP gained over 15 minutes. |
| `Max` | Reports the highest observed value of an eligible numeric field per window. For example, report the highest `amount` among the player's matching hits on a configured NPC. |
| `Distinct` | Reports the unique values observed for an eligible field in each window. For example, summarize the region IDs observed by a matching region-transition rule. Cap the number of tracked values and document how the summary signals that the cap was exceeded. |

Validate each aggregate's field selection against the event catalog. Keep aggregates scoped to the approved account, event, destination, and rule definition. Accumulate before upload admission and send one summary with the rule ID and window bounds for each window with a contribution. An aggregate-only rule sends zero per-match observations or evidence. Define and document how open windows are handled across config changes and restarts. Apply category blocks, sharing disablement, and expiry to pending aggregates. Once a summary is queued, preserve its message ID, window, and value through retries.

**Acceptance.** Use the fixture to verify that a matching event produces the configured JSON at the approved URL and that a callback with an unapproved URL is rejected. Replay frequent matches with varying numeric values, duplicate values, unrelated events, and a blocked category across multiple windows. Confirm the expected counts, sums, maxima, and distinct values even when match volume exceeds the per-observation admission limit. Exceed the `Distinct` cap and verify the summary reports that it is incomplete. Reject fields that are ineligible for the selected aggregate. Verify identical replay after a lost acknowledgment, isolation across rule changes and account switches, and suppression after revocation.

### RC-2 Config activation receipts

Report the outcome of a replacement config to the already approved endpoint through the shared uploader. Report when the replacement became active, is pending local approval, or was rejected. Include the candidate `configNonce` when readable, the active `configNonce`, and a documented reason code where applicable. Queue the receipt when the outcome is known, even if no gameplay rules match. Report the updated outcome if a pending replacement later becomes active. Bound repeated responses so receiving the same replacement again does not create a receipt loop.

**Acceptance.** With no matching gameplay events, return an in-scope replacement, an invalid replacement, and a replacement pending local approval. Verify the fixture can identify the outcome and active nonce in each case. Approve the pending replacement locally and verify that the activation receipt identifies it as active. Repeat an already processed response and verify that receipt traffic stays bounded.

### RC-3 Config authoring reference manual

Generate a versioned reference manual for the exact release candidate so an organizer or agent can turn a gameplay goal into a valid config. Use the shipped catalog and validator as the source of truth. Identify the build, config schema version, and catalog version covered by the manual.

- List every filterable event by its exact config key. Explain when it fires, its sharing category, and which reporting callbacks and evidence actions it accepts. Include any predicate, consent, or limit that affects whether an action can run.
- For every event, list the exact names and JSON types of all fields available to filters or the `Webhook` JSON template. Describe when fields are missing or nullable, their units, and the shape of nested objects and arrays. Identify whether each field can be filtered on, projected into JSON, or both. Link ID fields to the corresponding wiki or authoritative value reference for the exact namespace, such as the NPC ID reference for `npc_id`.
- Document the exact filter syntax by field type and the operators each field accepts. Cover case-sensitive equality, case-insensitive string matching, and regex matching with its syntax, normalization, and limits. For integer fields, show the supported comparison keys, including `eq`, `ne`, `gt`, `gte`, `lt`, and `lte` where allowed. Explain typed operands, missing-field behavior, and how multiple clauses combine.
- For each field, show exactly which aggregates can accept it. Include `Sum`, `Max`, `Distinct`, and `Min` if the shipped catalog exposes it, with unsupported combinations clearly identified. Explain that `Count` counts rule matches. Document callback parameters, window and output semantics, and size or cardinality bounds.
- Provide complete, validator-checked JSON configs and expected output. Include a nested webhook template that preserves field types, examples of string and integer predicates, a windowed aggregate, and the receipt a server sees after activating a replacement.

**Acceptance.** Check the manual against the exact build's event catalog and validator. Use the manual alone to write a config for a sample gameplay goal, run it through the fixture, and compare the recorded output with the documented shape and values. Verify the manual identifies examples of unsupported operators, fields, and callback combinations that the validator rejects.

### Clean-install verification and review

Verify MVP through Beta against a fresh installation of the named RuneLite version. Record the exact events, NPCs and activities tested, observed game message types, and OSRS settings used in the tests. Exercise plugin disable and re-enable, world hop, client restart, an unavailable endpoint, and malformed config responses. Confirm Plugin Settings category choices and event setup disclose the exact binding and scope on first setup and URL changes, and that an expired authorization survives restart and prevents capture and uploads until local renewal. Confirm subscriptions and heartbeats stop when the plugin is disabled.

Use the fixture to supply configs, record webhook requests, and return protocol responses. Change a filter mid-event through a response-delivered config within the existing approval. After activation, exercise an input that matched only the old filter and one that matches the new filter. Verify that the first produces zero new observations and that the second reaches the approved endpoint with the configured rule ID, selected fields, any available authorized evidence requested by the rule, and the replacement config nonce in its submission. Tile scoring and announcements are the consumer's responsibility.

Use the same config update path to add and then remove `SendScreenshot` on an eligible rule within the player's approved scope. Replay the same matching input before and after each activation. With capture budget available, the match requests a screenshot only while the action is configured. Verify that each match still produces its observation and that the player's chat visibility setting governs capture.

Use a fixture that returns the broadest accepted config, overlapping rules, and repeated config replacements while replaying events above the limits. Verify that duplicate rules request one capture per event, limits hold across retries and config changes, and skipped evidence is reported. Confirm that a new destination receives no evidence before local approval and that the plugin rejects upload redirects. Verify that config validation accepts the agreed combinations of events, predicates, and actions and rejects combinations outside the agreed catalog. Inspect the feed from the receiver's point of view. Record observation and request rates, screenshot counts, payload bytes, and what the receiver can infer from match patterns and arrival timing, including whether the combined feed reconstructs inventory or other gameplay state at high frequency.

Prepare Plugin Hub review materials that show the maximum scope of collection and export in the submitted build. Include the config authoring reference with per-rule permission reasons, Plugin Settings and event setup screens, scope a server may activate after the player's local category choices, grouped pending-permission notice and filter tooltips, and how the plugin validates replacement configs. Compare the feed a receiver sees under a representative workload with the feed under the broadest accepted config, including information revealed by combined payloads and timing. The candidate is ready when the plugin-only acceptance tests pass and the reference manual and review materials describe the shipped behavior. [Plugin Hub submission and review](https://github.com/runelite/plugin-hub)
