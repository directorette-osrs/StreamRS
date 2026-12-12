# StreamRS consumer integration contract

[System design](01-system-design.md) · [Client design](02-runelite-client-design.md) · [Implementation and release plan](04-implementation-and-release-plan.md)

## Roles and HTTP exchanges

A consumer can be any application that speaks this protocol. A config publisher chooses catalog events, predicates, output fields, and optional built-in actions such as screenshot capture. A receiver at the player-approved webhook URL accepts submissions and returns receipts. The consumer owns debouncing, gameplay correlation, scoring, participant enrollment, retention, and forwarding. StreamRS observations describe the signals the client received from RuneLite.

| Exchange | v1 behavior |
| --- | --- |
| GET the player-entered config URL | Return HTTP 200 with UTF-8 `application/json` and a complete config. The client fetches on entry or change, startup, and explicit refresh. Fetch requests carry no account ID, observation data, or upload credential. |
| POST the exact approved `uploadUrl` | Send one JSON submission, or a multipart submission when an observation includes a PNG. Use the same endpoint for observations, permission notices, aggregate gap reports, and Beta heartbeats. |
| HTTP 200 submission response | Return UTF-8 `application/json` with the submitted envelope ID and one receipt per submitted message. Beta also reads optional bounded sidebar status and an optional complete replacement config. |

Use HTTPS with standard certificate validation. Reject redirects and URI user information or fragments on both exchanges. Canonicalize scheme and host case and the effective port. Preserve the encoded path and query when binding authorization to a URL. Never log raw queries. An endpoint on a distinct origin is eligible only after the sidebar discloses and the player approves the actual upload URL. The development profile admits HTTP on literal loopback addresses `127.0.0.1` and `[::1]`. The MVP development stub handles only config GETs. A separate in-process recorder verifies prepared POSTs.

For a PNG submission, use `multipart/form-data`. The first part is named `submission` and contains the UTF-8 JSON envelope with content type `application/json`. Each PNG part has content type `image/png` and a form field name equal to its manifest `attachmentId`. Require a one-to-one match with the screenshot manifests and check the declared byte length. JSON-only submissions carry the envelope directly as `application/json`. Equipment and inventory evidence are inline JSON.

## Config and rule meaning

| Field | Meaning |
| --- | --- |
| `schemaVersion`, `catalogVersion` | Wire version and reviewed event catalog version. v1 defines wire version 1. Consumers use the catalog version documented by the target build. |
| `eventId`, `uploadUrl` | Opaque consumer event key and exact receiver endpoint. Together with the config URL they form the event side of the client's local approval binding. |
| `configNonce` | Opaque publisher-chosen identifier for this immutable config revision. Use a fresh random value for changed content and compare by equality. |
| `offeredCategories` | Full set that this event may ask the player to authorize. Active scope is derived from current rules, validator-approved actions, and local choices. |
| `rules[]` | Each rule has a unique `id`, a stable catalog `event` key, conditions in `where`, an `output` mapping, and optional `evidence` actions. |
| `where[]` | Each clause names a field, operator, and typed value. All clauses must match. A missing field fails its clause. The event validator decides which fields support each operator. |
| `output[]` | Each mapping selects a documented exportable field and names its destination path under that rule ID. An empty array requests a match-only observation. Conflicting paths and duplicate destinations are invalid. |
| `evidence[]` | Request compatible built-in actions. Base observation consent, evidence-category consent, catalog eligibility, and the available client budget govern actual attachment. Screenshot chat visibility is set by the player in RuneLite and has no field in this protocol. |

`matches` performs full-string RE2/J matching on eligible text. A clause may bind positive group indices to event-defined typed capture fields. Each capture field binds at most once per rule. If a bound group is missing or its value fails typing, the rule does not match. `eq` and `ne` compare typed values without coercion. `lt`, `lte`, `gt`, and `gte` apply to reviewed integer fields. Some outputs can be structured, such as an adapter-defined array of item stacks. The output map selects that whole documented value. Runtime evaluation returns only the requested output paths and the standard observation envelope.

### Developer config A

This synthetic message fixture tests a typed capture and a shot-eligible positive match. The live build enables the screenshot action only for families and predicates in the reviewed catalog.

