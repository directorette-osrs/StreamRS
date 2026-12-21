# Live delivery

The player enters an HTTPS config URL as before. To opt in, use config `schemaVersion` 2 and an `uploadUrl` such as `wss://bingo.example/live`. Use that same destination in any Webhook callbacks. Schema 1 still selects HTTPS POST. The [example](../fixtures/live.json) uses development-only loopback WS. Both versions keep their catalog rules. Production disallows evidence. Development can send eligible JSON container evidence over WS with consent. Multipart screenshots require the HTTP fixture.

The review dialog shows the canonical destination including path and query. Changing scheme, host, port, path, query, event ID or catalog requires approval. Approving a different binding discards the old queue. The client never falls back to another endpoint on failure. WSS uses the JDK WebSocket client with standard TLS checks and redirects disabled.

## Exchange

1. After approval the client connects to the exact destination. The first ordinary batch can carry the permission snapshot. A reconnect can begin with any eligible batch. Identify the participant and event from the [submission envelope](03-consumer-integration-contract.md).
2. Each client text message is one unchanged schema 1 JSON submission. Reply with one text message containing the same JSON receipt body as an HTTP 200 response, including the exact submission ID and one result per message ID. Only one submission is outstanding. Optional `status` and `replacementConfig` follow the HTTP rules.
3. Independently, the server can send this object, substituting the complete new config for the example. Use the client's current nonce as the base. A receiver can learn it from a submission or activation receipt. Reoffer a missed change on reconnect when the reported nonce is behind.

```json
{
  "schemaVersion": 1,
  "baseConfigNonce": "willow-1",
  "replacementConfig": {
    "schemaVersion": 2,
    "catalogVersion": 2,
    "eventId": "bingo",
    "configNonce": "oak-2",
    "uploadUrl": "wss://bingo.example/live",
    "offeredCategories": ["game_messages"],
    "rules": [{
      "id": "oak",
      "event": "game_message",
      "where": [{"field":"text", "op":"eq", "value":"You get some oak logs."}],
      "output": [{"field":"message_type", "path":["type"]}]
    }]
  }
}
```

The next eligible batch carries a normal `config_receipt` with `active`, `pending_approval` or `rejected`. A base mismatch gives `stale_config`. Invalid rules and nonce conflicts use the existing rejection reasons. The receiver can track the last active nonce per participant. Approval of a pending push can generate a second receipt on the newly approved binding. Old receipts can settle their own records without replacing newer rules. No other server commands exist.

The client limits responses to 128 KiB, configs to 64 KiB and pushes to 60 per minute. Binary data, unknown commands, malformed receipt sets and timeouts close the connection. The handshake and each acknowledgment have a 15-second deadline. Retry delay starts at one second, doubles to 60 seconds and adds 0–249 ms of jitter. A successful handshake alone does not clear failures. Heartbeats continue at one minute while sharing. A half-open idle connection can take until the next submission plus its deadline to detect.

Batch, byte, event and durable queue limits are shared with POST. Preserve the attempted submission when its membership and nonce remain eligible. Deduplicate by event, participant and message ID even if a new envelope is required. Commit the credit and idempotency key together before acknowledging. Logout, account changes, disable, expiry and stop-sharing invalidate the connection and its callbacks. The sidebar shows connection state, retry delay, queue depth, drops and acknowledged gap reports.

## Try the receiver on Windows

Use PowerShell from the repository root. The demo requires Python 3.11+ and aiohttp. It binds only to IPv4 loopback. Its SQLite table stores each unique message as a row. The demo has no enrollment or authentication and exposes local records to other local processes. Use synthetic data. The default database is in memory. Add `--db build/demo.db` for persistence across server restarts.

**Terminal 1** runs the receiver. The optional `--drop` commits the first observation then breaks the connection before sending its receipt.

```powershell
py -3 -m pip install --target build/ws-python aiohttp==3.13.3
$env:PYTHONPATH = "$PWD\build\ws-python"
Copy-Item fixtures/live.json build/live-demo.json -Force
py -3 tools/live.py build/live-demo.json --port 8877 --drop
```

