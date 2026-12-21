package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.streamrs.ObservationType.EvidenceAction;
import java.util.Collection;
import java.util.EnumMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntSupplier;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.InventoryID;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.StatChanged;
import net.runelite.api.events.VarbitChanged;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.events.ServerNpcLoot;
import net.runelite.client.game.ItemStack;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.http.api.loottracker.LootRecordType;

final class RuneLiteObservations
{
    // Only publish reviewed EVENT labels. Other plugins can also supply loot names.
    private static final Map<String, String> ACTIVITIES = Map.of(
        "Barrows", "barrows",
        "Chambers of Xeric", "chambers_of_xeric",
        "Theatre of Blood", "theatre_of_blood",
        "Tombs of Amascut", "tombs_of_amascut",
        "Lunar Chest", "moons_of_peril",
        "Fortis Colosseum", "fortis_colosseum",
        "Doom of Mokhaiotl", "doom_of_mokhaiotl",
        "Guardians of the Rift", "guardians_of_the_rift",
        "Reward pool (Tempoross)", "tempoross_reward_pool",
        "Reward cart (Wintertodt)", "wintertodt_reward_cart");

    private final Client client;
    private final StreamSession session;
    private final StreamSession.ScreenshotSource screenshots;
    private final Map<ObservationType, Map<Integer, Integer>> counts = new EnumMap<>(ObservationType.class);
    private final Map<Skill, Integer> experience = new EnumMap<>(Skill.class);
    private Integer region;
    private boolean regionInstanced;
    private long sourceAccount;
    private int sourceWorld;

    RuneLiteObservations(Client client, StreamSession session)
    {
        this(client, session, null);
    }

    RuneLiteObservations(Client client, StreamSession session, StreamSession.ScreenshotSource screenshots)
    {
        this.client = client;
        this.session = session;
        this.screenshots = screenshots;
    }

    void reset()
    {
        counts.clear();
        experience.clear();
        region = null;
    }

    private boolean wants(ObservationType type)
    {
        if (client.getGameState() != GameState.LOGGED_IN)
        {
            return false;
        }
        long account = client.getAccountHash();
        int world = client.getWorld();
        if (account != sourceAccount || world != sourceWorld)
        {
            reset();
            sourceAccount = account;
            sourceWorld = world;
        }
        return session.wants(account, type);
    }

    void onGameTick()
    {
        seedContainer(ObservationType.INVENTORY_CHANGED, InventoryID.INVENTORY.getId());
        seedContainer(ObservationType.EQUIPMENT_CHANGED, InventoryID.EQUIPMENT.getId());
        if (wants(ObservationType.SKILL_XP))
        {
            if (experience.isEmpty())
            {
                for (Skill skill : Skill.values())
                {
                    if (skill != Skill.OVERALL)
                    {
                        experience.put(skill, client.getSkillExperience(skill));
                    }
                }
            }
        }
        else
        {
            experience.clear();
        }
        sampleRegion();
    }

    private void seedContainer(ObservationType type, int containerId)
    {
        if (wants(type))
        {
            if (!counts.containsKey(type))
            {
                ItemContainer container = client.getItemContainer(containerId);
                if (container != null)
                {
                    counts.put(type, itemCounts(container));
                }
            }
        }
        else
        {
            counts.remove(type);
        }
    }