```json
{
  "schemaVersion": 1,
  "catalogVersion": 1,
  "eventId": "demo",
  "uploadUrl": "http://127.0.0.1:8765/recorded-submissions",
  "configNonce": "cfg-a-8b810fb7",
  "offeredCategories": ["game_messages", "combat", "screenshots"],
  "rules": [{
    "id": "wood-quantity",
    "event": "game_message",
    "where": [
      {"field": "message_type", "op": "eq", "value": "GAMEMESSAGE"},
      {"field": "text", "op": "matches", "value": "You receive ([1-9][0-9]{0,5}) yew logs\\.",
       "captures": {"quantity": 1}}
    ],
    "output": [
      {"field": "message_type", "path": ["source", "type"]},
      {"field": "quantity", "path": ["wood", "count"]}
    ],
    "evidence": ["screenshot"]
  }]
}
```

### Developer config B

The same build can switch to a new game-message filter and a typed death rule. These inputs are developer fixtures. The numeric selector and message family used in live play require catalog approval.

```json
{
  "schemaVersion": 1,
  "catalogVersion": 1,
  "eventId": "demo",
  "uploadUrl": "http://127.0.0.1:8765/recorded-submissions",
  "configNonce": "cfg-b-72e1a63f",
  "offeredCategories": ["game_messages", "combat", "screenshots"],
  "rules": [
    {
      "id": "herb-message",
      "event": "game_message",
      "where": [
        {"field": "text", "op": "eq", "value": "You gather a test herb."}
      ],
      "output": [{"field": "message_type", "path": ["source", "type"]}]
    },
    {
      "id": "npc-death",
      "event": "actor_death",
      "where": [{"field": "npc_id", "op": "eq", "value": 1234}],
      "output": [{"field": "npc_id", "path": ["npc", "id"]}]
    },
    {
      "id": "death-signal",
      "event": "actor_death",
      "where": [{"field": "npc_id", "op": "eq", "value": 1234}],
      "output": []
    }
  ]
}
```

Both death rules test the same field. Only `npc-death` requests its value. The payload can carry `"npc-death": {"npc": {"id": 1234}}` and `"death-signal": {}` under `outputs` for the same observation.

## Submissions and message identity

| Field or message | Meaning |
| --- | --- |
| `submissionId`, `createdAt` | Stable ID and UTC creation time of the prepared request. Retry the unchanged envelope with the same ID and time. A changed members list or active nonce creates a new envelope ID and time. |
| `eventId`, `participantId`, `configNonce` | Consumer event, random participant UUID scoped to the approval binding, and active config nonce at envelope preparation. The account key stays local. |
| `observation` | Stable message ID, UTC capture time, session ID and sequence, the event type, the matched config nonce, matching rule IDs, projections keyed by those IDs, and available authorized evidence. |
| `permission_snapshot` | Initial permission state for all disclosed categories or a full resync after scope expansion, reapproval, or an MVP restart. |
| `permission_change` | One changed category and its new allowed or blocked state. `permissionSeq` increases across snapshots and changes for the binding and survives restarts. |
| `gap_report` | Nonnegative counts of dropped observations and omitted evidence. Counts are aggregate and each report has its own stable message ID. |
| `heartbeat` | Beta. The plugin version and the config nonce active when the heartbeat was created. |

All messages have a stable `id` and an original UTC `createdAt`. An observation also includes the permission revision in effect at admission in `permissionSeq`. The receiver should apply at least that revision before processing the observation. A permission change can revoke a category whose older observations are still received or already committed. Retention and handling of accepted data are consumer policy. Keep rule revisions available by event ID and nonce for as long as queued messages can be replayed. For combat correlations, consume the explicitly projected fields alongside the standard session and sequence fields.

### Recorded submission

This JSON-only body follows config B. A preceding snapshot has authorized combat. The observation includes both matched rule IDs.

```json
{
  "schemaVersion": 1,
  "submissionId": "b8769b43-5ccd-4e3d-88ce-a1c9260e4980",
  "createdAt": "2026-12-11T14:30:05Z",
  "eventId": "demo",
  "participantId": "23e832b9-f418-4931-9cd9-1a7cdcbd4943",
  "configNonce": "cfg-b-72e1a63f",
  "messages": [
    {
      "kind": "permission_snapshot",
      "id": "8f34299b-42fe-460a-bd65-ee7d691807f7",
      "createdAt": "2026-12-11T14:29:59Z",
      "permissionSeq": 1,
      "categories": {"game_messages": true, "combat": true, "screenshots": false}
    },
    {
      "kind": "observation",
      "id": "cd7817e4-730c-42d5-877d-c5221d424374",
      "createdAt": "2026-12-11T14:30:00Z",
      "eventType": "actor_death",
      "sessionId": "75f90409-a6ef-4d5e-b74a-e56105e4a9a6",
      "sequence": 1,
      "permissionSeq": 1,
      "matchedConfigNonce": "cfg-b-72e1a63f",
      "matchingRuleIds": ["npc-death", "death-signal"],
      "outputs": {"npc-death": {"npc": {"id": 1234}}, "death-signal": {}},
      "evidence": []
    }
  ]
}
```

