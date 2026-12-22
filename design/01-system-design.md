# StreamRS system design

[Client design](02-runelite-client-design.md) · [Consumer integration contract](03-consumer-integration-contract.md) · [Implementation and release plan](04-implementation-and-release-plan.md)

## 1. Abstract

StreamRS is a read-only, remotely configurable filter for RuneLite gameplay events. A consumer publishes rules that select reviewed events, filter documented fields, choose the output, and request compatible evidence such as a screenshot. The plugin evaluates those rules locally and posts matching observations to the configured webhook URL approved by the player. A consumer can change rules during an event on the same plugin build, within the catalog and the player's approval.

The MVP makes every event type in the reviewed catalog configurable through that same pipeline. Game-message cases give developers a quick way to test the full flow. Its only server component is a loopback stub that serves developer-selected config files. An in-process recorder exercises outbound delivery at the HTTP boundary. Later milestones deepen live validation and add evidence types, response-delivered config, and persistence behind the same interfaces.

## 2. Goals and boundaries

- Give consumers one protocol for reporting observations and approved evidence. Consumers own event debouncing, correlation, scoring, account mapping, and onward notifications. Bingo and Discord announcements are applications of the protocol.
- Let a player preview and control the recipient, the active account, the scope a config may activate, and the expiry. The plugin starts with a blank URL and sharing off.
- Define each data source in compiled Java, with enforceable capture and delivery budgets. The system reads gameplay and presents setup and delivery state in its RuneLite sidebar panel.
- Own the client and the protocol. A production consumer owns hosting, ingest, processing, retention, and downstream integrations. The MVP config stub serves local test inputs.

## 3. Background and requirements

The [roadmap](../RUNELITE-ROADMAP.md) and [resolved questions](../OPEN_QUESTIONS.MD) supply the candidate gameplay sources, local approval, batching, and release gates. This design brings rule support for the whole reviewed event catalog into MVP, including the roadmap's proposed loot, combat, skilling, location, and container events. All catalog entries use the same rule contract. Alpha focuses on proving their behavior under live edge cases and preparing catalog evidence for review. MVP-4 tests that a config change updates the outbound observations and selected fields on the same installed plugin build. Bingo is one example of a compatible consumer.

