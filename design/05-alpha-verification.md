# Alpha verification

Live run on December 11, 2026 with RuneLite **1.13.10**, JDK 11, and the `alpha-smoke-1` config served by the loopback fixture. The fixture received the initial permission snapshot on sign-in. The Gradle replay suite passed all 26 tests against the same cached RuneLite version.

| RuneLite artifact | SHA-256 |
| --- | --- |
| `client-1.13.10.jar` | `d7d0974b664658ae1436e09e17e71b8f51890ab7c8d034b7d6929c958875ae22` |
| `runelite-api-1.13.10-runtime.jar` | `4043e2a811873fa3801c8d976887798bb6d9e3fc7432d495494323058169f339` |
| `injected-client-1.13.10.jar` | `61a4e006b3f830073fd4a5830faa7f430cc1d8bba4ea4b40e9822cb105c22a94` |

## Recorder observations

| Check | Observed result |
| --- | --- |
| NPC loot with Loot Tracker off, world 337 | Two cow kills produced both `npc_ground_loot` and `server_npc_loot`. NPC IDs were 2793 and 2791, with four distinct observations at sequences 32, 33, 37, and 38. |
| NPC loot with Loot Tracker on, world 337 | The next two cow kills again produced both sources. NPC IDs were 2790 and 2793, with four distinct observations at sequences 43–46. Both sources reported one each of item IDs 526, 2132, and 1739. |
| Repeated local hits and a death, world 337 | Sequences 28–30 reported damage 4, 2, and 2 against NPC 2793 at index 21271, view 0, and ticks 269, 273, and 277. Sequence 31 reported the death at tick 277. The replay suite separately exercised a death before any hit. |
| Oak success, XP, and inventory | Three `SPAM` oak messages each had a corresponding backpack increase of one oak log, item 1521. The XP gains were 38, 37, and 38. |
| Goblin loot, world 337 | NPC 3033 produced a local hit and death followed by both loot source events. Each loot report contained one bone (526) and 15 coins (995). Sequences 47–50 covered the four events. |
| Yew success and world hop | The player's tally was two cuts on world 337 and one after hopping to 338. The recorder received three `SPAM` yew observations and three separate 175 XP observations. Sequences 51 and 53 were the yew messages before the hop. The first message after the hop used a new session ID and sequence 1, followed by XP at sequence 2. |
| Player-owned house and overworld, world 338 | Entering the house from Prifddinas produced a transition from region 12894 to template region 7790 with `instanced: true` at sequence 3. Movement in the house changed the template region from 7790 to 7791 at sequence 4. The portal to Lumbridge produced an overworld transition from 7791 to 12850 at sequence 5. |
| Worn equipment, world 338 | Equipping a bronze axe in Lumbridge produced one `equipment_changed` observation with item ID 1351 at sequence 6. |
| Config refresh and screenshot, world 338 | A connection failure during refresh left `alpha-smoke-1` active. A later refresh offered the new screenshots category. After local approval, `alpha-live-screenshot-1` sent a permission snapshot and one oak observation at sequence 9 with both matching rule IDs and one decodable PNG (1757 × 987, 1,500,229 bytes). |

The captured observation trace contained 65 distinct observation IDs across 21 POSTs. Its busiest rolling minute contained 23 observations and four POSTs. The automated suite exercised the admission and batch ceilings, separate rule outputs, blocked categories, an NPC selector and loot-source removal on config refresh, and screenshot omission on layout change or resize. Its frame fixtures exercised all three chat visibility modes. The live PNG check covered the player's active layout and chat preference.