    void onItemContainerChanged(ItemContainerChanged event)
    {
        ObservationType type;
        if (event.getContainerId() == InventoryID.INVENTORY.getId())
        {
            type = ObservationType.INVENTORY_CHANGED;
        }
        else if (event.getContainerId() == InventoryID.EQUIPMENT.getId())
        {
            type = ObservationType.EQUIPMENT_CHANGED;
        }
        else
        {
            return;
        }
        if (!wants(type) || event.getItemContainer() == null)
        {
            counts.remove(type);
            return;
        }
        Map<Integer, Integer> after = itemCounts(event.getItemContainer());
        Map<Integer, Integer> before = counts.put(type, after);
        if (before != null)
        {
            Map<Integer, Integer> all = new TreeMap<>(before);
            all.putAll(after);
            for (int item : all.keySet())
            {
                int oldCount = before.getOrDefault(item, 0);
                int newCount = after.getOrDefault(item, 0);
                if (oldCount != newCount)
                {
                    JsonObject fields = new JsonObject();
                    fields.addProperty("item_id", item);
                    fields.addProperty("count_before", oldCount);
                    fields.addProperty("count_after", newCount);
                    fields.addProperty("delta", newCount - oldCount);
                    session.observe(sourceAccount, type, fields, screenshots, this::copyContainer);
                }
            }
        }
    }

    private JsonObject copyContainer(EvidenceAction action)
    {
        InventoryID id = action == EvidenceAction.EQUIPMENT ? InventoryID.EQUIPMENT : InventoryID.INVENTORY;
        ItemContainer container = client.getItemContainer(id.getId());
        Item[] slots = container == null ? null : container.getItems();
        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("kind", action.key);
        if (slots == null || slots.length > 64)
        {
            snapshot.addProperty("status", "unavailable");
            return snapshot;
        }
        JsonArray items = new JsonArray();
        for (int slot = 0; slot < slots.length; slot++)
        {
            Item item = slots[slot];
            if (item != null && item.getId() > 0 && item.getQuantity() > 0)
            {
                JsonObject stack = ObservationType.stack(item.getId(), item.getQuantity());
                stack.addProperty("slot", slot);
                items.add(stack);
            }
        }
        snapshot.addProperty("status", "available");
        snapshot.add("items", items);
        return snapshot;
    }

    private static Map<Integer, Integer> itemCounts(ItemContainer container)
    {
        Map<Integer, Integer> items = new TreeMap<>();
        for (Item item : container.getItems())
        {
            if (item != null && item.getId() > 0 && item.getQuantity() > 0)
            {
                items.merge(item.getId(), item.getQuantity(),
                    (left, right) -> (int) Math.min(Integer.MAX_VALUE, (long) left + right));
            }
        }
        return items;
    }

    void onVarbitChanged(VarbitChanged event)
    {
        long value = event.getLongValue();
        // A derived varbit update must never double as a raw VarPlayer update.
        boolean varbit = event.getVarbitId() >= 0;
        int id = varbit ? event.getVarbitId() : event.getVarpId();
        ObservationType type = varbit ? ObservationType.VARBIT_CHANGED : ObservationType.VARPLAYER_CHANGED;
        if (id < 0 || value < Integer.MIN_VALUE || value > Integer.MAX_VALUE || !wants(type))
        {
            return;
        }
        JsonObject fields = new JsonObject();
        fields.addProperty(varbit ? "varbit_id" : "varplayer_id", id);
        fields.addProperty("value", (int) value);
        session.observe(sourceAccount, type, fields);
    }

    void onStatChanged(StatChanged event)
    {
        if (!wants(ObservationType.SKILL_XP))
        {
            experience.clear();
            return;
        }
        Skill skill = event.getSkill();
        if (skill == Skill.OVERALL)
        {
            return;
        }
        int current = event.getXp();
        Integer previous = experience.put(skill, current);
        if (previous != null && current > previous)
        {
            JsonObject fields = new JsonObject();
            fields.addProperty("skill", skill.name());
            fields.addProperty("xp_before", previous);
            fields.addProperty("xp_after", current);
            fields.addProperty("xp_delta", current - previous);
            session.observe(sourceAccount, ObservationType.SKILL_XP, fields);
        }
    }

