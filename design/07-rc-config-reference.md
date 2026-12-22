# StreamRS 0.3.0-rc.1 config reference

StreamRS **0.3.0-rc.3** targets RuneLite **1.13.10**. [Catalog 2](catalog-v2.json) enables all eleven observation types over HTTPS. Changing catalog versions requires separate local consent, even for the same event, account and URLs. Approval replaces the old delivery queue. Version 1 accepts the original nine events. Either version may request evidence, subject to local approval. Screenshots require HTTPS delivery (schema 1).

## Config document

Serve one UTF-8 JSON object at the event config URL. The 64 KiB limit applies to the entire document. All seven top-level keys are required. Unknown or duplicate keys, malformed JSON, and nesting deeper than 16 levels are rejected.

| Key | Value |
| --- | --- |
| `schemaVersion`, `catalogVersion` | Use schema 1 for HTTP or [schema 2 for WebSockets](live.md) and catalog 2. Legacy catalog 1 is also accepted. |
| `eventId`, `configNonce` | Strings matching `[A-Za-z0-9][A-Za-z0-9._-]{0,63}`. Keep `eventId` stable for the event. Issue a new `configNonce` for each changed config. |
| `uploadUrl` | Approved submission endpoint, at most 2,048 UTF-8 bytes. Use HTTPS (schema 1) or WSS (schema 2). Only the test launcher, which is not part of the plugin, accepts literal loopback HTTP or WS (`127.0.0.1` or `[::1]`). Credentials and fragments are rejected. The client lowercases the HTTPS host, removes the default port, and uses `/` for an empty path. It rejects URLs the HTTP client would further rewrite. Path and query are part of the approved destination. |
| `offeredCategories` | One or more distinct supported category keys from the event catalog. Each rule's category and each requested evidence category must be offered here. |
| `rules` | Array of 0–64 rules with distinct `id` values. Each `event` key allows up to 16 rules, counting Webhook and aggregate rules together. An empty array enables maintenance traffic within valid approval and pauses gameplay reports. |

Each rule requires `id`, `event` and `where`. The `id` obeys the same token syntax as `eventId`. Choose one of `callback` or its Webhook shorthand `output`. A Webhook rule may include `evidence`. Config field names and template member names match `[a-z][a-z0-9_]{0,31}`.

The player approves the config selection, event and endpoint for their RuneScape account. The player can block categories individually. Any expanded category or full-container scope and any change to event or receiver require local review. The selected config URL can supply a replacement on refresh, and an approved receiver can send one as part of a submission acknowledgment. [Consent and review details](08-rc-review.md) · [Base consumer protocol](03-consumer-integration-contract.md)

## Predicates

Put 1–8 clauses in `where`. Each uses `{"field":"field_name","op":"operator","value":operand}`. All clauses must match for the rule to run. A missing field makes the clause fail, including `ne`. JSON strings, exact signed 32-bit integer values, and booleans must use their matching JSON types.