The design treats every config as untrusted input and treats the full, combined egress feed as the unit of review. A rule ID, correlation field, or message timing can disclose activity even when a projection is small. The shipped catalog and limits require review for the version submitted. [Plugin Hub rejected and rolled-back features](https://github.com/runelite/runelite/wiki/Rejected-or-Rolled-Back-Features) · [Jagex third-party client guidelines](https://secure.runescape.com/m=news/third-party-client-guidelines?oldschool=1)

## 4. Proposed architecture

```mermaid
flowchart TB
  Player["Player"]
  subgraph CL["RuneLite process"]
    Game["RuneLite EventBus and game frame"]
    Panel["StreamRS sidebar"]
    Config["Config compiler and approval state"]
    Observe["Catalog adapters and evidence capture"]
    Send["Batch uploader"]
    Queue["Bounded queue<br/>Memory in MVP, disk in Beta"]
    Panel --> Config
    Config --> Observe
    Config --> Send
    Game --> Observe
    Observe --> Queue
    Config -->|"Permission messages"| Queue
    Queue --> Send
  end
  subgraph Dev["MVP developer tools"]
    Stub["Loopback config stub"]
    Recorder["In-process HTTP recorder"]
  end
  subgraph External["Compatible consumer"]
    Publisher["Config publisher"]
    Receiver["Approved submission endpoint"]
    Application["Consumer application"]
    Receiver --> Application
  end
  Player --> Panel
  Stub -. "Dev config" .-> Config
  Send -. "Prepared dev POST" .-> Recorder
  Publisher -->|"HTTPS config"| Config
  Send -->|"HTTPS submission"| Receiver
  Receiver -->|"Receipts and optional updates"| Send
```

The recorder runs inside the development or test process, outside the plugin's production delivery stack. The config publisher and receiver are logical roles and can run together or use separate HTTPS endpoints. A config can name a receiver on a different origin. The player sees and approves the exact receiver before any upload.

| Component | Responsibility | Stable boundary |
| --- | --- | --- |
| Sidebar and approval store | Setup, account-specific consent, category choices, expiry, and local delivery status | Current approval and user-driven transitions |
| Config compiler | Resolve an explicitly registered catalog, validate scope, and produce immutable rule plans | Versioned config to compiled rules keyed by event type |
| Observation pipeline | Copy typed RuneLite data, evaluate applicable rules, and coordinate evidence | One bounded, sanitized observation per admitted event |
| Queue and uploader | Preserve order and message identity, apply quotas and consent fences, prepare HTTP, and reconcile receipts | Immutable messages and queue operations independent of storage |
| External consumer | Publish configs, receive approved submissions, and apply consumer policy | Versioned config, submission, and response |

## 5. Request lifecycle

1. The player enters a config URL. The client fetches and validates the document, then shows the resolved receiver, the active account, currently requested scope, the full offered scope, and the expiry. Approval activates the config and queues the initial permission state.
2. An adapter receives a supported RuneLite event and snapshots the permitted source data. The dispatcher evaluates applicable rules for that type. Matches share one observation ID and one set of compatible evidence actions.
3. The uploader forms an ordered batch after any short evidence wait. It rechecks the current account, destination, expiry, category permissions, and rolling quotas immediately before dispatch.
4. A consumer acknowledges individual messages. Starting in Beta, it may also return a replacement config or display-safe status. The client applies a replacement only when it is still a valid successor to the config that made the request.

## 6. API and data contracts

| Exchange | Owner | Contract |
| --- | --- | --- |
| Config GET | Config publisher | Event identity, exact upload URL, opaque config nonce, offered categories, and a set of rules |
| Submission POST | Client | Versioned envelope carrying active config nonce, event-scoped identity, and ordered messages with optional attachments |
| Submission response | Consumer | Per-message disposition, with optional bounded status and a full replacement config in Beta |

Each observation records the nonce under which its rules matched. The envelope records the active nonce when that submission is prepared. This lets a consumer interpret queued observations against their original rules during a config rollout. The [consumer integration contract](03-consumer-integration-contract.md) defines the wire shapes and compatibility rules.

## 7. Consistency, idempotency, and replay

Delivery is best effort within local consent and storage limits. An eligible queued message can be sent more than once. A stable message ID lets the receiver deduplicate processing. An acknowledgment represents durable acceptance or recognition of a message the receiver previously accepted. A matched observation may have no evidence if capture is unavailable or a quota is spent.

Distinct eligible source events keep distinct observation IDs even when their projected fields are identical. The receiver uses those observations to apply any time window, correlate loot sources, or infer an activity. StreamRS combines the rule matches for a single source observation and attaches each eligible kind of evidence once.

The client preserves observation capture order and permission change order within a delivery partition. The consumer tracks the two streams independently and applies permission state before associated observations. Restart replay begins in Beta. It uses the original account and receiver binding and the original message IDs and times.

## 8. Security and privacy

| Boundary | Enforced behavior |
| --- | --- |
| Config publisher to plugin | Bounded strict parsing and per-event validators. The config can select reviewed Java behaviors and typed fields. |
| Account to account | Approval and queue data are partitioned locally by account, event, and receiver. The consumer sees a per-event random participant ID, plus the player name and RuneLite account hash the player approved. |
| Plugin to receiver | HTTPS and exact locally approved URL, with redirects disabled. Literal loopback HTTP is accepted only by the test launcher, which is not part of the plugin. |
| Frame to evidence | Player-selected chat widgets are hidden for the next rendered frame and restored after capture. Omit evidence when the frame or chat visibility cannot be verified. |
| Plugin to consumer application | The protocol reports observed activity. Consumers own decisions about attribution, verification, storage, and onward disclosure. |

The [client design](02-runelite-client-design.md) defines the approval state machine, phase-specific local retention, and operations for revocation. The sidebar uses an ordinary RuneLite plugin panel. Client logs contain bounded diagnostics without payload contents, screenshots, account identifiers, or config URL secrets. [Plugin Hub disclosure guidance](https://github.com/runelite/runelite/wiki/Information-about-the-Plugin-Hub#faq)

## 9. Operational readiness

The release gates are a clean-install run on a named RuneLite build, a traceable acceptance matrix, and review of the broadest valid export feed. Record actual rates and bytes as well as omissions, gaps, event sequences, and what a receiver can infer. Support diagnosis through local counters and short error codes. Use a fake clock, config stub, and scripted HTTP recorder to reproduce crashes, outages, missing acknowledgments, and replacements. See the [implementation and release plan](04-implementation-and-release-plan.md).

## 10. Alternatives considered

| Decision | Selected approach | Reason |
| --- | --- | --- |
| Event sourcing | Typed adapters and event-specific validators | The reviewable set of fields, matchers, and actions stays explicit. |
| Output | One observation with a projection per matching rule | Overlapping rules share a capture and can use independent output shapes. |
| First delivery store | Bounded memory queue with final message identity and receipt semantics | MVP can validate transport and permissions while Beta implements restart recovery behind the same queue interface. |
| Consumer boundary | Generic HTTPS protocol and config-only developer stub | The first build exercises the client on developer-selected cases. Consumer applications can evolve independently. |

## 11. Open questions for implementation and review

| Gate | Required evidence |
| --- | --- |
| Event catalog and selectors | Reviewer agreement on enabled fields, allowed comparisons, predicates and evidence combinations, and acceptable cadence. In particular, confirm the local-participant scope for independent NPC deaths and which identifiers organizers can select. |
| Screenshot layout coverage | Verify that the renderer honors the selected chat widgets in fixed, resizable, and stretched modes. Omit evidence when the layout changes during capture or the widget visibility cannot be confirmed. |
| Release limits | Use synthetic pressure tests and live observations to choose reviewed limits at or below the provisional client ceilings. |

## 12. Decision and next steps

Build the MVP around the catalog, approval binding, and immutable messages. Use the Beta milestones to replace storage and add a response config source without changing the observation pipeline or the consumer's interpretation of v1 messages. Start with the ordered slices in the [implementation and release plan](04-implementation-and-release-plan.md).