    private void sampleRegion()
    {
        Player player = client.getLocalPlayer();
        if (!wants(ObservationType.REGION_TRANSITION) || player == null || player.getWorldView() == null)
        {
            region = null;
            return;
        }
        boolean instanced = player.getWorldView().isInstance();
        WorldPoint point = instanced ? WorldPoint.fromLocalInstance(client, player.getLocalLocation())
            : player.getWorldLocation();
        if (point == null)
        {
            region = null;
            return;
        }
        int current = point.getRegionID();
        if (region != null && (current != region || instanced != regionInstanced))
        {
            JsonObject fields = new JsonObject();
            fields.addProperty("from_region_id", region);
            fields.addProperty("to_region_id", current);
            fields.addProperty("instanced", instanced);
            session.observe(sourceAccount, ObservationType.REGION_TRANSITION, fields);
        }
        region = current;
        regionInstanced = instanced;
    }

    void onNpcLootReceived(NpcLootReceived event)
    {
        observeLoot(ObservationType.NPC_GROUND_LOOT, () -> event.getNpc().getId(), event.getItems());
    }

    void onServerNpcLoot(ServerNpcLoot event)
    {
        observeLoot(ObservationType.SERVER_NPC_LOOT, () -> event.getComposition().getId(), event.getItems());
    }

    void onLootReceived(LootReceived event)
    {
        if (event.getType() != LootRecordType.EVENT || event.getName() == null
            || !wants(ObservationType.ACTIVITY_LOOT))
        {
            return;
        }
        String source = ACTIVITIES.get(event.getName());
        if (source != null)
        {
            JsonObject fields = new JsonObject();
            fields.addProperty("source", source);
            observeStacks(ObservationType.ACTIVITY_LOOT, fields, event.getItems());
        }
    }

    private void observeLoot(ObservationType type, IntSupplier npcId, Collection<ItemStack> stacks)
    {
        if (wants(type))
        {
            JsonObject fields = new JsonObject();
            fields.addProperty("npc_id", npcId.getAsInt());
            observeStacks(type, fields, stacks);
        }
    }

    private void observeStacks(ObservationType type, JsonObject fields, Collection<ItemStack> stacks)
    {
        if (stacks != null && !stacks.isEmpty() && stacks.size() <= ObservationType.MAX_LOOT_STACKS)
        {
            JsonArray items = new JsonArray();
            stacks.forEach(item -> items.add(ObservationType.stack(item.getId(), item.getQuantity())));
            fields.add("items", items);
            session.observe(sourceAccount, type, fields);
        }
    }

    void onHitsplatApplied(HitsplatApplied event)
    {
        if (wants(ObservationType.NPC_HIT) && event.getActor() instanceof NPC && event.getHitsplat().isMine())
        {
            JsonObject fields = npcContext((NPC) event.getActor());
            fields.addProperty("hitsplat_type", event.getHitsplat().getHitsplatType());
            fields.addProperty("amount", event.getHitsplat().getAmount());
            fields.addProperty("is_mine", true);
            session.observe(sourceAccount, ObservationType.NPC_HIT, fields, screenshots, this::copyContainer);
        }
    }

    void onActorDeath(ActorDeath event)
    {
        Player player = client.getLocalPlayer();
        if (wants(ObservationType.ACTOR_DEATH) && event.getActor() instanceof NPC && player != null)
        {
            NPC npc = (NPC) event.getActor();
            if (npc.getInteracting() == player || player.getInteracting() == npc)
            {
                session.observe(sourceAccount, ObservationType.ACTOR_DEATH, npcContext(npc), screenshots, this::copyContainer);
            }
        }
    }

    private JsonObject npcContext(NPC npc)
    {
        JsonObject fields = new JsonObject();
        fields.addProperty("npc_id", npc.getId());
        fields.addProperty("npc_index", npc.getIndex());
        if (npc.getWorldView() != null)
        {
            fields.addProperty("world_view_id", npc.getWorldView().getId());
        }
        fields.addProperty("world", sourceWorld);
        fields.addProperty("tick", client.getTickCount());
        return fields;
    }
}
