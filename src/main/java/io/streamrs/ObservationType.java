package io.streamrs;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.LinkedHashSet;
import java.util.Set;

enum ObservationType
{
    GAME_MESSAGE("game_message", "game_messages", "",
        "message_type", "GAMEMESSAGE", "quantity", 1_000_000, "item_kind", "arctic pine"),
    NPC_GROUND_LOOT("npc_ground_loot", "loot", "npc_id"),
    SERVER_NPC_LOOT("server_npc_loot", "loot", "npc_id"),
    ACTIVITY_LOOT("activity_loot", "activity_loot", "", "source", "wintertodt_reward_cart"),
    NPC_HIT("npc_hit", "combat", "npc_id npc_index world_view_id world tick hitsplat_type amount", "is_mine", false),
    ACTOR_DEATH("actor_death", "combat", "npc_id npc_index world_view_id world tick"),
    SKILL_XP("skill_xp", "xp", "xp_before xp_after xp_delta", "skill", "CONSTRUCTION"),
    REGION_TRANSITION("region_transition", "location", "from_region_id to_region_id", "instanced", false),
    VARBIT_CHANGED("varbit_changed", "varbits", "varbit_id value"),
    VARPLAYER_CHANGED("varplayer_changed", "varplayers", "varplayer_id value"),
    EQUIPMENT_CHANGED("equipment_changed", "equipment", "item_id count_before count_after delta"),
    INVENTORY_CHANGED("inventory_changed", "inventory", "item_id count_before count_after delta");

    static final int MAX_LOOT_STACKS = 32;
    static final String SCREENSHOTS = "screenshots";
    final String key;
    final String category;
    final JsonObject maxFields = new JsonObject();

    ObservationType(String key, String category, String integerFields, Object... examples)
    {
        this.key = key;
        this.category = category;
        if (!integerFields.isEmpty())
        {
            for (String field : integerFields.split(" "))
            {
                maxFields.addProperty(field, Integer.MIN_VALUE);
            }
        }
        for (int i = 0; i < examples.length; i += 2)
        {
            maxFields.add((String) examples[i], new Gson().toJsonTree(examples[i + 1]));
        }
        if (category.endsWith("loot"))
        {
            JsonArray stacks = new JsonArray();
            for (int i = 0; i < MAX_LOOT_STACKS; i++)
            {
                stacks.add(stack(Integer.MAX_VALUE, Integer.MAX_VALUE));
            }
            maxFields.add("items", stacks);
        }
    }

    static ObservationType lookup(String key)
    {
        for (ObservationType type : values())
        {
            if (type.key.equals(key))
            {
                return type;
            }
        }
        throw new IllegalArgumentException("Unsupported event");
    }

    static Set<String> categories()
    {
        Set<String> categories = new LinkedHashSet<>();
        for (ObservationType type : values())
        {
            categories.add(type.category);
        }
        categories.add(SCREENSHOTS);
        return categories;
    }

    boolean allows(EvidenceAction action, boolean npcSelected, boolean positiveLocalHit,
        boolean itemSelected, boolean acquisition)
    {
        switch (action)
        {
            case EQUIPMENT:
                return (this == NPC_HIT && npcSelected && positiveLocalHit)
                    || (this == ACTOR_DEATH && npcSelected) || (this == EQUIPMENT_CHANGED && itemSelected);
            case INVENTORY:
                return this == ACTOR_DEATH && npcSelected;
            case SCREENSHOT:
            case WATERMARK:
                return this == GAME_MESSAGE || (this == ACTOR_DEATH && npcSelected)
                    || (this == INVENTORY_CHANGED && itemSelected && acquisition);
            default:
                throw new AssertionError(action);
        }
    }

    enum EvidenceAction
    {
        SCREENSHOT("screenshot", SCREENSHOTS),
        EQUIPMENT("equipment", "equipment"),
        INVENTORY("inventory", "inventory"),
        WATERMARK("watermark", SCREENSHOTS);

        final String key;
        final String category;

        EvidenceAction(String key, String category)
        {
            this.key = key;
            this.category = category;
        }

        static EvidenceAction lookup(String key)
        {
            for (EvidenceAction action : values())
            {
                if (action.key.equals(key))
                {
                    return action;
                }
            }
            throw new IllegalArgumentException("Unsupported evidence action");
        }

        boolean isContainer()
        {
            return this == EQUIPMENT || this == INVENTORY;
        }
    }

    JsonElement filterField(String field)
    {
        if (this == GAME_MESSAGE && field.equals("text"))
        {
            return new JsonPrimitive("");
        }
        JsonElement type = maxFields.get(field);
        Wire.require(type != null && type.isJsonPrimitive()
            && (this != GAME_MESSAGE || field.equals("message_type")), "Unsupported filter field");
        return type;
    }

    static JsonObject stack(int itemId, int quantity)
    {
        JsonObject stack = new JsonObject();
        stack.addProperty("itemId", itemId);
        stack.addProperty("quantity", quantity);
        return stack;
    }
}
