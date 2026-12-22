# StreamRS consumer integration contract

[System design](01-system-design.md) · [Client design](02-runelite-client-design.md) · [Implementation and release plan](04-implementation-and-release-plan.md)

StreamRS **0.3.0-rc.1** uses wire version **1** and catalog version **1**. The [config reference](07-rc-config-reference.md) lists the supported event profiles, fields, predicates, and evidence eligibility for this build.

## Delivery transports

[Config schema 2](live.md) selects a WebSocket receiver. It uses the same schema 1 submission, receipt and permission streams as POST. A config offer can also arrive between batches.

## Roles and HTTP exchanges

A consumer can be any application that speaks this protocol. A config publisher chooses catalog events, predicates, reporting callbacks, and eligible evidence. A receiver at the player-approved webhook URL accepts submissions and returns message acknowledgments. The consumer owns debouncing, gameplay correlation, scoring, participant enrollment, retention, and forwarding. StreamRS observations describe the signals the client received from RuneLite.

| Exchange | v1 behavior |
| --- | --- |
| GET the player-entered config URL | Return HTTP 200 with UTF-8 `application/json` and a complete config. The client fetches on entry or change, startup, and explicit refresh. Fetch requests carry no account ID, observation data, or upload credential. |
| POST the exact approved `uploadUrl` | Send one JSON submission, or a multipart submission when an observation includes a PNG. Observations, aggregate summaries, permission notices, gap reports, heartbeats and config receipts share this endpoint. |
| HTTP 200 submission response | Return UTF-8 `application/json` with the submitted envelope ID and one acknowledgment per submitted message. The client also reads optional sidebar status and an optional complete replacement config. |

Use HTTPS with standard certificate validation. Reject redirects and URI user information or fragments on both exchanges. Canonicalize scheme and host case and the effective port. Preserve the encoded path and query when binding authorization to a URL. Keep raw queries out of logs. An endpoint on a distinct origin is eligible after the sidebar discloses and the player approves the actual upload URL. The plugin accepts HTTPS only. The test launcher, which is not part of the plugin, also admits HTTP on the literal loopback addresses `127.0.0.1` and `[::1]`. The local fixture serves configs, records POSTs, and returns configurable responses.

The full catalog, including evidence, is available to any receiver the player approves. A response-delivered replacement that widens categories or snapshot scope waits for a new approval.

For a PNG submission, use `multipart/form-data`. The first part is named `submission` and contains the UTF-8 JSON envelope with content type `application/json`. Each PNG part has content type `image/png` and a form field name equal to its manifest `attachmentId`. Require a one-to-one match with the screenshot manifests and check the declared byte length. JSON-only submissions carry the envelope directly as `application/json`. Equipment and inventory evidence are inline JSON.

## Config and rule meaning

| Field | Meaning |
| --- | --- |
| `schemaVersion`, `catalogVersion` | Wire version and reviewed event catalog version. v1 defines wire version 1. Consumers use the catalog version documented by the target build. |
| `eventId`, `uploadUrl` | Opaque consumer event key and exact receiver endpoint. Together with the config URL they form the event side of the client's local approval binding. |
| `configNonce` | Opaque publisher-chosen identifier for this immutable config revision. Use a fresh random value for changed content and compare by equality. |
| `offeredCategories` | Full set that this event may ask the player to authorize. Active scope is derived from current rules, validator-approved actions, and local choices. |
| `rules[]` | Each rule has a unique `id`, a stable catalog `event` key, and conditions in `where`. Choose one of `output` or `callback`. An observation rule can request eligible `evidence` actions. |
| `where[]` | Each clause names a field, operator, and typed value. All clauses must match. A missing field fails its clause. The event validator decides which fields support each operator. |
| `output[]` | Each mapping selects a documented exportable field and names its destination path under that rule ID. An empty array requests a match-only observation. Conflicting paths and duplicate destinations are invalid. |
| `callback` | A `Webhook` template or a windowed `Count`, `Sum`, `Max`, or `Distinct` report. |
| `evidence[]` | Request compatible built-in actions. Base observation consent, evidence-category consent, catalog eligibility, and the available client budget govern actual attachment. Screenshot chat visibility is set by the player in RuneLite and has no field in this protocol. |

