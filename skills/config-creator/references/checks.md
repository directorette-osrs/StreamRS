# Delivery and validation

## Immediate output

`"output":[{"field":"xp_delta","path":["gain","xp"]}]` inherits `uploadUrl`. The equivalent explicit callback for a WSS receiver is

```json
{
  "type": "Webhook",
  "url": "wss://bingo.example/live",
  "template": {"gain": {"xp": {"$field": "xp_delta"}}}
}
```

The callback URL must match the approved destination including path and query. Use a URL up to 2,048 UTF-8 bytes without credentials or fragment. Template leaves are field references only. Allow 0–16 projections, paths of 1–4 names matching `[a-z][a-z0-9_]{0,31}`, no repeated or prefix-conflicting paths. An absent optional field is omitted.

One observation carries all immediate matches in `outputs` keyed by rule ID. Deduplicate retries by event, participant and message ID. If several matching rules represent alternatives for one tile, credit the observation once for that tile. Separate callbacks with new IDs may still need receiver-side reconciliation.

## Windowed callbacks

Use one `callback` instead of `output`. Choose windows only if delayed updates and possible loss of partial windows are acceptable.

| Callback | Keys in addition to `type` and `windowSeconds` | Meaning |
| --- | --- | --- |
| `Count` | None | One per matching observation |
| `Sum`, `Max` | `field` | Sum or maximum of an exportable integer |
| `Distinct` | `field` | First 64 unique exportable scalar values in order, with a truncation flag on overflow |

Use integer seconds 60–3600 aligned to the Unix epoch, inclusive start and exclusive end. Empty windows send nothing. Missing selected fields contribute nothing. Replacing a config, restarting or losing approval can discard open windows. Never combine immediate and summary credit for the same goal. A summary has a lower-case callback name and one `ruleId`. Verify support in the receiver.

## Loopback and evidence

For the development launch with literal loopback selection, config source and upload endpoint, use `127.0.0.1` or `[::1]`. HTTP matches schema 1 and WS matches schema 2. Never send production tokens to a fixture. For evidence, use only eligible immediate rules with local consent and include each evidence category in `offeredCategories`. HTTP is required for `screenshot` and its optional `watermark` (category `screenshots`). JSON `equipment` and `inventory` evidence share full container snapshots even over WS. Check the exact predicate requirements in `design/07-rc-config-reference.md` and `ObservationType.allows`. Evidence requests do not guarantee capture.

## Offline checks

Use JDK 11 and a populated Gradle and RuneLite cache. Run from the StreamRS root. These PowerShell commands check the bundled example without launching RuneLite or contacting either endpoint.

```powershell
if (!$env:JAVA_HOME) { $env:JAVA_HOME = "$HOME\.jdks\temurin-11.0.26" }
.\gradlew.bat --offline --quiet --console=plain "-PruneliteCache=$HOME\.runelite\repository2" checkConfig "-PconfigFile=skills/config-creator/assets/example.json" "-PcasesFile=skills/config-creator/assets/cases.json"
```

Substitute paths to the actual config and its own cases. Keep the PowerShell property arguments quoted. Omit `-PcasesFile` for compilation alone. Add `-Ploopback` only for development fixtures. On Unix use `./gradlew` and the appropriate cache path. If dependencies were resolved through Gradle instead, omit the launcher cache property. If the checkout predates `checkConfig`, use its tests with `EventConfig.parse` and `evaluate` or identify the missing check.

Use a separate file like [cases.json](../assets/cases.json). Each case is one independent synthetic adapter observation.

- Supply `event`, `fields` and the complete expected `outputs` map. Include all adapter fields listed in [events.md](events.md), except optional `world_view_id`. Pass pre-normalization text for messages. Never inject captures. Use `{}` for no immediate matches and `{"rule-id":{}}` for an empty matching projection.
- For aggregate matches add `contributions` keyed by rule ID with lower-case `callback`, `windowSeconds` and the single input `value` (omit value for Count). Omitting the map asserts no contributions. These are per-event inputs to the window, not final summaries.
- Include boundary values, unrelated sources, mixed stacks, missing optional fields or overlapping rules as applicable. Assert exact values and omissions. A failure identifies the case by one-based position. Keep inputs synthetic because mismatch diagnostics may print projections.

The checker uses the plugin compiler, game-message normalization and evaluator. It does not establish ID validity, real callback availability, evidence capture, window delivery, consent or server scoring. Use the receiver's tests for the credit calculation. Never treat a successful compile alone as evidence of a live match.