**Terminal 2** runs RuneLite. Enable StreamRS, sign in, select **Review sharing**, verify `ws://127.0.0.1:8877/live` and allow game messages. Live fixtures require manual approval.

```powershell
$env:JAVA_HOME = "$HOME\.jdks\temurin-11.0.26"
.\gradlew.bat --quiet --console=plain run "-PruneliteCache=$HOME\.runelite\repository2" "-PfixtureUrl=http://127.0.0.1:8877/config" "-PfixtureState=build/live-state" 2>&1 |
    ForEach-Object {
        if ($_ -is [System.Management.Automation.ErrorRecord]) {
            [Console]::Error.WriteLine($_.ToString())
        } elseif ($_ -match '^StreamRS ') {
            $_
        }
    }
```

**Terminal 3** can switch from willow to oak once the first submission arrives. Watch terminal 1 for the activation receipt. A willow observation before the switch exercises the lost acknowledgment. Check the duplicate and observation counts after recovery.

```powershell
(Get-Content -Raw fixtures/live.json).Replace('willow','oak') | Set-Content -Encoding utf8 build/live-demo.json
Invoke-RestMethod http://127.0.0.1:8877/stats
```

## Automated checks

Run this in one PowerShell terminal from the repository root. The script uses Python 3, Git for Windows OpenSSL, JDK 11 and the RuneLite launcher cache. It creates a two-day loopback certificate under build and uses a separate trust store only for the test JVM. The checks start their own receivers on free ports. The ordinary Gradle test task does not need Python.

```powershell
powershell -ExecutionPolicy Bypass -File .\tools\check-live.ps1
```

The functional run compares permission order, one matching observation and a completed Count window. It interrupts WSS after commit, restarts against the same journal during the outage, checks another account, then replays. Idle offers exercise rejection, activation, the next match, scope expansion and transport change.

## 149-client TLS loopback run, December 14, 2026

Each transport ran 149 independent Java StreamSession instances with separate durable stores. Each player generated eight willow inputs at five-second intervals with the normal five-second batching delay. The harness pumps due batches before adding the next sample. It omits the Count rule for timing so wall-clock minute boundaries cannot change the workload. The first committed third-round observation triggered a lost acknowledgment and six seconds of HTTP 503 responses, including failed upgrades. All open WebSockets were disconnected. Retries and queue coalescing change the number of wire batches.

| Measured metric | WSS | HTTPS |
| --- | ---: | ---: |
| Initial config GETs | 149 | 149 |
| Upgrade requests including failures | 596 | 0 |
| Successful initial connections / reconnects | 149 / 149 | N/A |
| Incoming WS submissions / POST attempts | 918 / 0 | 0 / 1,490 |
| Total application HTTP requests including config | 745 | 1,639 |
| Capture to commit p50 / p95 / max, seconds | 5.42 / 13.15 / 13.67 | 5.42 / 12.89 / 13.50 |
| Unique observations / permission snapshots | 1,192 / 149 | 1,192 / 149 |
| Duplicate messages / duplicate credits / drops | 1 / 0 / 0 | 1 / 0 / 0 |
| Active workload through queue drain, seconds | 41.21 | 41.22 |
| Receiver uptime / time in commit handler, seconds | 43.96 / 4.09 | 43.58 / 5.01 |
| SQLite rows written / transactions adding rows | 1,341 / 917 | 1,341 / 1,043 |

Under the request's illustrative 20:1 model, 918 incoming messages represent 45.9 request equivalents, separate from upgrade and config requests. The reconnect burst included 298 refused upgrades. HTTP counts exclude the harness stats read. Commit timing covers synchronous SQLite processing. Row counts are logical inserts and exclude client journal writes. This short local test measures neither billed Durable Object duration nor production storage I/O. It shows lower HTTP request volume with similar delivery latency. It does not estimate a full event from this forced outage.