`matches` performs full-string RE2/J matching on eligible text. A clause may bind positive group indices to event-defined typed capture fields. Each capture field binds at most once per rule. A missing or malformed capture makes the rule miss. `eq` and `ne` compare typed values without coercion and use case-sensitive equality for strings. `ieq` compares eligible strings without regard to case. `lt`, `lte`, `gt`, and `gte` apply to reviewed integer fields.

### Webhook projection

Set `callback.type` to `Webhook` and `callback.url` to the exact canonical `uploadUrl`. The `template` is a JSON object whose leaves are references such as `{"$field":"message_type"}`. Nested objects choose member names and paths. Each field keeps its JSON type, including whole item-stack arrays. The plugin omits missing fields and their empty parents. An empty root requests a match-only observation. The `output` shorthand builds the same shape and inherits `uploadUrl`.

The common submission envelope carries one observation for an eligible event with one projection per matching Webhook rule under `outputs`. The client performs each eligible evidence action at most once for that observation. For a complete HTTPS example with a nested projection, a typed bark capture, and count and sum callbacks, see the [public forestry config](../fixtures/rc-public.json). The [loopback catalog config](../fixtures/rc-reference.json) also exercises NPC hits, equipment and inventory changes, loot, XP, region changes, and evidence.

### Aggregate summaries

Windowed callbacks use a fixed UTC interval with inclusive start and exclusive end. The window length is an integer from 60 through 3,600 seconds, aligned to multiples of that length since the Unix epoch. `Count` counts eligible matches. `Sum` and `Max` take an exportable integer field. `Distinct` takes an exportable integer, string, or boolean field and returns the first 64 distinct values in first-seen order. Its `truncated` flag indicates an additional distinct value beyond the cap.

