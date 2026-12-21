# Event selection for catalog 2

Use one primary signal per credit path. The fields below are the adapter inputs for replay. All are integers except text, booleans and stack arrays as indicated. Check `design/catalog-v2.json` for the version being targeted. The compiler checks types but cannot establish whether the game emits an ID, name or message.

## Success messages

`game_message` → `game_messages`. Supply strings `message_type` (`GAMEMESSAGE` or `SPAM`) and `text`. The adapter strips supported markup, collapses whitespace and trims. The limits are 2,048 UTF-8 bytes before and 512 after normalization. Use a positive `text` predicate with `eq`, `ieq` or `matches`. Never project or aggregate raw text.

```json
{
  "id": "willow",
  "event": "game_message",
  "where": [{"field": "text", "op": "eq", "value": "You get some willow logs."}],
  "output": [{"field": "message_type", "path": ["type"]}]
}
```

RE2/J matches the **whole** string. Use `(?i)` for case insensitivity, escape a literal period as `"\\."` in JSON, and avoid lookaround and backreferences. Patterns must be nonempty and compile to at most 4,096 instructions.

Only a `text matches` clause can define `captures`. Map each name once per rule to an existing group numbered 1–16. Compare, project or aggregate a capture only in the defining rule. Capture predicates run after extraction. Missing or invalid groups prevent a match.

- `quantity` is a decimal integer from 1 to 1,000,000 without leading zeros. A reported cumulative kill count needs receiver-side baseline and delta handling. Summing successive totals overcredits.
- `item_kind` must be one of the exact lower-case log names in `EventConfig.ITEMS`, such as `oak` or `arctic pine`. It cannot carry arbitrary captured text.

## Reward sources

| Event | Category | Input fields and meaning |
| --- | --- | --- |
| `npc_ground_loot` | `loot` | `npc_id`, `items` from RuneLite ground loot. Pickup is unnecessary. |
| `server_npc_loot` | `loot` | `npc_id`, `items` from a script-reported reward, including some direct deliveries. |
| `activity_loot` | `activity_loot` | Canonical string `source`, `items` from a supported Loot Tracker EVENT. Loot Tracker must be enabled. |

Use the appropriate source. Counting both NPC channels can double-credit. For a specific activity, use `source eq` with a canonical key from `events.activity_loot.sources`, e.g. `barrows` or `moons_of_peril`. A display label such as `Lunar Chest` will miss. A loot callback cannot uniquely identify a chest opening.

- Supply `items` as 1–32 stacks like `[{"itemId":995,"quantity":10}]`. Filter via `item_id` and `quantity`. A **single stack** must satisfy every stack clause. Two stacks of five do not meet `quantity gte 10`. The synthetic stack fields cannot be projected or summed by the client.
- Only `activity_loot.item_id` supports `in` with 1–64 positive integer IDs. For disjoint NPC IDs or NPC loot item IDs use separate rules, avoiding ranges that admit unrelated IDs. Multiple equalities on one field are ANDed.
- Activity `items` projects matching stacks in order, or all stacks without stack filters. Both NPC loot events project **all** stacks. When summing loot, reapply the item and quantity conditions to the projected stacks. For a yes/no match, omit `items` if the receiver can score from the rule ID or source. `Count` counts callbacks, even when several items qualify.

## Progress and location

| Event | Category | Input fields and meaning |
| --- | --- | --- |
| `skill_xp` | `xp` | String `skill` in RuneLite enum spelling such as `FISHING`, `xp_before`, `xp_after`, `xp_delta`. Only positive gains after baseline, excluding `OVERALL`. |
| `inventory_changed` | `inventory` | `item_id`, `count_before`, `count_after`, `delta` for one changed backpack item total. |
| `equipment_changed` | `equipment` | Same fields for worn items. This is a change notification, with no ongoing gear predicate on other events. |
| `varbit_changed` | `varbits` | `varbit_id`, `value` (new signed 32-bit integer). Filter on a specific varbit ID. |
| `varplayer_changed` | `varplayers` | `varplayer_id`, `value` (new signed 32-bit integer). Filter on a specific raw VarPlayer (varp) ID. |
| `region_transition` | `location` | `from_region_id`, `to_region_id`, boolean `instanced`. Region or instance flag changed after a baseline. |

Sum positive `xp_delta` for an XP goal. A specific XP drop can come from several actions. For item gains use `item_id eq` and `delta gt 0`. For absent-to-present add `count_before eq 0` and `count_after gt 0`. Bank withdrawals can satisfy either rule. Entering a region can be observed, continuous presence and exact tile coordinates cannot.

## Combat

Both combat events use category `combat` and fields `npc_id`, `npc_index`, `world`, `tick` and optional `world_view_id`.

- `npc_hit` also has `hitsplat_type`, `amount`, and boolean `is_mine`. The adapter admits only local hits. Require positive damage for damage goals.
- `actor_death` records a death while either side targets the other. It does not prove a kill by this player. Use a verified game message for actual kill count when available, or explain the attribution limit.

For approximate correlation, keep session, world, view, NPC ID, index and a bounded tick interval at the receiver. Indices are reused. Fixture rule names like `pair.*` only have special meaning to the fixture recorder.
