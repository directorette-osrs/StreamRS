package io.streamrs;

import com.google.inject.Provides;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import javax.inject.Inject;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Player;
import net.runelite.api.events.AccountHashChanged;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.BeforeRender;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.PostClientTick;
import net.runelite.api.events.StatChanged;
import net.runelite.api.events.VarbitChanged;
import net.runelite.client.RuneLite;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.events.PluginChanged;
import net.runelite.client.events.ProfileChanged;
import net.runelite.client.events.ServerNpcLoot;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.plugins.PluginManager;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.client.plugins.loottracker.LootTrackerPlugin;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.DrawManager;
import net.runelite.client.ui.NavigationButton;
import okhttp3.OkHttpClient;

@PluginDescriptor(
    name = "StreamRS",
    description = "Share selected gameplay observations with an event server you approve.",
    tags = {"bingo", "events", "webhooks"},
    enabledByDefault = false
)
public class StreamRsPlugin extends Plugin
{
    interface SessionFactory
    {
        StreamSession create(OkHttpClient runeLiteHttp) throws IOException;
    }

    // RuneLite only loads direct subclasses of Plugin, so a different session cannot come from a subclass.
    static SessionFactory sessions =
        http -> StreamSession.production(new LocalState(RuneLite.RUNELITE_DIR.toPath()), http);

    @Inject
    private Client client;
    @Inject
    private PluginManager pluginManager;
    @Inject
    private ClientThread clientThread;
    @Inject
    private ClientToolbar toolbar;
    @Inject
    private DrawManager drawManager;
    @Inject
    private ScheduledExecutorService worker;
    @Inject
    private StreamRsConfig config;
    @Inject
    private OkHttpClient httpClient;

    private volatile StreamSession session;
    private volatile boolean enabled;
    private RuneLiteObservations observations;
    private RuneLiteScreenshot screenshots;
    private int world;
    private StreamRsPanel panel;
    private NavigationButton navigation;

    @Provides
    StreamRsConfig provideConfig(ConfigManager configManager)
    {
        return configManager.getConfig(StreamRsConfig.class);
    }

    @Override
    protected void startUp() throws IOException
    {
        if (session == null)
        {
            session = sessions.create(httpClient);
        }
        updateSettings();
        session.setLootTrackerActive(pluginManager.getPlugins().stream()
            .anyMatch(plugin -> plugin instanceof LootTrackerPlugin && pluginManager.isPluginActive(plugin)));
        session.start();
        if (screenshots == null)
        {
            screenshots = new RuneLiteScreenshot(client, drawManager, worker, clientThread::invoke,
                session::reportDiagnostic);
        }
        observations = new RuneLiteObservations(client, session, screenshots);
        enabled = true;
        panel = new StreamRsPanel(session);
        navigation = NavigationButton.builder().tooltip("StreamRS").icon(icon()).panel(panel).build();
        toolbar.addNavigation(navigation);
        clientThread.invokeLater(this::syncAccount);
    }

    @Override
    protected void shutDown()
    {
        enabled = false;
        if (session != null)
        {
            session.suspend();
        }
        if (screenshots != null)
        {
            clientThread.invoke(screenshots::cancel);
        }
        if (panel != null)
        {
            panel.close();
        }
        if (navigation != null)
        {
            toolbar.removeNavigation(navigation);
        }
    }

    @Subscribe
    public void onBeforeRender(BeforeRender event)
    {
        if (enabled && screenshots != null)
        {
            screenshots.beforeRender();
        }
    }

    @Subscribe
    public void onPostClientTick(PostClientTick event)
    {
        if (enabled && screenshots != null)
        {
            screenshots.afterClientTick();
        }
    }

    @Subscribe
    public void onConfigChanged(ConfigChanged event)
    {
        if (session != null && StreamRsConfig.GROUP.equals(event.getGroup()))
        {
            updateSettings();
        }
    }

    @Subscribe
    public void onProfileChanged(ProfileChanged event)
    {
        if (session != null)
        {
            updateSettings();
        }
    }

    private void updateSettings()
    {
        Set<String> enabled = new HashSet<>();
        addIf(enabled, config.shareGameMessages(), "game_messages");
        addIf(enabled, config.shareLoot(), "loot");
        addIf(enabled, config.shareActivityLoot(), "activity_loot");
        addIf(enabled, config.shareCombat(), "combat");
        addIf(enabled, config.shareXp(), "xp");
        addIf(enabled, config.shareLocation(), "location");
        addIf(enabled, config.shareVarbits(), "varbits");
        addIf(enabled, config.shareVarplayers(), "varplayers");
        addIf(enabled, config.shareEquipment(), "equipment");
        addIf(enabled, config.shareInventory(), "inventory");
        addIf(enabled, config.shareScreenshots(), ObservationType.SCREENSHOTS);
        session.setEnabledCategories(enabled);
        session.setScreenshotChatVisibility(Objects.requireNonNullElse(config.screenshotChatVisibility(),
            StreamRsConfig.ScreenshotChatVisibility.HIDE_SPLIT_PMS));
    }