## Receipts and retry

Deduplicate by `(eventId, participantId, message.id)`. A receiver commits an idempotency record and the associated application work, or a durable reference to that work, before it reports `accepted`. A repeated immutable message receives `duplicate`. A message ID tied to different content receives `rejected` with a conflict code. Process the observation stream and permission stream in order. On a transient failure in either stream, mark later same-stream entries `retry` for that batch and hold observations whose permission revision has yet to be accepted. In the client, reconcile only receipts for IDs in that submission. Unrecognized, omitted, or repeated receipt IDs make the response invalid and leave the batch queued for retry.

Matching callbacks with identical payloads can have different message IDs. The receiver can accept each message and apply application-level debouncing separately. For example, ground loot and script-reported loot can both reach the same webhook, and the receiver decides whether they count toward the same drop.

| Disposition | Client action |
| --- | --- |
| `accepted` or `duplicate` | Remove the message from the queue. |
| `retry` | Retain the identical message for bounded retry and preserve stream order. |
| `rejected` | Remove the message, surface a bounded local reason, and report an applicable drop count. A terminal permission-message failure pauses uploads until the player reapproves and a full snapshot can resync the consumer. |

Use HTTP 429 or 5xx for a recoverable envelope-level failure, with `Retry-After` where appropriate. A timeout, transport error, or invalid HTTP 200 body is also recoverable. Other HTTP failures pause dispatch for that binding and surface the reason locally. The receiver should return HTTP 200 with per-message results once it has interpreted a valid envelope. Use an empty status field by omission. Beta may carry a short plain-text status and a full `replacementConfig`. A stale response may reconcile its original messages in the same authorization context. Only a response for the active base nonce and generation can apply status or a replacement. An invalid nested replacement or status is independently ignored after reconciliation of an otherwise valid response.

### Recorded response

The recorder can return this response after an intentional lost acknowledgment for the same submission.

```json
{
  "schemaVersion": 1,
  "submissionId": "b8769b43-5ccd-4e3d-88ce-a1c9260e4980",
  "receipts": [
    {"id": "8f34299b-42fe-460a-bd65-ee7d691807f7", "result": "duplicate"},
    {"id": "cd7817e4-730c-42d5-877d-c5221d424374", "result": "duplicate"}
  ]
}
```

## Validation and compatibility

Treat the limits below as proposed v1 client ceilings. Release limits can be lower after review. Reject config snapshots containing unknown structure, duplicate JSON keys, unknown catalog entries, unsupported combinations, or inputs that exceed the ceilings. An intentional empty rules list is valid. Validate both config sources through the same parser and catalog. Parse the response envelope and receipts first. Structurally and semantically validate optional response fields independently before applying them.

| Limit | Proposed v1 maximum |
| --- | --- |
| Config and response | 64 KiB config and 128 KiB response after decompression. Config JSON nesting up to 16. |
| Rule count and clauses | 64 rules per config, 16 per event type, 8 clauses per rule. |
| Text and pattern | 2,048 UTF-8 bytes of source message, 512 UTF-8 bytes after normalization, 256 UTF-8 bytes per regex, and four typed capture bindings per clause. |
| Projection | 16 requested fields per rule, 4 path segments of at most 32 characters each, 2 KiB of serialized projection per rule, 8 KiB for the complete observation `outputs` object. Validate a conservative worst-case per event type from allowed field sizes and path overhead. |
| Submission | 64 messages, 4 MiB serialized body, up to one PNG per observation at 4 MiB minus 16 KiB (4,177,920 bytes). |
| Sidebar status | 200 characters, rendered as plain text. |

