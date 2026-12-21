package io.streamrs;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;

@ConfigGroup(StreamRsConfig.GROUP)
public interface StreamRsConfig extends Config
{
    String GROUP = "streamrs";
    String DATA_SECTION = "dataSharing";
    String SCREENSHOT_CHAT_VISIBILITY = "screenshotChatVisibility";

    @ConfigSection(
        name = "Data sharing",
        description = "Categories of data an event you load may use. A server cannot change these.",
        position = 0
    )
    String dataSection = DATA_SECTION;

    @ConfigItem(
        keyName = "shareGameMessages",
        name = "Game messages",
        description = "Matched game and spam messages. Message text is never sent as a field. Lets an event you load use this category. Nothing is shared until you load an event and approve sharing.",
        section = DATA_SECTION,
        position = 0
    )
    default boolean shareGameMessages()
    {
        return false;
    }

    @ConfigItem(
        keyName = "shareLoot",
        name = "NPC loot",
        description = "Items from NPC drops. Lets an event you load use this category. Nothing is shared until you load an event and approve sharing.",
        section = DATA_SECTION,
        position = 1
    )
    default boolean shareLoot()
    {
        return false;
    }

    @ConfigItem(
        keyName = "shareActivityLoot",
        name = "Activity loot",
        description = "Reward sources and item stacks from activities. Lets an event you load use this category. Nothing is shared until you load an event and approve sharing.",
        section = DATA_SECTION,
        position = 2
    )
    default boolean shareActivityLoot()
    {
        return false;
    }

    @ConfigItem(
        keyName = "shareCombat",
        name = "Local NPC combat",
        description = "Your own hits on NPCs and NPC deaths. Lets an event you load use this category. Nothing is shared until you load an event and approve sharing.",
        section = DATA_SECTION,
        position = 3
    )
    default boolean shareCombat()
    {
        return false;
    }

    @ConfigItem(
        keyName = "shareXp",
        name = "Skill XP",
        description = "Skill XP changes. Lets an event you load use this category. Nothing is shared until you load an event and approve sharing.",
        section = DATA_SECTION,
        position = 4
    )
    default boolean shareXp()
    {
        return false;
    }

    @ConfigItem(
        keyName = "shareLocation",
        name = "Region changes",
        description = "Changes of map region. Lets an event you load use this category. Nothing is shared until you load an event and approve sharing.",
        section = DATA_SECTION,
        position = 5
    )
    default boolean shareLocation()
    {
        return false;
    }

    @ConfigItem(
        keyName = "shareVarbits",
        name = "Varbit changes",
        description = "Game state values (varbits). Lets an event you load use this category. Nothing is shared until you load an event and approve sharing.",
        section = DATA_SECTION,
        position = 6
    )
    default boolean shareVarbits()
    {
        return false;
    }

    @ConfigItem(
        keyName = "shareVarplayers",
        name = "VarPlayer changes",
        description = "Game state values (VarPlayers). Lets an event you load use this category. Nothing is shared until you load an event and approve sharing.",
        section = DATA_SECTION,
        position = 7
    )
    default boolean shareVarplayers()
    {
        return false;
    }

    @ConfigItem(
        keyName = "shareEquipment",
        name = "Equipment changes",
        description = "Changes to worn items. Lets an event you load use this category. Nothing is shared until you load an event and approve sharing.",
        section = DATA_SECTION,
        position = 8
    )
    default boolean shareEquipment()
    {
        return false;
    }

    @ConfigItem(
        keyName = "shareInventory",
        name = "Backpack changes",
        description = "Changes to your backpack. Lets an event you load use this category. Nothing is shared until you load an event and approve sharing.",
        section = DATA_SECTION,
        position = 9
    )
    default boolean shareInventory()
    {
        return false;
    }

    @ConfigItem(
        keyName = "shareScreenshots",
        name = "Screenshots",
        description = "Game screenshots attached to matching events. See Chat in screenshots below. Lets an event you load use this category. Nothing is shared until you load an event and approve sharing.",
        section = DATA_SECTION,
        position = 10
    )
    default boolean shareScreenshots()
    {
        return false;
    }

    @ConfigItem(
        position = 1,
        keyName = SCREENSHOT_CHAT_VISIBILITY,
        name = "Chat in screenshots",
        description = "Choose which chat appears in screenshot evidence. Hide Split PMs hides private messages "
            + "shown outside the chat box. Show All can include private messages."
    )
    default ScreenshotChatVisibility screenshotChatVisibility()
    {
        return ScreenshotChatVisibility.HIDE_SPLIT_PMS;
    }

    enum ScreenshotChatVisibility
    {
        SHOW_ALL("Show All"),
        HIDE_SPLIT_PMS("Hide Split PMs"),
        HIDE_ALL("Hide All");

        private final String label;

        ScreenshotChatVisibility(String label)
        {
            this.label = label;
        }

        @Override
        public String toString()
        {
            return label;
        }
    }
}
