# Beta verification

Live run on December 12, 2026 with RuneLite **1.13.10**, JDK 11, and the Beta fixture on loopback. The player signed into OSRS, approved combat, equipment, backpack, and screenshots, and performed the gameplay. The development build under test was `2854bf2`.

## Automated replay

All 26 Alpha tests passed before the Beta changes. The final Beta build passed 34 tests against the same cached RuneLite runtime. The suite covers a death without an earlier hit, capture omission, stale and invalid response configs, local approval of new scope, account isolation, revocation, expiry, interrupted storage writes and purges, and attachment recovery. The lost-acknowledgment replay compares the original multipart bytes and checks that the receiver processes the observation ID once.

## Live recorder results

| Check | Observed result |
| --- | --- |
| Approval | The recorder received a permission snapshot enabling the four disclosed categories. |
| Hit-time gear and equipment changes | Three positive hits on cow NPC 2793 contained two distinct worn-equipment snapshots. Equipping a bronze axe emitted an equipment-change observation with the axe in its worn slot. |
| Death evidence | Both death rules matched the same observation. After image budget exhaustion, a death still delivered inventory and equipment. Two later deaths each included one PNG. The first decoded at 1757 × 987 and its visible watermark matched the observation ID and UTC time prefix. |
| Inventory acquisition | The recorder saw three distinct first-oak-log observations. Two carried PNGs. The third arrived without a PNG after the image budget was spent. |
| Heartbeat and response config | The client sent timestamped heartbeats with its version and config nonce. A response carrying a replacement changed the nonce from `beta-evidence-1` to `beta-live-replacement-2`. The next matching submission and a later heartbeat used the new nonce. |
| Restart replay | The recorder accepted an equipment observation and withheld its acknowledgment. After RuneLite exited and relaunched with the same state directory, the player signed into the same account. The recorder received an identical JSON submission, including the original submission ID, observation ID, UTC creation times, and worn slots. The client processed the response and activated the fixture's empty plan. |

The live run used the development catalog. The added evidence combinations remain loopback-only pending Plugin Hub review.