The following Draft 2020-12 schema checks the full wire shapes. Test fixture configs, request bodies, and responses against the appropriate definition. Apply semantic validation after structural checks. Schema cannot establish endpoint trust, uniqueness by property, approved selectors and projection paths, timestamp lifecycle, message/receipt membership, participant consent, or serialized byte counts. For runtime responses, validate the required response fields and receipts while projecting optional fields out first, then validate each optional field separately. A build's catalog decides whether a well-formed event, action, or field is available. Reject unsupported wire and catalog versions while preserving the last valid authorized config. [JSON Schema Draft 2020-12](https://json-schema.org/draft/2020-12)

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "StreamRS v1 wire objects",
  "oneOf": [
    {"$ref": "#/$defs/config"},
    {"$ref": "#/$defs/submission"},
    {"$ref": "#/$defs/response"}
  ],
  "$defs": {
    "version": {"const": 1},
    "token": {"type": "string", "pattern": "^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$"},
    "field": {"type": "string", "pattern": "^[a-z][a-z0-9_]{0,31}$"},
    "uuid": {"type": "string", "format": "uuid"},
    "time": {"type": "string", "format": "date-time", "pattern": "Z$"},
    "positive": {"type": "integer", "minimum": 1, "maximum": 9007199254740991},
    "count": {"type": "integer", "minimum": 0, "maximum": 9007199254740991},
    "category": {
      "enum": ["game_messages", "loot", "combat", "xp", "location",
               "equipment", "inventory", "screenshots"]
    },
    "action": {"enum": ["screenshot", "equipment", "inventory", "watermark"]},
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
        "op": {"enum": ["eq", "ne", "lt", "lte", "gt", "gte", "matches"]},
        "value": {"type": ["string", "integer", "boolean"], "maxLength": 256},
        "captures": {
          "type": "object",
          "minProperties": 1,
          "maxProperties": 4,
          "propertyNames": {"$ref": "#/$defs/field"},
          "additionalProperties": {"type": "integer", "minimum": 1, "maximum": 16}
        }
      },
      "additionalProperties": false,
      "allOf": [
        {
          "if": {"properties": {"op": {"const": "matches"}}},
          "then": {"properties": {"value": {"type": "string", "minLength": 1}}},
          "else": {"not": {"required": ["captures"]}}
        },
        {
          "if": {"properties": {"op": {"enum": ["lt", "lte", "gt", "gte"]}}},
          "then": {"properties": {"value": {"type": "integer"}}}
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
    "rule": {
      "type": "object",
      "required": ["id", "event", "where", "output"],
      "properties": {
        "id": {"$ref": "#/$defs/token"},
        "event": {"$ref": "#/$defs/field"},
        "where": {
          "type": "array", "minItems": 1, "maxItems": 8,
          "items": {"$ref": "#/$defs/clause"}
        },
        "output": {
          "type": "array", "maxItems": 16, "items": {"$ref": "#/$defs/outputField"}
        },
        "evidence": {
          "type": "array", "uniqueItems": true, "maxItems": 4,
          "items": {"$ref": "#/$defs/action"}
        }
      },
      "additionalProperties": false
    },
    "config": {
      "type": "object",
      "required": ["schemaVersion", "catalogVersion", "eventId", "uploadUrl",
                   "configNonce", "offeredCategories", "rules"],
      "properties": {
        "schemaVersion": {"$ref": "#/$defs/version"},
        "catalogVersion": {"$ref": "#/$defs/positive"},
        "eventId": {"$ref": "#/$defs/token"},
        "uploadUrl": {"type": "string", "format": "uri", "maxLength": 2048},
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
        "slot": {"$ref": "#/$defs/count"},
        "itemId": {"$ref": "#/$defs/count"},
        "quantity": {"$ref": "#/$defs/positive"}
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
            "eventType": {"$ref": "#/$defs/field"},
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
            "attachmentsOmitted": {"$ref": "#/$defs/count"}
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
            "configNonce": {"$ref": "#/$defs/token"}
          }
        }
      ],
      "unevaluatedProperties": false
    },
    "submission": {
      "type": "object",
      "required": ["schemaVersion", "submissionId", "createdAt", "eventId",
                   "participantId", "configNonce", "messages"],
      "properties": {
        "schemaVersion": {"$ref": "#/$defs/version"},
        "submissionId": {"$ref": "#/$defs/uuid"},
        "createdAt": {"$ref": "#/$defs/time"},
        "eventId": {"$ref": "#/$defs/token"},
        "participantId": {"$ref": "#/$defs/uuid"},
        "configNonce": {"$ref": "#/$defs/token"},
        "messages": {
          "type": "array", "minItems": 1, "maxItems": 64,
          "items": {"oneOf": [
            {"$ref": "#/$defs/observation"}, {"$ref": "#/$defs/permissionSnapshot"},
            {"$ref": "#/$defs/permissionChange"}, {"$ref": "#/$defs/gapReport"},
            {"$ref": "#/$defs/heartbeat"}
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
        "status": {"type": "string", "maxLength": 200},
        "replacementConfig": {"$ref": "#/$defs/config"}
      },
      "additionalProperties": false
    }
  }
}
```
