package io.streamrs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.LinkedHashSet;
import java.util.Set;

enum ObservationType
{
    GAME_MESSAGE("game_message", "game_messages", ""),
    NPC_GROUND_LOOT("npc_ground_loot", "loot", "npc_id"),
    SERVER_NPC_LOOT("server_npc_loot", "loot", "npc_id"),
    ACTIVITY_LOOT("activity_loot", "activity_loot", ""),
    NPC_HIT("npc_hit", "combat", "npc_id npc_index world_view_id world tick hitsplat_type amount"),
    ACTOR_DEATH("actor_death", "combat", "npc_id npc_index world_view_id world tick"),
    SKILL_XP("skill_xp", "xp", "xp_before xp_after xp_delta"),
    REGION_TRANSITION("region_transition", "location", "from_region_id to_region_id"),
    VARBIT_CHANGED("varbit_changed", "varbits", "varbit_id value"),
    VARPLAYER_CHANGED("varplayer_changed", "varplayers", "varplayer_id value"),
    EQUIPMENT_CHANGED("equipment_changed", "equipment", "item_id count_before count_after delta"),
    INVENTORY_CHANGED("inventory_changed", "inventory", "item_id count_before count_after delta");

    static final int MAX_LOOT_STACKS = 32;
    static final String SCREENSHOTS = "screenshots";
    final String key;
    final String category;
    final JsonObject maxFields = new JsonObject();

    ObservationType(String key, String category, String integerFields)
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
        switch (key)
        {
            case "game_message":
                maxFields.addProperty("message_type", "GAMEMESSAGE");
                maxFields.addProperty("quantity", 1_000_000);
                maxFields.addProperty("item_kind", "arctic pine");
                break;
            case "npc_ground_loot":
            case "server_npc_loot":
            case "activity_loot":
                if (key.equals("activity_loot"))
                {
                    maxFields.addProperty("source", "wintertodt_reward_cart");
                }
                JsonArray stacks = new JsonArray();
                for (int i = 0; i < MAX_LOOT_STACKS; i++)
                {
                    stacks.add(stack(Integer.MAX_VALUE, Integer.MAX_VALUE));
                }
                maxFields.add("items", stacks);
                break;
            case "npc_hit":
                maxFields.addProperty("is_mine", false);
                break;
            case "skill_xp":
                maxFields.addProperty("skill", "CONSTRUCTION");
                break;
            case "region_transition":
                maxFields.addProperty("instanced", false);
                break;
            default:
                break;
        }
    }

    static ObservationType lookup(String key, boolean expandedCatalog)
    {
        for (ObservationType type : values())
        {
            if (type.key.equals(key) && (expandedCatalog || type == GAME_MESSAGE))
            {
                return type;
            }
        }
        throw new IllegalArgumentException("Unsupported event");
    }

    static Set<String> categories(boolean expandedCatalog)
    {
        Set<String> categories = new LinkedHashSet<>();
        for (ObservationType type : values())
        {
            if (expandedCatalog || type == GAME_MESSAGE)
            {
                categories.add(type.category);
            }
        }
        if (expandedCatalog)
        {
            categories.add(SCREENSHOTS);
        }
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