| Field type | Operators | Operand and behavior |
| --- | --- | --- |
| Integer | `eq`, `ne`, `gt`, `gte`, `lt`, `lte` | JSON integer. Use `{"field":"amount","op":"gt","value":0}` for a positive hitsplat. |
| ID lists | `in` on `item_id`, `npc_id`, `varbit_id`, `varplayer_id`, `from_region_id`, `to_region_id` | JSON array of 1–64 positive integers; the field must equal one of them. It counts as one clause and is ANDed with the others. On loot events, item and quantity clauses must match the same stack. Evidence that needs one exact NPC or item still requires `eq`. Use `{"field":"item_id","op":"in","value":[12007,12885]}` instead of one rule per item. |
| Boolean | `eq`, `ne` | JSON `true` or `false`. Use `{"field":"instanced","op":"ne","value":true}` for an overworld transition. |
| Filterable string | `eq`, `ne`, `ieq` | JSON string up to 256 UTF-8 bytes. `eq` and `ne` are case-sensitive. `ieq` compares without regard to case. `message_type` accepts `GAMEMESSAGE` and `SPAM`, either capitalized as shown or in any casing with `ieq`. |
| `game_message.text` | Same string operators plus `matches` | `matches` takes a nonempty RE2/J pattern at most 256 UTF-8 bytes and 4,096 compiled instructions. It must match the complete normalized message. Matching is case-sensitive by default; use `(?i)` to make a pattern case-insensitive. Lookaround and backreferences are rejected. Escape backslashes in JSON, such as `"\\."` for the regex `\.`. [RE2 syntax](https://github.com/google/re2/wiki/Syntax) |
| Capture fields | Catalog 2 uses the captured type's operators | Declare captures on a text regex in the same rule. Capture comparisons run after extraction regardless of clause order. |
| Loot stacks | Catalog 2 integer operators on `item_id` and `quantity` | One stack must satisfy all stack conditions. Even `ne` requires a matching stack. These fields are filter-only. NPC loot projects the entire array. Activity loot projects only the stacks satisfying every stack condition. |

Catalog 2 also permits full-string `matches` on `source`, `skill`, `message_type` and captured `item_kind`. Only `text` can define captures. The [Fishing example](../fixtures/fishing-loot.json) demonstrates all three additions to the predicate language. For HTTPS, change its upload URL to your approved destination.

Game-message rules require a positive predicate on `text` using `eq`, `ieq`, or `matches`. The adapter accepts RuneLite `GAMEMESSAGE` and `SPAM`, strips recognized color, shadow, underline, strikethrough, transparency, and image tags, collapses whitespace and trims the result. The source message is capped at 2,048 UTF-8 bytes and normalized text at 512 bytes. Catalog 2 accepts any nonempty normalized message from those sources. Catalog 1 admits the case-sensitive English log-success forms `You get some … logs.` and `You get an … log.` including an unqualified log name and singular/plural variants in the allowlist, plus `You've been awarded N Anima-infused bark.` with one to seven decimal digits. The config operand is used as written. [RuneLite chat types](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/ChatMessageType.html)

On `matches` for `text`, optionally supply `"captures":{"quantity":1,"item_kind":2}` with the actual numbered groups the pattern defines. Group indices are 1–16 and may not exceed the pattern's group count. Each capture key can be defined once per rule. `quantity` takes 1–1,000,000 as a decimal integer without leading zeros. `item_kind` accepts `oak`, `willow`, `teak`, `maple`, `mahogany`, `yew`, `magic`, `arctic pine`, `redwood`, `juniper`, `achey`, or `hollow` as written. An absent group or invalid capture causes the rule to miss.

## Events and fields

Every live event below accepts all five callback types subject to the field eligibility table. `Count` needs only an eligible rule match. An exportable integer supports `Sum`, `Max` and `Distinct`. An exportable string or boolean supports `Distinct`. An exportable array can only be used by `Webhook`. A filter-only field supports no field-taking callback. `Min` is unavailable.

| Event key | Category | When emitted | Webhook evidence |
| --- | --- | --- | --- |
| `game_message` | `game_messages` | A game or spam message passes normalization and the catalog restrictions. | `screenshot`, optionally `watermark`. |
| `npc_ground_loot` | `loot` | A RuneLite NPC ground-loot notification reports 1–32 item stacks. | None. |
| `activity_loot` | `activity_loot` | Catalog 2 only. Loot Tracker emits a supported activity reward with 1–32 stacks. | None. |
| `server_npc_loot` | `loot` | A script-reported RuneLite NPC loot notification reports 1–32 stacks. Covers some loot delivered directly to the player, including eligible pickpockets. | None. |
| `npc_hit` | `combat` | RuneLite applies a hitsplat to an NPC and marks it as belonging to the local player. | `equipment` with a positive `npc_id eq` selector, `is_mine eq true`, and a predicate that requires positive `amount`. |
| `actor_death` | `combat` | An NPC dies while targeting the local player or while the player targets that NPC. Independent of prior hits. | `equipment`, `inventory` or `screenshot` with a positive `npc_id eq` selector. `watermark` requires `screenshot`. |
| `skill_xp` | `xp` | The local skill's XP increases after an initial baseline. The `OVERALL` entry is excluded. | None. |
| `varplayer_changed` | `varplayers` | Each raw RuneLite `VarbitChanged` callback with a nonnegative varp ID, no varbit ID and a signed 32-bit value. Includes the first matching update. Filter by ID to limit traffic. | None. |
| `varbit_changed` | `varbits` | Each RuneLite `VarbitChanged` callback with a nonnegative varbit ID and a signed 32-bit value, including the first matching update. Excludes varp-only updates. Filter by ID to limit traffic. | None. |
| `region_transition` | `location` | Tick sampling detects a change of region ID or instance flag after a baseline. | None. |
| `equipment_changed` | `equipment` | A local worn-container update changes an item's total quantity versus the last sample. One event per changed item ID after a baseline. | `equipment` with positive `item_id eq`. |
| `inventory_changed` | `inventory` | A local backpack update changes an item's total quantity versus the last sample. One event per changed item ID after a baseline. | `screenshot` with positive `item_id eq`, `count_before eq 0`, and a predicate that requires positive `count_after`. `watermark` requires `screenshot`. |

In the field table, **Filter** refers to predicate use and **Project** refers to `Webhook`, including `output` shorthand. No event field emits JSON null. A missing optional field is omitted when projected, including a nested parent that would otherwise be empty. The RuneLite adapters define the observed values; the validator checks the declared types and does not look up individual integer IDs.

| Events | Field | JSON type | Filter | Project | Field-taking aggregates | Values and availability |
| --- | --- | --- | --- | --- | --- | --- |
| `game_message` | `text` | string | Yes | No | None | Normalized text, restricted to the English allowlist in catalog 1. |
| `activity_loot` | `source` | string | Yes | Yes | `Distinct` | Canonical activity key listed below. |
| `game_message` | `message_type` | string | Yes | Yes | `Distinct` | `GAMEMESSAGE` or `SPAM`. [RuneLite chat types](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/ChatMessageType.html) |
| `game_message` | `quantity` | integer | V2 | Yes | `Sum`, `Max`, `Distinct` | Positive number captured by this rule, 1–1,000,000. Available when declared and successfully captured. |
| `game_message` | `item_kind` | string | V2 | Yes | `Distinct` | Captured log kind from the list above. Available when declared and successfully captured. |
| Both NPC loot events, `npc_hit`, `actor_death` | `npc_id` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | RuneLite NPC definition ID, for example cow variant 2793. Server loot reads it from the event's composition. [OSRS NPC IDs](https://oldschool.runescape.wiki/w/NPC_IDs) |
| All loot events | `items` | array of objects | No | Yes | None | 1–32 stacks in adapter order, each `{"itemId":1740,"quantity":1}`. `itemId` is an integer game item ID. `quantity` is an integer count for that stack. [RuneLite item ID constants](https://raw.githubusercontent.com/runelite/runelite/master/runelite-api/src/main/java/net/runelite/api/gameval/ItemID.java) |
| `npc_hit`, `actor_death` | `npc_index` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | NPC slot in the client's cached NPC array, which may be reused. [RuneLite NPC index](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/NPC.html#getIndex()) |
| `npc_hit`, `actor_death` | `world_view_id` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | RuneLite world-view ID if the NPC has a world view. Otherwise absent. [RuneLite world-view ID](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/WorldView.html#getId()) |
| `npc_hit`, `actor_death` | `world` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | Current OSRS world number. [RuneLite world number](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/Client.html#getWorld()) |
| `npc_hit`, `actor_death` | `tick` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | RuneLite game tick counter at the callback. [RuneLite tick count](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/Client.html#getTickCount()) |
| `npc_hit` | `hitsplat_type` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | RuneLite hitsplat ID. [RuneLite hitsplat IDs](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/HitsplatID.html) |
| `npc_hit` | `amount` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | Hitsplat amount in hitpoints. May be zero. Check `hitsplat_type` if your rule requires a particular kind of hitsplat. [RuneLite hitsplat](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/Hitsplat.html) |
| `npc_hit` | `is_mine` | boolean | Yes | Yes | `Distinct` | `true` for emitted hits. An explicit equality here is still required to request equipment evidence. |
| `skill_xp` | `skill` | string | Yes | Yes | `Distinct` | RuneLite enum key such as `WOODCUTTING`. [RuneLite skill keys](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/Skill.html) |
| `skill_xp` | `xp_before`, `xp_after`, `xp_delta` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | Previous sample, current sample, and positive gain in whole XP. |
| `region_transition` | `from_region_id`, `to_region_id` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | Region IDs of the previous and current samples. Instances use template-world regions. The IDs can be equal when only instance membership changes. [RuneLite region ID](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/coords/WorldPoint.html#getRegionID()) |
| `varplayer_changed` | `varplayer_id`, `value` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | VarPlayer ID and new raw value. See the [run toggle fixture](../fixtures/varplayer.json). |
| `varbit_changed` | `varbit_id`, `value` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | Varbit ID and new value from the callback. See the [Thick Skin fixture](../fixtures/varbit.json). |
| `region_transition` | `instanced` | boolean | Yes | Yes | `Distinct` | Whether the current sample is in an instanced world view. |
| `equipment_changed`, `inventory_changed` | `item_id` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | Item ID in the player's container, for example 1351 for bronze axe or 1521 for oak logs. [RuneLite item ID constants](https://raw.githubusercontent.com/runelite/runelite/master/runelite-api/src/main/java/net/runelite/api/gameval/ItemID.java) |
| `equipment_changed`, `inventory_changed` | `count_before`, `count_after`, `delta` | integer | Yes | Yes | `Sum`, `Max`, `Distinct` | Item totals in the monitored container and signed unit change. An absent item has count `0`. |

## Activity loot

Use StreamRS **0.3.0-rc.3** with catalog 2. For mixed deployments start with compatible rules, check the heartbeat `pluginVersion` and offer the new category only to supported clients. Existing NPC loot approval does not cover activity loot. When requested and approved, each heartbeat includes `lootTrackerActive`. This reports plugin status at check-in time. An active tracker cannot guarantee that every reward was observed. StreamRS never enables it.

The [Barrows fixture](../fixtures/barrows.json) uses exact `source` equality and `{"field":"item_id","op":"in","value":[4708,4710,4712,4714]}`. This operator accepts 1–64 positive integer IDs on activity loot only. All item and quantity predicates must hold on the same stack. Each rule projects its own matching stacks in original order. Without stack predicates, projecting `items` shares every stack in the callback. The fixture's independent diagnostic rule projects only the source.

| RuneLite 1.13.10 EVENT name | StreamRS source |
| --- | --- |
| Barrows | `barrows` |
| Chambers of Xeric | `chambers_of_xeric` |
| Theatre of Blood | `theatre_of_blood` |
| Tombs of Amascut | `tombs_of_amascut` |
| Lunar Chest | `moons_of_peril` |
| Fortis Colosseum | `fortis_colosseum` |
| Doom of Mokhaiotl | `doom_of_mokhaiotl` |
| Guardians of the Rift | `guardians_of_the_rift` |
| Reward pool (Tempoross) | `tempoross_reward_pool` |
| Reward cart (Wintertodt) | `wintertodt_reward_cart` |

These labels were checked against the pinned client and replayed synthetically. Live gameplay coverage remains unverified. Only `LootReceived` records of type `EVENT` with these names qualify. Other labels, player loot, pickpockets and NPC records are excluded. StreamRS reads no inventory changes or chat for this event. Loot Tracker itself can derive rewards from inventory changes. Modes, Gauntlet variants and pet acquisitions are not inferred.

One callback produces at most one immediate observation across all matching rules. Deduplicate retries by event, participant and message `id`. Loot Tracker supplies no durable chest identifier. A reopened chest or reconnect that generates a new callback can produce a new ID, just like a second genuine opening with identical contents. Receivers own debouncing and scoring.

## Webhook and evidence

Use `{"type":"Webhook","url":"https://event.example/ingest","template":{"source":{"type":{"$field":"message_type"}}}}`. The canonical `url` must equal `uploadUrl`. A leaf is an object containing only `$field` and a documented exportable field name. Nested objects set output member names. Leaf values retain their event JSON type, including the applicable loot arrays. The root can be `{}` for a match signal. Empty nested objects, literal values, and array templates are rejected. Use up to 16 field references and up to four output path components per leaf.

The shorthand `"output":[{"field":"message_type","path":["source","type"]}]` produces the same projection and inherits `uploadUrl`. An empty `output` array is a match signal. Prefix conflicts such as `["source"]` and `["source","type"]` are rejected. There is no separate output byte limit. Multiple Webhook matches share one observation with all matching Webhook rule IDs and an `outputs` member keyed by rule ID. Wire requests use the common StreamRS submission envelope.

Evidence arrays accept the exact lower-case action keys in the event table. A predicate proving positivity must use `gt` with a threshold of at least zero, `gte` with a positive threshold, or `eq` to a positive value. The trigger and evidence categories must both be allowed at capture time, with separate disclosed full-container scope for `equipment` and `inventory`. Repeated actions across matching rules share one capture per event. The uploader counts omitted screenshots and continues authorized delivery with the rest of the observation.

| Action | Evidence message data |
| --- | --- |
| `equipment`, `inventory` | `{ "kind":"equipment", "status":"available", "items":[{"slot":3,"itemId":1351,"quantity":1}] }` or `{ "kind":"equipment", "status":"unavailable" }` when no usable container is available. The corresponding inventory action sets `kind` to `inventory`. Items are occupied slots only, with integer zero-based `slot`, game `itemId`, and stack `quantity`. [RuneLite worn slot indices](https://static.runelite.net/runelite-api/apidocs/net/runelite/api/EquipmentInventorySlot.html#getSlotIdx()) |
| `screenshot` | One PNG multipart part named by `attachmentId`, and an evidence manifest with `kind`, `attachmentId`, `contentType` (`image/png`), and `bytes`. The player's local `Chat in screenshots` setting controls visibility. The default hides split private messages. The plugin omits a screenshot if it cannot apply the selected visibility. |
| `watermark` | Marks the screenshot with the observation ID and UTC frame capture time. It shares the screenshot's capture and attachment. |

## Windowed callbacks

Use a case-sensitive `type` and an integer `windowSeconds` from 60 through 3,600. Windows are fixed intervals aligned to multiples of that duration since the Unix epoch, inclusive of the start and exclusive of the end. A contribution at an exact boundary belongs to the new window.

| Type | Required callback keys | Reported `value` |
| --- | --- | --- |
| `Count` | `type`, `windowSeconds` | Exact integer count of eligible matches for this rule. |
| `Sum` | `type`, `windowSeconds`, `field` | Exact integer total of the selected exportable integer field. It can exceed the signed 32-bit input range. |
| `Max` | `type`, `windowSeconds`, `field` | Greatest observed integer value of the selected exportable integer field. |
| `Distinct` | `type`, `windowSeconds`, `field` | Typed JSON array of the first 64 unique values in first-seen order. An additional distinct value sets `truncated` to `true`. Duplicate values add nothing. |

A missing selected field contributes nothing. A window with no contribution sends nothing. Aggregate-only rules cannot request evidence and send zero per-match observations. Independently configured Webhook rules can report the same event. Contributions are counted before per-observation admission. Summaries share the durable delivery, request, and byte limits with other messages. A summary that cannot be queued can be counted in `gap_report.aggregateSummariesDropped`.

Pending windows are local to the active config, event, endpoint, rule and account. Activating a replacement discards open windows, including windows for unchanged rule IDs. An account change or plugin disablement also discards open windows. Ended windows can be finalized immediately before a same-binding update, account change or disablement, while their original permissions still apply. A restart recovers only queued summaries. Stopping sharing, expiry, a changed selection or destination, and a category block discard affected pending data. A clock rollback within the same config and account skips contributions for windows earlier than the current window or already closed. Queued summaries retain their message ID, timestamps, window and value through permitted retries and rebatching. They require the original account and valid permission for the represented category.

An aggregate message carries `kind: "aggregate_summary"`, `id`, `createdAt`, `permissionSeq`, `configNonce`, `eventType`, `ruleId`, lower-case `callback`, `windowStart`, `windowEnd`, and `value`. `Distinct` also includes `truncated`. `createdAt` is when the client queues the summary. Deduplicate messages by `id` as for observations.

## Config activation receipts

The client queues a `config_receipt` when it processes a replacement carried by a receiver response under valid approval. The record includes `id`, `createdAt`, `activeConfigNonce`, `outcome`, and `candidateConfigNonce` when readable as one valid nonce. Reported outcomes are `active`, `pending_approval` and `rejected`. A pending or rejected outcome includes the applicable `reason`. Configs loaded by GET do not generate a receipt.

| Reason | Meaning |
| --- | --- |
| `invalid_config` | The candidate failed config validation. |
| `nonce_conflict` | The candidate reused a known nonce for different config content. |
| `sharing_scope` | Local review is required for additional categories or full-container evidence. |
| `receiver_change` | Local review is required for a different event or approved endpoint. |

A pending outcome is delivered to the currently approved receiver. If the same player approves the candidate locally, the activation outcome goes to the now-approved endpoint. A destination change purges unsent records for the old binding. The receiver can reoffer a pending candidate after the client restarts. A binding can hold up to 16 queued receipts and tracks the 256 most recently queued outcome and nonce combinations across restarts. Category choices alone do not suppress receipts under an otherwise valid approval. Acknowledge a config receipt using the usual per-message submission acknowledgment and deduplicate by message ID.

## Complete example configs

[Public forestry config](../fixtures/rc-public.json) counts oak log messages and records Anima-infused bark awards. Serve this document at your HTTPS config URL and replace `https://event.example/ingest` in both `uploadUrl` and the Webhook callbacks with your endpoint before use. Select the `game_messages` category during approval. For the observed `SPAM` message `You've been awarded 42 Anima-infused bark.`, the recorded observation includes this `outputs` member.

```json
{"bark-award":{"bark":{"quantity":42},"source":{"message_type":"SPAM"}}}
```

The bark quantity is a JSON number. If bark awards of 42 and 7 arrive in the minute starting at the example time, the `Sum` summary contains the following fields. This example omits the runtime-generated `id` and `permissionSeq`.

```json
{
  "kind": "aggregate_summary",
  "createdAt": "2026-12-12T18:01:00Z",
  "configNonce": "forestry-1",
  "eventType": "game_message",
  "ruleId": "bark-per-minute",
  "callback": "sum",
  "windowStart": "2026-12-12T18:00:00Z",
  "windowEnd": "2026-12-12T18:01:00Z",
  "value": 49
}
```

[Loopback catalog config](../fixtures/rc-reference.json) exercises integer filters, evidence and overlapping rules. A positive hit of 7 on NPC 2793 with index 12, view 0, hitsplat type 1, world 301 and tick 15 produces the following under `outputs.local-hit`. The same observation has an empty projection for `hit-with-gear` and may carry the allowed equipment evidence. The independent `max-local-hit` rule contributes 7 to its window.

```json
{"npc":{"id":2793,"index":12,"view":0},"hit":{"amount":7,"mine":true,"type":1},"world":301,"tick":15}
```

[Loopback replacement response](../fixtures/rc-replacement-response.json) can be supplied to `configStub` using `-PfixtureResponse`. To test the initial plan first, start with `{}` in a separate writable response file and copy in the replacement after the initial observation. The fixture inserts its `replacementConfig` beside the normal submission acknowledgment. Approve `game_messages` and `screenshots` on the initial loopback config. The receipt arrives in a submission to the same endpoint. This example omits the runtime-generated `id`.

```json
{
  "kind": "config_receipt",
  "createdAt": "2026-12-12T18:01:00Z",
  "candidateConfigNonce": "rc-reference-2",
  "activeConfigNonce": "rc-reference-2",
  "outcome": "active"
}
```

After activation, an oak-only input produces zero new observations. A willow success message produces `outputs.willow-message.source.type` and an authorized screenshot if capture budget is available. Its submission carries `configNonce: "rc-reference-2"`. To exercise removing the action, copy the response fixture, change the nonce and remove `evidence` from the willow rule. Point the running fixture's response file at the edited document by replacing its contents. The next willow match still produces the observation.

The validator rejects `matches` on `npc_hit.amount`, `"7"` as an integer operand, projecting `game_message.text`, aggregating `npc_ground_loot.items`, adding screenshot evidence to an aggregate-only rule, and changing the explicit Webhook URL to a different path. The complete fixtures and the positive and negative examples are checked in [RcReferenceTest](../src/test/java/io/streamrs/RcReferenceTest.java).
