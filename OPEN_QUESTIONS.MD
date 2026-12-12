# StreamRS RuneLite plugin open questions

This is a design discussion alongside the [RuneLite roadmap](RUNELITE-ROADMAP.md).

## Resolved questions

### 1. Which observations and fields should the first catalog expose?

**Resolved.** Submit a reusable observation protocol for Plugin Hub review. Organizer JSON rules select an event type, test exposed fields, choose outgoing fields, and request compatible evidence. New tiles built from those capabilities can ship as config updates on the same installed build, within the player's approved scope. See [remote observation rules](RUNELITE-ROADMAP.md#remote-observation-rules).

| Category | Proposed scope for catalog design |
| --- | --- |
| Observation metadata | Rule ID, event type, observation ID, ordering within the session, and an opaque event-scoped participant identifier if the receiver needs attribution. |
| Game messages and skilling | Supported game-message categories and bounded matches. A rule can send a match-only ping or selected typed captures, such as an item type or quantity. |
| Loot and XP | Observed item IDs and quantities, source NPC ID when available, and skill plus XP change for an enabled skill event. |
| NPC combat | Live matching local hits and NPC deaths with identity and correlation fields. Confirm the exact hit fields and maximum cadence in Plugin Hub review. |
| Equipment and inventory | Local worn equipment as slot, item ID, and quantity. Start inventory snapshots with specific compatible events. Define equipment-change triggers against the local worn container. |
| Location | Region transitions with region IDs and an instance flag. |
| Screenshots | A game frame on an eligible match, with chat visibility set by the player and subject to a capture budget. |

### 2. Which sharing controls should the sidebar offer?

**Resolved.** Ask for approval during URL setup and let players narrow the event’s disclosed sharing scope by category. Approval is specific to the RuneScape account and approved event destination. An account without a valid approval for that event must approve before sharing. The server receives the initial category choices and a notice identifying the category and its new state each time a permission changes. See [user authorization and data scope](RUNELITE-ROADMAP.md#user-authorization-and-data-scope).

### 3. How should we decide which gameplay triggers and predicates may request screenshots?

**Resolved.** Agree on the exact screenshot triggers, predicates, and limits with a RuneLite Plugin Hub reviewer, considering the feed with every eligible rule enabled. Expose exactly the agreed options and enforce them through config validation and client limits. See [screenshot eligibility](RUNELITE-ROADMAP.md#screenshot-eligibility).

The player sets screenshot chat visibility in the StreamRS plugin settings. The default is **Hide Split PMs**, with **Show All** and **Hide All** also available. Event rules may request a screenshot within the approved scope. Chat visibility is a player setting outside the event protocol.

### 4. What ordering and gap information should the plugin expose?

**Resolved.** Server-defined gameplay webhooks to an approved third-party endpoint are a core feature. Batch matches and their available evidence across supported event types for up to five seconds. Preserve one observation per event with its ID, matching rule IDs, and capture order. Repeated eligible callbacks retain distinct IDs. The receiver owns debouncing and correlation across events. Collect each permitted evidence action once per event. Report counts when observations are dropped or attachments are omitted. The test ceilings, including 180 observations per rolling minute, are provisional and should be assessed with the broadest valid configuration for Plugin Hub review. See [client limits and batching](RUNELITE-ROADMAP.md#client-limits-and-batching).
