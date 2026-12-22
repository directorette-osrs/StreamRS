# StreamRS RuneLite client design

[System design](01-system-design.md) · [Consumer integration contract](03-consumer-integration-contract.md) · [Implementation and release plan](04-implementation-and-release-plan.md)

## Runtime and ownership

Use a Java plugin with a RuneLite sidebar panel and a standard Gradle build. Pin and record the RuneLite client and dependency version for each acceptance run. Keep plain Java rule evaluation, serialization, and queue logic testable without launching RuneLite. Use a release artifact with the HTTP recorder and loopback HTTP exception excluded. [RuneLite example plugin](https://github.com/runelite/example-plugin) · [Plugin Hub build and dependency guidance](https://github.com/runelite/plugin-hub#third-party-dependencies)

| Owner | Work | Boundary |
| --- | --- | --- |
| Swing event dispatch thread | Render snapshots of setup, consent, errors, and counters. Forward local commands. | Receives immutable UI state. |
| RuneLite client thread | Manage gameplay subscriptions, establish account and session state, read client fields, evaluate typed rules, and hide the selected chat widgets immediately before rendering a requested frame. | Restores the widgets after capture or cancellation. |
| Next-frame callback | Verify the requested chat widgets stayed hidden and associate RuneLite's rendered frame with the pending observation. | Schedules bounded worker work and returns. |
| Evidence worker | Encode the captured image and apply the optional reviewed watermark in Beta. | Returns processed evidence to the queue coordinator before the deadline. |
| Serial control and delivery coordinator | Commit approval and active configs, maintain sequence and quotas, schedule retries, finalize messages, and reconcile completions. | Uses bounded handoff queues and a cancellable transport. |
| I/O workers | Fetch configs and perform HTTP. From Beta, perform ordered local store writes through one writer. | Return results as commands tagged with the originating context. |

Publish immutable runtime snapshots to gameplay callbacks. The coordinator serializes changes and establishes the active generation, and changes to enabled RuneLite event classes are applied through the client-thread lifecycle. The dispatcher checks the current snapshot before accepting an event, so class registration transitions and late callbacks cannot dispatch against an obsolete context. Setup, config parsing, file writes, and network operations run off the game and render threads.

## Config activation and consent

The approval binding is the local RuneScape account key, canonical config URL, declared event ID, and exact canonical upload URL. Use the RuneLite account hash as the local key after confirming the account is logged in and known. Show the account's current display name locally during approval. Tell the player that every submission carries their current username and account hash (decimal string) next to the participant UUID. An approval saved without that notice pauses sharing until the player reviews it again. Save the name with an attempted batch so a restart resends the identical envelope, and rebuild a saved batch that has no name under a new submission ID. Generate and persist a random participant UUID per binding and send that UUID with submissions. A returning account can reuse its own valid approval for the same binding. [RuneLite client API](https://github.com/runelite/runelite/blob/master/runelite-api/src/main/java/net/runelite/api/Client.java) · [RuneLite account change event](https://github.com/runelite/runelite/blob/master/runelite-api/src/main/java/net/runelite/api/events/AccountHashChanged.java)

A persistent approval records the disclosed category set, the player's currently allowed subset, the exact receiver, and an absolute UTC expiry. Explain that a consumer can activate any allowed category within the reviewed catalog and can receive the initial permission state and every subsequent local change subject to delivery limits. Show the exact URL, active and offered categories, field and screenshot details, and local expiry date and time. Default to seven days and require a local action to renew or extend. In MVP describe the memory queue. In Beta also disclose on-disk storage and replay.

Persist a monotonic permission sequence with the approval. At first approval and after an MVP client restart under reused approval, queue a full current permission snapshot before admitting observations. A restart can discard an undelivered notice from the MVP memory queue. The new snapshot establishes the current state at a higher sequence. In Beta, recover the permission stream and its acknowledgment state in order. Use a new snapshot for a newly approved scope or explicit resync.

| Transition | Effect |
| --- | --- |
| Startup or config URL entry | Fetch a candidate. Read the last validated config if it belongs to the same binding, then revalidate it against the current catalog and approval. Capture and delivery require a known active account and valid approval. A fresh install begins with sharing off. |
| First approval, explicit URL edit, new event ID, or new receiver | Display the new binding before allowing uploads. An explicit URL edit stops the old event and purges its selected queues for that URL. A same-URL refresh that proposes a different event or receiver stays pending while the previously approved binding is valid. Activating the new binding purges the superseded event's queue. |
| Valid update within disclosed scope | Atomically replace the compiled plan and nonce. Rules are effective only for currently allowed categories. Changes inside the player's allowed scope proceed without another prompt. |
| Valid update expanding disclosed scope | Stage the candidate and keep the prior authorized config active. Local approval can disclose the new category and grant or block it. Emit an updated permission snapshot on expansion before sending observations under the new scope. |
| Invalid update or failed fetch | Retain the last valid plan for the same binding and show a short error in the sidebar. |
| Block or allow a disclosed category | Apply the local permission immediately, invalidate stale frame work, and append an ordered notice. On block, drop any affected queued observation that contains that category in its payload or evidence. Keep observations whose contents remain authorized. |
| Logout or account change | Stop capture, fence and cancel pending I/O, and pause that account's queue while the approval remains valid. Start with the new account's own approval or the consent prompt. Resume old data only when its originating account becomes active under valid consent. |
| World hop | Stop new observation capture while loading and reset session-local tracking. Establish a fresh session and baselines on return. Previously admitted observations can resume under the same approval. |
| Plugin disabled | Stop subscriptions, frame requests, retries, and heartbeats. Keep authorized queued records for the lifetime of the applicable store. |
| Sharing off or expiry | Stop admission and dispatch, cancel pending requests, purge the binding's queue, and mark sharing off. Perform expiry and purge checks at startup and before recovery. Renewal is explicit and cannot resurrect purged data. |

Bind each asynchronous operation to an activation generation and its account and event context. Maintain a separate authorization fence on permission changes, account changes, expiry, and disable. The sender's last authorization check and enqueue to the cancellable HTTP client share the coordinator's ordering. A transition cancels in-flight requests on a best-effort basis. Bytes the receiver already obtained can have been processed, so the UI describes stopping future sharing and clearing local queued data.

The single activation path takes a candidate plus its source context. Parse limits and endpoint normalization first, then validate the catalog, compile the plan, and apply local approval. For a response candidate, also require the base nonce and activation generation recorded on the outgoing request to still match. Compare opaque nonces by equality. Same nonce and same validated content is a no-op. Same nonce with altered content is invalid. A stale response from the same authorization context can acknowledge messages it actually carried, but it cannot replace the active config or sidebar status. Ignore a response after its authorization fence changes, and rely on message deduplication if retained messages are replayed.

```mermaid
flowchart TD
  Start["URL fetch or Beta response candidate"]
  Parse{"Valid schema, catalog, and source context?"}
  Binding{"Current approval covers binding and offered scope?"}
  Existing["Keep last valid plan for its approved binding"]
  Pending["Stage candidate and show consent"]
  Consent{"Player approves with a known account?"}
  Activate["Commit plan and config nonce atomically"]
  Gate["Enforce current category choices at runtime"]
  Start --> Parse
  Parse -->|"No"| Existing
  Parse -->|"Yes"| Binding
  Binding -->|"Yes"| Activate
  Binding -->|"No"| Pending
  Pending --> Consent
  Consent -->|"Yes"| Activate
  Consent -->|"No"| Existing
  Activate --> Gate
```

## Event adapters and rule execution

A catalog entry binds a stable event key to its RuneLite class or approved set of source classes, local-participant gate, category, snapshot extractor, field definitions, validator, and permitted evidence policies. A field definition has explicit typed accessors and test and export permissions. Each event-specific validator maps field names and operators to precompiled typed predicates and projection functions. Never resolve a server-provided Java method or class name, serialize an event object, or execute an expression from a config.

Maintain one EventBus registration per required RuneLite class. If a class backs more than one catalog entry, fan out within that single registration. The runtime resolves the type's rule list, evaluates the applicable conjunctions, and assembles one projection per match. Additional match conditions and field types are opt-in per adapter. For a missing field, even inequality evaluates false. An absent optional output field is omitted. A required typed capture that fails conversion disqualifies that rule.

Evaluate each eligible RuneLite callback independently. An adapter copies catalog fields and keeps only the local state needed to construct those fields, such as the baseline for a count, XP, or region change. Baselines follow the source independently of transport backoff and dispatch pauses. The receiver owns time-window debouncing, cross-event correlation, and gameplay decisions. A match can request a compatible built-in action such as a screenshot, and the shared uploader sends the resulting observation to the approved webhook.

The MVP supports every entry agreed for the reviewed build through the same rule path. The table is the initial roadmap-derived candidate inventory and a guide to building the adapters. Adapters model observable RuneLite sources and their fields. Consumer configuration gives a rule its task-specific meaning, such as a yew-cutting milestone or a filter for a particular NPC. The catalog is the published capability boundary. Adding a source or export field outside that boundary takes a build and review. Beta expands the evidence action library independently of event availability.

| Catalog entry | Source and local boundary | Candidate fields and actions |
| --- | --- | --- |
| `game_message` | `ChatMessage` with `GAMEMESSAGE` or `SPAM` and an eligible game-message family. | `message_type`, filter-only `text`, approved typed captures such as `quantity` and `item_kind`. Screenshot only for eligible positive matches. |
| `npc_ground_loot` | `NpcLootReceived` from the RuneLite loot manager. Evaluate the reported drop directly, independently of combat events. Verify with Loot Tracker disabled. | `npc_id`, item IDs and quantities. |
| `server_npc_loot` | `ServerNpcLoot` from the RuneLite loot manager. Script-reported loot can come from pickpockets as well as kills. | `npc_id` from the NPC composition, item IDs and quantities. Uses the same `loot` category. The receiver handles any overlap with ground loot. |
| `npc_hit` | `HitsplatApplied` for NPCs within the local-participant gate, using `Hitsplat.isMine()` for local hits. | `npc_id`, `npc_index`, `world_view_id`, `world`, `tick`, `hitsplat_type`, `amount`, `is_mine`. Beta proposal allows equipment on eligible hits. |
| `actor_death` | `ActorDeath` for NPCs satisfying a separately reviewed local-context gate. Evaluate independently of any earlier hit event. | `npc_id`, `npc_index`, `world_view_id`, `world`, `tick`. Candidate screenshot predicates use the MVP capture mechanism. Inventory and equipment attachments use the Beta action library. |
| `skill_xp` | `StatChanged` for a configured skill with an established XP baseline. Reuse `game_message` for verified woodcutting successes. | `skill`, `xp_before`, `xp_after`, `xp_delta`. |
| `region_transition` | Sample on `GameTick` with state reset on login and world hop. Resolve instanced locations to template regions. | `from_region_id`, `to_region_id`, `instanced`. Copy no coordinates into the snapshot. |
| `equipment_changed`, `inventory_changed` | `ItemContainerChanged` for the local worn or inventory container. Establish the baseline before evaluating changes. | Expose only the reviewed trigger fields. A candidate acquisition rule can compare previous and current counts for an approved selector and request a screenshot on a crossing. Beta adds reviewed container snapshots. |

For combat, treat the NPC index as a reusable cache slot. Consumers can combine event session and sequence with explicitly projected world, world view, tick, and NPC fields. A local-context death observation does not assert kill credit. Verify a usable local-context gate on the target build before enabling death delivery. Event-time equipment describes gear observed at the hit or death, which may differ from the gear used to initiate an attack. See the source bindings and milestone criteria in the [roadmap](../RUNELITE-ROADMAP.md#alpha).

Normalize game text consistently before testing. Strip recognized RuneLite markup, trim and collapse whitespace to ASCII space, and preserve case. Discard input exceeding the limit after normalization and reject oversize source input before processing. Use `eq` and `ne` on eligible fields, numeric comparisons where the field allows them, and `matches` on eligible text with full-string RE2/J evaluation. Bound input and pattern size and precompile once. The event validator admits capture destinations and types. For MVP examples, `quantity` is an integer from 1 to 1,000,000 and `item_kind` is a value from a build-defined enumeration. Raw normalized text, arbitrary captures, and chat metadata remain internal. The [contract](03-consumer-integration-contract.md#validation-and-compatibility) provides the proposed parser ceilings. [RE2/J](https://github.com/google/re2j) · [RuneLite ChatMessage source](https://github.com/runelite/runelite/blob/master/runelite-api/src/main/java/net/runelite/api/events/ChatMessage.java)

```mermaid
sequenceDiagram
  participant R as RuneLite EventBus
  participant A as Event adapter
  participant E as Compiled rules
  participant Q as Evidence and queue
  participant U as Uploader
  participant C as Consumer or test recorder
  R->>A: Supported event
  A->>E: Typed local snapshot
  E->>E: Evaluate indexed rules and project fields
  alt Eligible matches and quota available
    E->>Q: One observation and union of allowed actions
    Q->>Q: Finalize evidence or omit it at deadline
    Q->>U: Ordered ready records
    U->>U: Check live approval and reserve delivery budget
    U->>C: Versioned submission
    C-->>U: Per-message receipts
    U->>Q: Reconcile receipts for the dispatched IDs
  else No eligible admission
    E-->>A: No observation
  end
```

## Evidence pipeline

Allocate the observation ID and session sequence at admission and reserve the observation budget before copying evidence. For equipment and inventory, copy slot, item ID, and quantity from the reviewed local container at event time. Track an unavailable container separately from an empty available container. A simple count threshold is a different predicate from a crossing. Seed tracking on login, world hop, or activation so enabling a rule while an item is present produces no acquisition.

Screenshots use `DrawManager.requestNextFrameListener(Consumer<Image>)`. For MVP, request only one pending frame callback per RuneLite process and omit excess screenshot requests. Keep a timed-out callback slot occupied until it drains or the RuneLite process exits. Cap evidence readiness at one second from admission. A newer observation can finish image work early but cannot overtake an earlier admitted observation. Record omission reasons for authorized evidence requests that fail under quota, timeout, layout, or encoding constraints. [RuneLite DrawManager source](https://github.com/runelite/runelite/blob/master/runelite-client/src/main/java/net/runelite/client/ui/DrawManager.java) · [RuneLite Screenshot plugin source](https://github.com/runelite/runelite/blob/master/runelite-client/src/main/java/net/runelite/client/plugins/screenshot/ScreenshotPlugin.java)

Read chat visibility from the player's StreamRS setting in the RuneLite profile. **Hide Split PMs** is the default and hides private messages displayed separately from the chat box. **Hide All** hides the chat box and split private messages. **Show All** preserves chat as displayed. Screenshot consent is a separate category permission. Event configs and responses cannot set the visibility preference.

Follow Dink's capture order. On RuneLite's client thread, hide the selected chat widgets immediately before the next frame and let RuneLite render and scale it. Confirm that the selected widgets stayed hidden, the account and interface are current, and the frame is within the capture limits. Restore only the widgets StreamRS hid, including after cancellation or a missing frame. Encode the game frame as a PNG at its rendered dimensions. If the PNG exceeds 4 MiB minus 16 KiB, resize it proportionally and try again. The reserved space covers the observation and multipart framing. In Beta, apply an approved watermark to the captured frame. Keep raw pixels in bounded process memory and release them after processing. Authorized screenshots may contain visible chat, in-game names, or other context. [Dink capture implementation](https://github.com/pajlads/DinkPlugin/blob/master/src/main/java/dinkplugin/util/Utils.java#L311-L324)

When screenshot consent is withdrawn or chat visibility changes, cancel any active upload with affected evidence. Remove the affected image from an observation that has yet to be sent. Retire an already attempted observation with affected evidence to preserve the message identity and payload seen by the receiver.

```mermaid
flowchart TD
  Action["One eligible screenshot action"]
  Reserve{"Capture budget and callback slot available?"}
  Frame["Hide selected chat widgets and request next game frame"]
  Verify{"Frame, layout, deadline, and consent still valid?"}
  Encode["Restore changed widgets and encode the game frame"]
  Safe{"Image honors the setting and fits the PNG budget?"}
  Attach["Attach to originating observation"]
  Omit["Restore any changed widgets and finalize the authorized observation alone"]
  Action --> Reserve
  Reserve -->|"Yes"| Frame
  Reserve -->|"No"| Omit
  Frame --> Verify
  Verify -->|"Yes"| Encode
  Verify -->|"No or timeout"| Omit
  Encode --> Safe
  Safe -->|"Yes"| Attach
  Safe -->|"No"| Omit
```

## Limits, batching, and delivery

Proposed shared process-wide ceilings come from the [roadmap](../RUNELITE-ROADMAP.md#client-limits-and-batching). Measure windows using a monotonic clock. Maintain the ledger across account switches, event changes, world hops, config changes, and plugin toggles within the process.

| Budget | Initial ceiling and accounting |
| --- | --- |
| Observations | 180 admissions per rolling minute. Charge once per admitted event across its matching rules. |
| Attempts | 60 POST attempts per rolling minute, including retries and heartbeat submissions. Reserve before dispatch. |
| Screenshots | 2 capture requests per rolling minute and 20 per rolling hour, with a separate upload ledger at the same limits counting image instances on every attempt. An encoded image can occupy up to 4 MiB minus 16 KiB. |
| Submission bytes | 16 MiB per rolling hour. Count the prepared HTTP body, including multipart overhead and retries. |
| Single submission | 4 MiB of serialized body and 64 messages. Always make a prefix that fits, including its attachments. |
| Queue | At most 1,024 records and 32 MiB across all partitions. Reserve 128 records and 512 KiB within those limits for permission state and notices. |

Track pending capture slots and memory separately from the byte count of finalized queue records. Across different event types, batches take the oldest eligible queued records and normally dispatch within five seconds of the oldest ready record when transport and budgets permit. Finalize a waiting observation at its evidence deadline before advancing capture order. Permission messages and observations preserve order within their own streams. Schedule a permission snapshot or change before an observation that depends on it. A terminal inability to convey permission state pauses uploads and surfaces a sidebar status. Revocation always takes effect locally, even during storage or transport failure.

Build one submission at a time per client. Retry recoverable I/O failures, timeouts, HTTP 429, and HTTP 5xx with exponential backoff and jitter, honoring a valid `Retry-After`. Use a one-second initial retry delay capped at one minute before applying any longer server delay or quota wait. A malformed or interrupted response leaves affected records eligible for retry. Pause the binding on non-retryable envelope errors until a local action or valid config refresh corrects the issue. Maintain per-message reconciliation for accepted, duplicate, retry, and rejected receipts as specified in the [contract](03-consumer-integration-contract.md#receipts-and-retry).

If a queue limit is reached, preserve queued order and reject new gameplay admissions after applying the permission reserve. If that reserve also fills, stop uploads and capture for the binding, retain any existing notices within the bound, and tell the player that permission history is incomplete. Resume only on explicit local reapproval and send a fresh permission snapshot. Keep local counters and coalesce authorized, aggregate drop and omission counts into immutable `gap_report` messages. A retry keeps the same report ID and counts. Keep later increments for a new report. Count intentional authorization purges locally without transmitting the revoked content or a subsequent report for the revoked binding.

Starting in Beta, enqueue at most one pending heartbeat per binding at a proposed 60-second interval while sharing is authorized. Skip creating another while one is pending. Heartbeats carry a UTC creation time, plugin version, and the active nonce at creation. The outgoing envelope always carries the active nonce at preparation. Discard an unsent heartbeat after a config supersedes it, creating a new heartbeat when due. A recoverable retry under the same config retains the original heartbeat ID and time.

## Queue interface and Beta recovery

Expose ordered append, peek eligible prefix, reconcile receipts, purge by binding or category, and recovery through a queue interface. Keep finalized message fields immutable. Store the complete binding and the categories present as local metadata, along with a local enqueue order and any dependency on the latest permission revision. Generate a new gameplay session UUID on login and after each world hop. A per-session sequence restarts at 1. Use a UUID as each message ID and keep its UTC creation or capture time across retries and rebatching.

MVP uses an in-memory store that can survive a brief account switch during the same running client. In Beta, commit permission state, its sequence, and the queued notice together before enabling new transmission. Apply blocking immediately in memory and report a change as saved only after the commit succeeds. On write failure, pause the binding and show the unsaved change. Use a single writer with a versioned per-partition metadata snapshot and immutable encoded attachment blobs in the plugin's local data directory. Write and flush a new attachment blob before committing metadata that references it. Write metadata to a temporary file, flush and replace it atomically on a supported filesystem, then reclaim orphan blobs after the commit. Use current persisted consent as authoritative on recovery even if a previous purge stopped midway. Fail closed on invalid metadata, unsupported atomic replacement, or malformed or missing evidence files for a committed message. Surface the affected partition and discard invalid records under the queue rules.

Default to local storage accessible only to the current OS user. Enforce aggregate bounds on startup and before writes. Purge expired or revoked data before exposing a recovered partition to delivery. Use the current account, event, exact destination, and effective categories to decide whether each record can be sent. A lost acknowledgment can cause replay with the same immutable message ID and payload. When a category is revoked, any affected observation already associated with that category is purged as a whole so a previously attempted ID never refers to a different payload.

```mermaid
sequenceDiagram
  participant P as Plugin
  participant D as Beta local store
  participant R as Consumer
  P->>D: Commit observation and processed image
  P->>R: Send observation ID
  R->>R: Commit idempotent receipt
  Note over P,R: Response is lost and RuneLite restarts
  P->>D: Load partition and check current consent
  alt Originating account active and sharing valid
    D-->>P: Original message ID, time, and evidence
    P->>R: Replay same observation
    R-->>P: Duplicate receipt
    P->>D: Remove acknowledged record
  else Logged out or another account active
    P->>D: Keep authorized partition paused
  else Consent expired or revoked
    P->>D: Purge affected records
  end
```
