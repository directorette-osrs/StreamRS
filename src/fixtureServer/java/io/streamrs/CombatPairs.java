package io.streamrs;

import com.google.gson.JsonObject;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;

// The local hitsplat and ActorDeath can arrive in either order. Only a qualifying
// hit and death on the same NPC instance can contribute a death time to a pair.
final class CombatPairs
{
    private static final int WEAPON_SLOT = 3;
    private final Map<List<String>, Pending> pending = new LinkedHashMap<>();

    Instant observe(String event, String participant, String nonce, Matcher rule, JsonObject message, Instant at)
    {
        JsonObject fields = message.getAsJsonObject("outputs").getAsJsonObject(rule.group());
        String npc = rule.group(5);
        int tick = fields.get("tick").getAsInt();
        List<String> key = List.of(event, participant, nonce, message.get("sessionId").getAsString(),
            rule.group().substring(0, rule.group().lastIndexOf('.')), fields.get("world").toString(),
            String.valueOf(fields.get("world_view_id")), fields.get("npc_index").toString());
        Pending state = pending.computeIfAbsent(key, ignored -> new Pending());
        if (pending.size() > 1024)
        {
            pending.remove(pending.keySet().iterator().next());
        }
        if (rule.group(6).equals("hit"))
        {
            int weapon = equippedWeapon(message);
            int required = Integer.parseInt(rule.group(4));
            System.out.println("StreamRS hit npc=" + npc + " tick=" + tick + " weapon=" + weapon
                + " required=" + required + (weapon == required ? " matched" : " ignored"));
            if (state.hit == null || !at.isBefore(state.hit))
            {
                state.hit = at;
                state.hitTick = tick;
                state.correctGear = weapon == required;
            }
        }
        else
        {
            System.out.println("StreamRS death npc=" + npc + " tick=" + tick);
            state.death = at;
            state.deathTick = tick;
        }
        if (state.hit == null || state.death == null || Math.abs(state.hitTick - state.deathTick) > 1
            || Duration.between(state.hit, state.death).abs().compareTo(Duration.ofSeconds(2)) > 0)
        {
            return null;
        }
        pending.remove(key);
        if (!state.correctGear)
        {
            return null;
        }
        System.out.println("StreamRS qualifying kill npc=" + npc + " at " + state.death);
        return state.death;
    }

    private static int equippedWeapon(JsonObject message)
    {
        if (message.has("evidence"))
        {
            for (var entry : message.getAsJsonArray("evidence"))
            {
                JsonObject snapshot = entry.getAsJsonObject();
                if ("equipment".equals(snapshot.get("kind").getAsString()) && snapshot.has("items"))
                {
                    for (var value : snapshot.getAsJsonArray("items"))
                    {
                        JsonObject item = value.getAsJsonObject();
                        if (item.get("slot").getAsInt() == WEAPON_SLOT)
                        {
                            return item.get("itemId").getAsInt();
                        }
                    }
                }
            }
        }
        return -1;
    }

    private static final class Pending
    {
        Instant hit;
        Instant death;
        int hitTick;
        int deathTick;
        boolean correctGear;
    }
}
