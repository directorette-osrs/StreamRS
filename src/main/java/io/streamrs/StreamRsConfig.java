package io.streamrs;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;

@ConfigGroup(StreamRsConfig.GROUP)
public interface StreamRsConfig extends Config
{
    String GROUP = "streamrs";
    String SCREENSHOT_CHAT_VISIBILITY = "screenshotChatVisibility";

    @ConfigItem(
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