An aggregate-only rule contributes before observation admission. It emits one summary for a window with a contribution. A missing selected field contributes nothing. Local approval and category permission govern accumulation and delivery. A same-receiver activation, account change, or plugin suspend can queue completed windows under the previous valid approval. Activation, restarting or disabling the plugin, changing accounts or destinations, stopping sharing, and expiry discard windows that are still open. Blocking a category discards its open windows and queued summaries. A queued summary keeps its ID, timestamp, config nonce, window and value through authorized retries and rebatching. [Field and callback reference](07-rc-config-reference.md#windowed-callbacks)

## Submissions and message identity

| Field or message | Meaning |
| --- | --- |
| `submissionId`, `createdAt` | Stable ID and UTC creation time of the prepared request. Retry the unchanged envelope with the same ID and time. A changed members list or active nonce creates a new envelope ID and time. |
| `eventId`, `participantId`, `configNonce` | Consumer event, random participant UUID scoped to the approval binding, and active config nonce at envelope preparation. |
| `playerName`, `accountHash` | The player's current username, with non-breaking spaces changed to normal spaces, and RuneLite's signed 64-bit account hash as a decimal string. A string avoids the precision loss a JSON number has in JavaScript. A rename keeps the hash, so match players by `accountHash`. Both are always sent. The player approves them with the rest of the sharing, and an approval given before this field existed has to be renewed. A batch saved across a restart resends the same name. |
| `observation` | Stable message ID, UTC capture time, session ID and sequence, the event type, the matched config nonce, matching rule IDs, projections keyed by those IDs, and available authorized evidence. |
| `aggregate_summary` | The event type, rule ID, lower-case callback, config nonce for the window, window bounds, and typed value. A distinct summary also has `truncated`. |
| `permission_snapshot` | Initial permission state for all disclosed categories or a full resync after scope expansion or reapproval. |
| `permission_change` | One changed category and its new allowed or blocked state. `permissionSeq` increases across snapshots and changes for the binding and survives restarts. |
| `gap_report` | Nonnegative counts of dropped observations and omitted evidence. `aggregateSummariesDropped` appears when one or more summaries were dropped. |
| `heartbeat` | The plugin version and the config nonce active when the heartbeat was created. Includes boolean `lootTrackerActive` only for requested and authorized `activity_loot`. False signals incomplete coverage. Absence gives no coverage information. |
| `config_receipt` | The outcome of a replacement in a current submission response or a WebSocket offer. See [config activation receipts](#config-activation-receipts). |

All messages have a stable `id` and original UTC `createdAt`. Observations and aggregate summaries include the permission revision in effect at admission in `permissionSeq`. The receiver should apply at least that revision before processing either kind. A permission change can revoke a category whose older observations or summaries already reached the receiver. Retention and handling of accepted data are consumer policy. Keep rule revisions available by event ID and nonce for the replay period. For combat correlations, use explicitly projected fields alongside the observation's session and sequence fields. Parse integer counts and sums with sufficient precision for the application.

### Recorded submission

This JSON-only body follows the public forestry config and contains the original permission snapshot, a bark award observation, and its window summary. A brief delivery outage can put the three messages in one batch.

```json
{
  "schemaVersion": 1,
  "submissionId": "b8769b43-5ccd-4e3d-88ce-a1c9260e4980",
  "createdAt": "2026-12-11T14:31:05Z",
  "eventId": "forestry-demo",
  "participantId": "23e832b9-f418-4931-9cd9-1a7cdcbd4943",
  "playerName": "Example Player",
  "accountHash": "-8421398160211398125",
  "configNonce": "forestry-1",
  "messages": [
    {
      "kind": "permission_snapshot",
      "id": "8f34299b-42fe-460a-bd65-ee7d691807f7",
      "createdAt": "2026-12-11T14:29:59Z",
      "permissionSeq": 1,
      "categories": {"game_messages": true}
    },
    {
      "kind": "observation",
      "id": "cd7817e4-730c-42d5-877d-c5221d424374",
      "createdAt": "2026-12-11T14:30:00Z",
      "eventType": "game_message",
      "sessionId": "75f90409-a6ef-4d5e-b74a-e56105e4a9a6",
      "sequence": 1,
      "permissionSeq": 1,
      "matchedConfigNonce": "forestry-1",
      "matchingRuleIds": ["bark-award"],
      "outputs": {"bark-award": {"bark": {"quantity": 42}, "source": {"message_type": "SPAM"}}},
      "evidence": []
    },
    {
      "kind": "aggregate_summary",
      "id": "605318fb-281f-4b80-b965-1eb6a25e1293",
      "createdAt": "2026-12-11T14:31:00Z",
      "eventType": "game_message",
      "ruleId": "bark-per-minute",
      "configNonce": "forestry-1",
      "permissionSeq": 1,
      "callback": "sum",
      "windowStart": "2026-12-11T14:30:00Z",
      "windowEnd": "2026-12-11T14:31:00Z",
      "value": 42
    }
  ]
}
```

## Receipts and retry

Deduplicate by `(eventId, participantId, message.id)`. A receiver commits an idempotency record and the associated application work, or a durable reference to that work, before it reports `accepted`. A repeated immutable message receives `duplicate`. A message ID tied to different content receives `rejected` with a conflict code. Process the permission stream in order and treat observations and aggregate summaries as a shared ordered stream. A transient failure calls for `retry` on the later entries of the affected stream in that batch. Also mark later observations, aggregate summaries and config receipts `retry` when an earlier permission notice in the same batch receives `retry` or `rejected`. Hold gameplay messages whose permission revision has yet to be accepted. Unrecognized, omitted or repeated acknowledgment IDs make the response invalid and leave that submission queued for retry.

Matching callbacks with identical payloads can have different message IDs. The receiver can accept each message and apply application-level debouncing separately. For example, ground loot and script-reported loot can both reach the same webhook, and the receiver decides whether they count toward the same drop.

| Disposition | Client action |
| --- | --- |
| `accepted` or `duplicate` | Remove the message from the queue. |
| `retry` | Retain the identical message for bounded retry and preserve stream order. |
| `rejected` | Remove the message, surface a bounded local reason, and report an applicable drop count. A terminal permission-message failure pauses uploads until the player reapproves and a full snapshot can resync the consumer. |

Use HTTP 429 or 5xx for a recoverable envelope-level failure, with `Retry-After` where appropriate. A timeout, transport error, or invalid HTTP 200 body is also recoverable. Other HTTP failures pause dispatch for that binding and surface the reason locally. The receiver should return HTTP 200 with per-message results once it has interpreted a valid envelope. Omit `status` when there is no status to display. A stale response may reconcile its original messages in the same authorization context. Only a response for the active base nonce and generation can apply status or a replacement. The client validates these optional fields independently of message acknowledgments.

### Recorded response

The recorder can return this response after an intentional lost acknowledgment for the same submission.

```json
{
  "schemaVersion": 1,
  "submissionId": "b8769b43-5ccd-4e3d-88ce-a1c9260e4980",
  "receipts": [
    {"id": "8f34299b-42fe-460a-bd65-ee7d691807f7", "result": "duplicate"},
    {"id": "cd7817e4-730c-42d5-877d-c5221d424374", "result": "duplicate"},
    {"id": "605318fb-281f-4b80-b965-1eb6a25e1293", "result": "duplicate"}
  ]
}
```

## Config activation receipts

A receiver can include a full `replacementConfig` in a valid submission response. The client queues a `config_receipt` as soon as it determines the outcome, including during an exchange with zero gameplay matches. The message reports the active nonce at that decision. An approved or pending candidate carries its candidate nonce. A rejected candidate carries a nonce only when an unambiguous, valid nonce is readable. A server can use the [loopback replacement response](../fixtures/rc-replacement-response.json) with the fixture.

| `outcome` | `reason` | Meaning |
| --- | --- | --- |
| `active` | Omitted | The candidate is active and the two nonces are equal. |
| `pending_approval` | `sharing_scope` | The candidate requests additional categories or full-container scope. |
| `pending_approval` | `receiver_change` | The candidate changes the event or receiver endpoint. |
| `rejected` | `invalid_config` | The candidate failed config validation. |
| `rejected` | `nonce_conflict` | A known config with the same nonce has different content. |

The pending outcome goes to the currently approved endpoint. Local approval by the account that received the response queues the active outcome for the approved candidate binding. A binding change purges unsent records from the old binding. The pending review lives for the plugin session. The server can reoffer the replacement after a restart. Direct config GETs carry no activation receipt.

Config receipts share the existing durable queue and acknowledgment protocol. The client remembers 256 recent outcome, candidate nonce and active nonce tuples per binding and allows up to 16 queued config receipts per binding within the shared queue limits. The receiver acknowledges them by message ID just like other messages. Category blocks govern gameplay while the current binding and account consent govern config receipts. Opting out, expiry, or a binding requiring reapproval suppresses dispatch.

```json
{
  "kind": "config_receipt",
  "id": "4dfc9492-9a5d-4ae8-847a-874a196dad53",
  "createdAt": "2026-12-11T14:32:00Z",
  "candidateConfigNonce": "rc-reference-2",
  "activeConfigNonce": "rc-reference-2",
  "outcome": "active"
}
```

## Validation

Reject config snapshots containing unknown structure, duplicate JSON keys, unknown catalog entries, unsupported combinations, or inputs that exceed the build's ceilings. An empty rules list is valid. Validate both config sources through the same parser and catalog. Parse the response envelope and acknowledgments first. Validate optional response fields independently before applying them. An invalid replacement in an otherwise valid current response yields a rejection receipt.

| Limit | RC maximum |
| --- | --- |
| Config and response | 64 KiB config and 128 KiB response after decompression. Config JSON nesting up to 16. |
| Rule count and clauses | 64 rules per config, 16 per event type and 8 clauses per rule. The client checks the per-event limit across all callback types. |
| Text and pattern | 2,048 UTF-8 bytes of source message, 512 after normalization, 256 per regex or string operand and 4,096 compiled RE2/J instructions. |
| Projection | 16 requested fields per rule and 4 path segments of at most 32 characters each. There is no separate byte limit on a rule's projection or the complete observation `outputs` object. |
| Submission | 64 messages and 4 MiB serialized body. Up to two PNGs per submission and one per observation. Each PNG may be up to 4 MiB minus 16 KiB (4,177,920 bytes). |
| Sidebar status | 200 Unicode code points and 800 UTF-8 bytes of plain text. The client ignores blank status and status containing control or format characters. |

The following Draft 2020-12 schema checks wire shapes. Use the definitions for fixture configs, submission envelopes, responses and individual messages. The client separately checks endpoint trust, catalog and profile eligibility, uniqueness by property, aggregate alignment, projection depth and total reference count, message and acknowledgment membership, participant consent, and byte limits. At runtime the client validates the response envelope and acknowledgments independently of the optional fields. [JSON Schema Draft 2020-12](https://json-schema.org/draft/2020-12)

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "StreamRS 0.3.0-rc.3 HTTP wire objects",
  "oneOf": [
    {"$ref": "#/$defs/config"},
    {"$ref": "#/$defs/submission"},
    {"$ref": "#/$defs/response"}
  ],
  "$defs": {
    "version": {"const": 1},
    "token": {"type": "string", "pattern": "^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$"},
    "field": {"type": "string", "pattern": "^[a-z][a-z0-9_]{0,31}$"},
    "endpoint": {"type": "string", "format": "uri", "maxLength": 2048},
    "integer": {"type": "integer", "minimum": -2147483648, "maximum": 2147483647},
    "uuid": {"type": "string", "format": "uuid"},
    "time": {"type": "string", "format": "date-time", "pattern": "Z$"},
    "positive": {"type": "integer", "minimum": 1, "maximum": 9007199254740991},
    "count": {"type": "integer", "minimum": 0, "maximum": 9007199254740991},
    "category": {
      "enum": ["game_messages", "loot", "activity_loot", "combat", "xp", "location",
               "equipment", "inventory", "varbits", "varplayers", "screenshots"]
    },
    "action": {"enum": ["screenshot", "equipment", "inventory", "watermark"]},
    "event": {
      "enum": ["game_message", "npc_ground_loot", "server_npc_loot", "activity_loot", "npc_hit", "actor_death",
               "skill_xp", "region_transition", "equipment_changed", "inventory_changed", "varbit_changed",
               "varplayer_changed"]
    },
    "categories": {
      "type": "object",
      "minProperties": 1,
      "propertyNames": {"$ref": "#/$defs/category"},
      "additionalProperties": {"type": "boolean"}
    },
    "clause": {
      "type": "object",
      "required": ["field", "op", "value"],
      "properties": {
        "field": {"$ref": "#/$defs/field"},
        "op": {"enum": ["eq", "ne", "ieq", "lt", "lte", "gt", "gte", "matches", "in"]},
        "value": {"oneOf": [{"type": "string", "maxLength": 256}, {"$ref": "#/$defs/integer"},
                            {"type": "boolean"}, {"type": "array", "minItems": 1, "maxItems": 64,
                              "items": {"type": "integer", "minimum": 1, "maximum": 2147483647}}]},
        "captures": {
          "type": "object",
          "minProperties": 1,
          "propertyNames": {"enum": ["quantity", "item_kind"]},
          "additionalProperties": {"type": "integer", "minimum": 1, "maximum": 16}
        }
      },
      "additionalProperties": false,
      "allOf": [
        {
          "if": {"properties": {"op": {"const": "matches"}}},
          "then": {"properties": {
            "field": {"enum": ["text", "source", "skill", "message_type", "item_kind"]},
            "value": {"type": "string", "minLength": 1}
          }},
          "else": {"not": {"required": ["captures"]}}
        },
        {
          "if": {"properties": {"op": {"const": "in"}}},
          "then": {"properties": {"field": {"enum": ["item_id", "npc_id", "varbit_id", "varplayer_id", "from_region_id", "to_region_id"]}, "value": {"type": "array"}}},
          "else": {"properties": {"value": {"not": {"type": "array"}}}}
        },
        {
          "if": {"properties": {"op": {"enum": ["lt", "lte", "gt", "gte"]}}},
          "then": {"properties": {"value": {"$ref": "#/$defs/integer"}}}
        },
        {
          "if": {"properties": {"op": {"const": "ieq"}}},
          "then": {"properties": {"value": {"type": "string"}}}
        }
      ]
    },
    "outputField": {
      "type": "object",
      "required": ["field", "path"],
      "properties": {
        "field": {"$ref": "#/$defs/field"},
        "path": {
          "type": "array", "minItems": 1, "maxItems": 4,
          "items": {"$ref": "#/$defs/field"}
        }
      },
      "additionalProperties": false
    },
    "templateNode": {
      "oneOf": [
        {
          "type": "object",
          "required": ["$field"],
          "properties": {"$field": {"$ref": "#/$defs/field"}},
          "additionalProperties": false
        },
        {
          "type": "object",
          "minProperties": 1,
          "maxProperties": 16,
          "propertyNames": {"$ref": "#/$defs/field"},
          "additionalProperties": {"$ref": "#/$defs/templateNode"}
        }
      ]
    },
    "reportingCallback": {
      "oneOf": [
        {
          "type": "object",
          "required": ["type", "url", "template"],
          "properties": {
            "type": {"const": "Webhook"},
            "url": {"$ref": "#/$defs/endpoint"},
            "template": {
              "type": "object",
              "maxProperties": 16,
              "propertyNames": {"$ref": "#/$defs/field"},
              "additionalProperties": {"$ref": "#/$defs/templateNode"}
            }
          },
          "additionalProperties": false
        },
        {
          "type": "object",
          "required": ["type", "windowSeconds"],
          "properties": {
            "type": {"enum": ["Count", "Sum", "Max", "Distinct"]},
            "windowSeconds": {"type": "integer", "minimum": 60, "maximum": 3600},
            "field": {"$ref": "#/$defs/field"}
          },
          "if": {"properties": {"type": {"const": "Count"}}},
          "then": {"not": {"required": ["field"]}},
          "else": {"required": ["field"]},
          "additionalProperties": false
        }
      ]
    },
    "rule": {
      "type": "object",
      "required": ["id", "event", "where"],
      "properties": {
        "id": {"$ref": "#/$defs/token"},
        "event": {"$ref": "#/$defs/event"},
        "where": {
          "type": "array", "minItems": 1, "maxItems": 8,
          "items": {"$ref": "#/$defs/clause"}
        },
        "output": {
          "type": "array", "maxItems": 16, "items": {"$ref": "#/$defs/outputField"}
        },
        "callback": {"$ref": "#/$defs/reportingCallback"},
        "evidence": {
          "type": "array", "uniqueItems": true, "maxItems": 4,
          "items": {"$ref": "#/$defs/action"}
        }
      },
      "oneOf": [{"required": ["output"]}, {"required": ["callback"]}],
      "if": {
        "required": ["callback"],
        "properties": {"callback": {"properties": {"type": {"enum": ["Count", "Sum", "Max", "Distinct"]}}}}
      },
      "then": {"properties": {"evidence": {"maxItems": 0}}},
      "additionalProperties": false
    },
    "config": {
      "type": "object",
      "required": ["schemaVersion", "catalogVersion", "eventId", "uploadUrl",
                   "configNonce", "offeredCategories", "rules"],
      "properties": {
        "schemaVersion": {"$ref": "#/$defs/version"},
        "catalogVersion": {"enum": [1, 2]},
        "eventId": {"$ref": "#/$defs/token"},
        "uploadUrl": {"$ref": "#/$defs/endpoint"},
        "configNonce": {"$ref": "#/$defs/token"},
        "offeredCategories": {
          "type": "array", "minItems": 1, "uniqueItems": true,
          "items": {"$ref": "#/$defs/category"}
        },
        "rules": {"type": "array", "maxItems": 64, "items": {"$ref": "#/$defs/rule"}}
      },
      "additionalProperties": false
    },
    "messageBase": {
      "type": "object",
      "required": ["kind", "id", "createdAt"],
      "properties": {
        "kind": {"type": "string"},
        "id": {"$ref": "#/$defs/uuid"},
        "createdAt": {"$ref": "#/$defs/time"}
      }
    },
    "stack": {
      "type": "object",
      "required": ["slot", "itemId", "quantity"],
      "properties": {
        "slot": {"type": "integer", "minimum": 0, "maximum": 63},
        "itemId": {"type": "integer", "minimum": 1, "maximum": 2147483647},
        "quantity": {"type": "integer", "minimum": 1, "maximum": 2147483647}
      },
      "additionalProperties": false
    },
    "screenshot": {
      "type": "object",
      "required": ["kind", "attachmentId", "contentType", "bytes"],
      "properties": {
        "kind": {"const": "screenshot"},
        "attachmentId": {"$ref": "#/$defs/uuid"},
        "contentType": {"const": "image/png"},
        "bytes": {"type": "integer", "minimum": 1, "maximum": 4177920}
      },
      "additionalProperties": false
    },
    "container": {
      "type": "object",
      "required": ["kind", "status"],
      "properties": {
        "kind": {"enum": ["equipment", "inventory"]},
        "status": {"enum": ["available", "unavailable"]},
        "items": {"type": "array", "maxItems": 64, "items": {"$ref": "#/$defs/stack"}}
      },
      "if": {"properties": {"status": {"const": "available"}}},
      "then": {"required": ["items"]},
      "else": {"not": {"required": ["items"]}},
      "additionalProperties": false
    },
    "observation": {
      "allOf": [
        {"$ref": "#/$defs/messageBase"},
        {
          "required": ["eventType", "sessionId", "sequence", "permissionSeq",
                       "matchedConfigNonce", "matchingRuleIds", "outputs", "evidence"],
          "properties": {
            "kind": {"const": "observation"},
            "eventType": {"$ref": "#/$defs/event"},
            "sessionId": {"$ref": "#/$defs/uuid"},
            "sequence": {"$ref": "#/$defs/positive"},
            "permissionSeq": {"$ref": "#/$defs/positive"},
            "matchedConfigNonce": {"$ref": "#/$defs/token"},
            "matchingRuleIds": {
              "type": "array", "minItems": 1, "maxItems": 16, "uniqueItems": true,
              "items": {"$ref": "#/$defs/token"}
            },
            "outputs": {
              "type": "object", "minProperties": 1, "maxProperties": 16,
              "propertyNames": {"$ref": "#/$defs/token"},
              "additionalProperties": {"type": "object"}
            },
            "evidence": {
              "type": "array", "maxItems": 3,
              "items": {"oneOf": [
                {"$ref": "#/$defs/screenshot"}, {"$ref": "#/$defs/container"}
              ]}
            }
          }
        }
      ],
      "unevaluatedProperties": false
    },
    "aggregateSummary": {
      "allOf": [
        {"$ref": "#/$defs/messageBase"},
        {
          "required": ["eventType", "ruleId", "callback", "configNonce", "permissionSeq",
                       "windowStart", "windowEnd", "value"],
          "properties": {
            "kind": {"const": "aggregate_summary"},
            "eventType": {"$ref": "#/$defs/event"},
            "ruleId": {"$ref": "#/$defs/token"},
            "callback": {"enum": ["count", "sum", "max", "distinct"]},
            "configNonce": {"$ref": "#/$defs/token"},
            "permissionSeq": {"$ref": "#/$defs/positive"},
            "windowStart": {"$ref": "#/$defs/time"},
            "windowEnd": {"$ref": "#/$defs/time"},
            "value": {},
            "truncated": {"type": "boolean"}
          },
          "oneOf": [
            {
              "properties": {"callback": {"const": "count"}, "value": {"type": "integer", "minimum": 1}},
              "not": {"required": ["truncated"]}
            },
            {
              "properties": {"callback": {"const": "sum"}, "value": {"type": "integer"}},
              "not": {"required": ["truncated"]}
            },
            {
              "properties": {"callback": {"const": "max"}, "value": {"$ref": "#/$defs/integer"}},
              "not": {"required": ["truncated"]}
            },
            {
              "required": ["truncated"],
              "properties": {
                "callback": {"const": "distinct"},
                "value": {
                  "type": "array", "minItems": 1, "maxItems": 64, "uniqueItems": true,
                  "items": {"oneOf": [{"$ref": "#/$defs/integer"}, {"type": "boolean"},
                                      {"type": "string", "maxLength": 512}]}
                }
              },
              "if": {"properties": {"truncated": {"const": true}}},
              "then": {"properties": {"value": {"minItems": 64}}}
            }
          ]
        }
      ],
      "unevaluatedProperties": false
    },
    "permissionSnapshot": {
      "allOf": [
        {"$ref": "#/$defs/messageBase"},
        {
          "required": ["permissionSeq", "categories"],
          "properties": {
            "kind": {"const": "permission_snapshot"},
            "permissionSeq": {"$ref": "#/$defs/positive"},
            "categories": {"$ref": "#/$defs/categories"}
          }
        }
      ],
      "unevaluatedProperties": false
    },
    "permissionChange": {
      "allOf": [
        {"$ref": "#/$defs/messageBase"},
        {
          "required": ["permissionSeq", "category", "allowed"],
          "properties": {
            "kind": {"const": "permission_change"},
            "permissionSeq": {"$ref": "#/$defs/positive"},
            "category": {"$ref": "#/$defs/category"},
            "allowed": {"type": "boolean"}
          }
        }
      ],
      "unevaluatedProperties": false
    },
    "gapReport": {
      "allOf": [
        {"$ref": "#/$defs/messageBase"},
        {
          "required": ["observationsDropped", "attachmentsOmitted"],
          "properties": {
            "kind": {"const": "gap_report"},
            "observationsDropped": {"$ref": "#/$defs/count"},
            "attachmentsOmitted": {"$ref": "#/$defs/count"},
            "aggregateSummariesDropped": {"$ref": "#/$defs/positive"}
          }
        }
      ],
      "unevaluatedProperties": false
    },
    "heartbeat": {
      "allOf": [
        {"$ref": "#/$defs/messageBase"},
        {
          "required": ["pluginVersion", "configNonce"],
          "properties": {
            "kind": {"const": "heartbeat"},
            "pluginVersion": {"type": "string", "minLength": 1, "maxLength": 64},
            "lootTrackerActive": {"type": "boolean"},
            "configNonce": {"$ref": "#/$defs/token"}
          }
        }
      ],
      "unevaluatedProperties": false
    },
    "configReceipt": {
      "allOf": [
        {"$ref": "#/$defs/messageBase"},
        {
          "required": ["outcome", "activeConfigNonce"],
          "properties": {
            "kind": {"const": "config_receipt"},
            "outcome": {"enum": ["active", "pending_approval", "rejected"]},
            "activeConfigNonce": {"$ref": "#/$defs/token"},
            "candidateConfigNonce": {"$ref": "#/$defs/token"},
            "reason": {"$ref": "#/$defs/field"}
          },
          "oneOf": [
            {
              "required": ["candidateConfigNonce"],
              "properties": {"outcome": {"const": "active"}},
              "not": {"required": ["reason"]}
            },
            {
              "required": ["candidateConfigNonce", "reason"],
              "properties": {"outcome": {"const": "pending_approval"},
                             "reason": {"enum": ["sharing_scope", "receiver_change"]}}
            },
            {
              "required": ["reason"],
              "properties": {"outcome": {"const": "rejected"},
                             "reason": {"enum": ["invalid_config", "nonce_conflict"]}},
              "if": {"properties": {"reason": {"const": "nonce_conflict"}}},
              "then": {"required": ["candidateConfigNonce"]}
            }
          ]
        }
      ],
      "unevaluatedProperties": false
    },
    "submission": {
      "type": "object",
      "required": ["schemaVersion", "submissionId", "createdAt", "eventId",
                   "participantId", "playerName", "accountHash", "configNonce", "messages"],
      "properties": {
        "schemaVersion": {"$ref": "#/$defs/version"},
        "submissionId": {"$ref": "#/$defs/uuid"},
        "createdAt": {"$ref": "#/$defs/time"},
        "eventId": {"$ref": "#/$defs/token"},
        "participantId": {"$ref": "#/$defs/uuid"},
        "playerName": {"type": "string", "minLength": 1, "maxLength": 64},
        "accountHash": {"type": "string", "pattern": "^-?[0-9]{1,19}$"},
        "configNonce": {"$ref": "#/$defs/token"},
        "messages": {
          "type": "array", "minItems": 1, "maxItems": 64,
          "items": {"oneOf": [
            {"$ref": "#/$defs/observation"}, {"$ref": "#/$defs/aggregateSummary"},
            {"$ref": "#/$defs/permissionSnapshot"}, {"$ref": "#/$defs/permissionChange"},
            {"$ref": "#/$defs/gapReport"}, {"$ref": "#/$defs/heartbeat"},
            {"$ref": "#/$defs/configReceipt"}
          ]}
        }
      },
      "additionalProperties": false
    },
    "receipt": {
      "type": "object",
      "required": ["id", "result"],
      "properties": {
        "id": {"$ref": "#/$defs/uuid"},
        "result": {"enum": ["accepted", "duplicate", "retry", "rejected"]},
        "code": {"$ref": "#/$defs/field"}
      },
      "additionalProperties": false
    },
    "response": {
      "type": "object",
      "required": ["schemaVersion", "submissionId", "receipts"],
      "properties": {
        "schemaVersion": {"$ref": "#/$defs/version"},
        "submissionId": {"$ref": "#/$defs/uuid"},
        "receipts": {
          "type": "array", "minItems": 1, "maxItems": 64,
          "items": {"$ref": "#/$defs/receipt"}
        },
        "status": {"type": "string", "minLength": 1, "maxLength": 200},
        "replacementConfig": {"$ref": "#/$defs/config"}
      },
      "additionalProperties": false
    }
  }
}
```