    private static void addIf(Set<String> categories, boolean on, String category)
    {
        if (on)
        {
            categories.add(category);
        }
    }

    @Subscribe
    public void onGameStateChanged(GameStateChanged event)
    {
        if (event.getGameState() != GameState.LOGGED_IN && event.getGameState() != GameState.LOADING && session != null)
        {
            signOut();
        }
    }

    @Subscribe
    public void onAccountHashChanged(AccountHashChanged event)
    {
        if (session != null)
        {
            signOut();
        }
    }

    private void signOut()
    {
        session.setAccount(null, null);
        if (screenshots != null)
        {
            screenshots.cancel();
        }
        if (observations != null)
        {
            observations.reset();
        }
    }

    @Subscribe
    public void onGameTick(GameTick tick)
    {
        syncAccount();
        if (observing())
        {
            observations.onGameTick();
        }
    }

    @Subscribe
    public void onChatMessage(ChatMessage event)
    {
        ChatMessageType type = event.getType();
        if ((type == ChatMessageType.GAMEMESSAGE || type == ChatMessageType.SPAM) && readyToObserve())
        {
            session.observe(client.getAccountHash(), type.name(), event.getMessage(), screenshots);
        }
    }

    @Subscribe
    public void onItemContainerChanged(ItemContainerChanged event)
    {
        if (observing())
        {
            observations.onItemContainerChanged(event);
        }
    }

    @Subscribe
    public void onVarbitChanged(VarbitChanged event)
    {
        if (observing())
        {
            observations.onVarbitChanged(event);
        }
    }

    @Subscribe
    public void onStatChanged(StatChanged event)
    {
        if (observing())
        {
            observations.onStatChanged(event);
        }
    }

    @Subscribe
    public void onPluginChanged(PluginChanged event)
    {
        if (enabled && event.getPlugin() instanceof LootTrackerPlugin)
        {
            session.setLootTrackerActive(event.isLoaded());
        }
    }

    @Subscribe
    public void onLootReceived(LootReceived event)
    {
        if (enabled)
        {
            observations.onLootReceived(event);
        }
    }

    @Subscribe
    public void onNpcLootReceived(NpcLootReceived event)
    {
        if (observing())
        {
            observations.onNpcLootReceived(event);
        }
    }

    @Subscribe
    public void onServerNpcLoot(ServerNpcLoot event)
    {
        if (observing())
        {
            observations.onServerNpcLoot(event);
        }
    }

    @Subscribe
    public void onHitsplatApplied(HitsplatApplied event)
    {
        if (observing())
        {
            observations.onHitsplatApplied(event);
        }
    }

    @Subscribe
    public void onActorDeath(ActorDeath event)
    {
        if (observing())
        {
            observations.onActorDeath(event);
        }
    }

    private boolean observing()
    {
        return observations != null && readyToObserve();
    }

    private boolean readyToObserve()
    {
        if (!enabled || client.getGameState() != GameState.LOGGED_IN)
        {
            return false;
        }
        // RuneLite can publish events before the first GameTick in the destination world.
        int eventWorld = client.getWorld();
        if (world != eventWorld)
        {
            syncAccount();
        }
        return world == eventWorld;
    }

    private void syncAccount()
    {
        if (!enabled)
        {
            return;
        }
        GameState state = client.getGameState();
        if (state == GameState.LOADING)
        {
            return;
        }
        if (state == GameState.LOGGED_IN)
        {
            long key = client.getAccountHash();
            Player player = client.getLocalPlayer();
            if (key != -1 && key != 0 && player != null && player.getName() != null && !player.getName().isBlank())
            {
                int currentWorld = client.getWorld();
                if (world != currentWorld)
                {
                    session.setAccount(null, null);
                    world = currentWorld;
                }
                session.setAccount(key, player.getName());
                return;
            }
        }
        session.setAccount(null, null);
    }

    private static BufferedImage icon()
    {
        BufferedImage image = new BufferedImage(24, 24, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try
        {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setColor(new Color(99, 208, 186));
            graphics.drawRoundRect(3, 4, 17, 15, 4, 4);
            graphics.drawLine(6, 12, 9, 12);
            graphics.drawLine(9, 12, 11, 8);
            graphics.drawLine(11, 8, 14, 15);
            graphics.drawLine(14, 15, 16, 12);
            graphics.drawLine(16, 12, 18, 12);
        }
        finally
        {
            graphics.dispose();
        }
        return image;
    }
}
