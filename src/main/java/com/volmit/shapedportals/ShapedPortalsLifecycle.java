package com.volmit.shapedportals;

import art.arcane.volmlib.util.diagnostics.BukkitDebugDump;
import art.arcane.volmlib.util.localization.BukkitLanguageSwitcher;
import art.arcane.volmlib.util.localization.LocalizationSnapshot;
import art.arcane.volmlib.util.localization.MessageArgs;
import art.arcane.volmlib.util.scheduling.FoliaScheduler;
import art.arcane.volmlib.util.scheduling.SchedulerUtils;
import com.volmit.shapedportals.command.CommandService;
import com.volmit.shapedportals.config.ConfigHotReloadService;
import com.volmit.shapedportals.config.ConfigRepository;
import com.volmit.shapedportals.config.ConfigService;
import com.volmit.shapedportals.config.ShapedPortalsConfig;
import com.volmit.shapedportals.debug.ShapedDebugContributor;
import com.volmit.shapedportals.gui.ConfigEditorGui;
import com.volmit.shapedportals.integration.ShapedPortalsIntegrationMetrics;
import com.volmit.shapedportals.integration.ShapedPortalsIntegrationService;
import com.volmit.shapedportals.localization.LanguageService;
import com.volmit.shapedportals.localization.ShapedMessages;
import com.volmit.shapedportals.metrics.MetricsService;
import com.volmit.shapedportals.portal.PortalEventListener;
import com.volmit.shapedportals.portal.PortalIntegrityService;
import com.volmit.shapedportals.portal.PortalNavigationService;
import com.volmit.shapedportals.portal.PortalRegistry;
import com.volmit.shapedportals.portal.PortalService;
import com.volmit.shapedportals.portal.PortalStats;
import com.volmit.shapedportals.presentation.ChatMenuStyle;
import com.volmit.shapedportals.presentation.PresentationService;
import com.volmit.shapedportals.update.UpdateNotifier;
import com.volmit.shapedportals.util.SplashScreen;
import org.bukkit.event.HandlerList;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Startup, shutdown and services of the plugin. {@link ShapedPortals} only forwards to this class, so the packed jar
 * keeps the services inside its compressed runtime.
 */
public final class ShapedPortalsLifecycle {
    private final ShapedPortals plugin;
    private ConfigService configService;
    private LanguageService languageService;
    private ConfigHotReloadService hotReloadService;
    private PortalRegistry portalRegistry;
    private PortalStats portalStats;
    private PortalIntegrityService integrityService;
    private PortalNavigationService navigationService;
    private ConfigEditorGui configEditor;
    private PresentationService presentationService;
    private BukkitDebugDump debugDump;
    private MetricsService metricsService;
    private UpdateNotifier updateNotifier;
    private ShapedPortalsIntegrationService integrationService;
    private BukkitLanguageSwitcher languageSwitcher;
    private final Set<String> pendingLanguageActivations = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean stopped = new AtomicBoolean();

    ShapedPortalsLifecycle(ShapedPortals plugin) {
        this.plugin = plugin;
    }

    void enable() {
        stopped.set(false);
        long startedNanos = System.nanoTime();
        try {
            configService = new ConfigService(plugin.getDataFolder());
            languageService = new LanguageService(plugin.getDataFolder(), plugin.getLogger());
            installInitialConfiguration();
            languageService.initializeSelections(
                    () -> configService.runtime().language(),
                    this::selectDefaultLanguage
            );
            metricsService = new MetricsService(plugin);
            metricsService.reconfigure(configService.runtime().metricsEnabled());
            presentationService = new PresentationService(plugin, configService, languageService);
            plugin.getServer().getPluginManager().registerEvents(presentationService, plugin);

            portalRegistry = new PortalRegistry(plugin.getDataFolder(),
                    exception -> plugin.getLogger().log(Level.SEVERE, "Portal registry error", exception));
            portalRegistry.load();
            portalStats = new PortalStats();
            integrationService = new ShapedPortalsIntegrationService(
                    plugin, new ShapedPortalsIntegrationMetrics(portalRegistry, portalStats));
            integrationService.register();
            integrityService = new PortalIntegrityService(plugin, configService, portalRegistry);
            navigationService = new PortalNavigationService(new PortalNavigationService.Dependencies(
                    plugin, configService, portalRegistry, integrityService, languageService));
            PortalService portalService = new PortalService(
                    plugin, configService, presentationService, portalRegistry, portalStats);
            PortalEventListener portalListener = new PortalEventListener(
                    portalService, portalRegistry, integrityService);
            plugin.getServer().getPluginManager().registerEvents(portalListener, plugin);

            configEditor = new ConfigEditorGui(plugin, configService, languageService, presentationService);
            plugin.getServer().getPluginManager().registerEvents(configEditor, plugin);
            configEditor.closeStaleEditors();
            languageSwitcher = BukkitLanguageSwitcher.register(
                    plugin,
                    languageService.selections(),
                    new BukkitLanguageSwitcher.Options(
                            "shapedportals",
                            "shapedportals.config",
                            ChatMenuStyle.theme(),
                            languageService.directorResolver(),
                            languageService.editorOptions(),
                            (sender, change) -> languageService.render(
                                    sender,
                                    ShapedMessages.CONFIG_SAVED,
                                    MessageArgs.builder()
                                            .untrusted("setting", change.key())
                                            .untrusted("old", compactChangeValue(change.before()))
                                            .untrusted("new", compactChangeValue(change.after()))
                                            .build()
                            ),
                            languageService.updateAction(),
                            languageService.displayNames()
                    )
            );
            debugDump = BukkitDebugDump.create(plugin, new BukkitDebugDump.Options(
                    () -> configService.runtime().debugUploadEnabled(),
                    new ShapedDebugContributor(plugin),
                    new BukkitDebugDump.Presentation(
                            "/shapedportals debug dump",
                            "/shapedportals debug",
                            ChatMenuStyle.theme(),
                            languageService::render
                    )
            ));
            new CommandService(plugin).register();

            integrityService.start();
            hotReloadService = new ConfigHotReloadService(plugin, configService);
            hotReloadService.start();
            languageService.sourceFailure().ifPresent(failure -> plugin.getLogger().log(
                    Level.WARNING,
                    "Language source is unavailable; code-owned English and installed local language files remain active",
                    failure
            ));
            languageService.startUpstreamCheck();
            requestConfiguredLanguage();
            updateNotifier = new UpdateNotifier(plugin);
            updateNotifier.reconfigure();
            long startupMillis = (System.nanoTime() - startedNanos) / 1_000_000L;
            if (configService.runtime().splashScreen()) {
                SplashScreen.print(plugin);
            }
            plugin.getLogger().info("ShapedPortals ready in " + startupMillis + " ms with " + schedulerName()
                    + " scheduling and " + portalRegistry.portalCount() + " managed portals.");
        } catch (Throwable exception) {
            plugin.getLogger().log(Level.SEVERE, "ShapedPortals could not enable safely", exception);
            if (configService != null && configService.runtime().splashScreen()) {
                SplashScreen.print(plugin);
            }
            plugin.getServer().getPluginManager().disablePlugin(plugin);
        }
    }

    // BileTools disables the plugin again after commitReload, so teardown must tolerate a second call.
    void stop() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        if (updateNotifier != null) {
            updateNotifier.close();
        }
        pendingLanguageActivations.clear();
        HandlerList.unregisterAll(plugin);
        if (integrationService != null) {
            integrationService.unregister();
        }
        if (hotReloadService != null) {
            hotReloadService.close();
        }
        if (languageSwitcher != null) {
            languageSwitcher.close();
        }
        if (integrityService != null) {
            integrityService.stop();
        }
        if (configEditor != null) {
            configEditor.shutdown();
        }
        if (debugDump != null) {
            debugDump.close();
        }
        if (presentationService != null) {
            presentationService.shutdown();
        }
        if (languageService != null) {
            languageService.close();
        }
        if (metricsService != null) {
            metricsService.close();
        }
        SchedulerUtils.cancelPluginTasks(plugin);
        if (portalRegistry != null) {
            portalRegistry.close();
        }
    }

    public synchronized boolean reloadAll(boolean notifyConsole) {
        try {
            ConfigRepository.PreparedConfig preparedConfig = configService.prepareFromDisk();
            LanguageService.PreparedLanguage preparedLanguage = languageService.prepare(
                    preparedConfig.runtime().language());
            if (!preparedLanguage.selectionReady()) {
                requestPendingLanguage(preparedLanguage.locale());
                plugin.getLogger().warning("The requested language " + preparedLanguage.locale()
                        + " is not verified yet; the previous configuration and language remain active");
                return false;
            }
            configService.install(preparedConfig);
            languageService.install(preparedLanguage);
            configurationInstalled();
            if (notifyConsole) {
                plugin.getLogger().info("Reloaded ShapedPortals configuration and language files.");
            }
            return true;
        } catch (IOException exception) {
            plugin.getLogger().severe("ShapedPortals reload failed; the previous runtime configuration remains active. "
                    + rootCause(exception));
            return false;
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE,
                    "ShapedPortals reload failed; the previous runtime configuration remains active", exception);
            return false;
        }
    }

    public void configurationInstalled() {
        if (updateNotifier != null) {
            updateNotifier.reconfigure();
        }
        if (metricsService != null) {
            metricsService.reconfigure(configService.runtime().metricsEnabled());
        }
        if (hotReloadService != null) {
            hotReloadService.requestReconfigure();
        }
        requestConfiguredLanguage();
    }

    public synchronized void applyConfigurationEdit(
            Consumer<ShapedPortalsConfig> mutation,
            LanguageService.PreparedLanguage preparedLanguage
    ) throws IOException {
        configService.update(mutation);
        if (preparedLanguage != null) {
            languageService.install(preparedLanguage);
        }
        configurationInstalled();
    }

    public synchronized void installPreparedLanguage(LanguageService.PreparedLanguage preparedLanguage) {
        languageService.install(preparedLanguage);
        configurationInstalled();
    }

    public String schedulerName() {
        return FoliaScheduler.isFoliaThreading(plugin.getServer()) ? "Folia region" : "Bukkit main-thread";
    }

    public ConfigService getConfigService() {
        return configService;
    }

    public LanguageService getLanguageService() {
        return languageService;
    }

    public PortalRegistry getPortalRegistry() {
        return portalRegistry;
    }

    public PortalIntegrityService getIntegrityService() {
        return integrityService;
    }

    public PortalStats getPortalStats() {
        return portalStats;
    }

    public PortalNavigationService getNavigationService() {
        return navigationService;
    }

    public ConfigEditorGui getConfigEditor() {
        return configEditor;
    }

    public PresentationService getPresentationService() {
        return presentationService;
    }

    public BukkitDebugDump getDebugDump() {
        return debugDump;
    }

    public BukkitLanguageSwitcher getLanguageSwitcher() {
        return languageSwitcher;
    }

    public MetricsService getMetricsService() {
        return metricsService;
    }

    public ShapedPortalsIntegrationService getIntegrationService() {
        return integrationService;
    }

    private void installInitialConfiguration() throws IOException {
        ConfigRepository.PreparedConfig preparedConfig;
        try {
            preparedConfig = configService.prepareFromDisk();
        } catch (IOException exception) {
            plugin.getLogger().severe("shapedportals.toml could not be loaded. Portal creation is paused and existing"
                    + " portals are maintained with default settings until the file is fixed; the file was not changed. "
                    + rootCause(exception));
            preparedConfig = configService.creationPausedDefaults();
        }
        configService.install(preparedConfig);
        try {
            LanguageService.PreparedLanguage preparedLanguage = languageService.prepare(
                    preparedConfig.runtime().language());
            languageService.install(preparedLanguage);
        } catch (IOException | RuntimeException exception) {
            plugin.getLogger().log(
                    Level.WARNING,
                    "Configured language could not be loaded; ShapedPortals is continuing with code-owned English",
                    exception
            );
            languageService.install(languageService.englishFallback(preparedConfig.runtime().language()));
        }
    }

    // Operator file mistakes need the parser's line, not a stack trace.
    private static String rootCause(Throwable exception) {
        Throwable cause = exception;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return "Cause: " + (message == null || message.isBlank() ? cause.getClass().getSimpleName() : message);
    }

    private synchronized void selectDefaultLanguage(String locale, LocalizationSnapshot prepared) throws IOException {
        configService.update(config -> config.general.language = locale);
        languageService.install(new LanguageService.PreparedLanguage(
                locale,
                languageService.languageFile(locale),
                prepared,
                true
        ));
        if (hotReloadService != null) {
            hotReloadService.requestReconfigure();
        }
    }

    private void requestConfiguredLanguage() {
        if (languageService == null || configService == null) {
            return;
        }
        String locale = configService.runtime().language();
        if (languageService.languageFile(locale).isFile() || !languageService.isRepositoryLocale(locale)) {
            return;
        }
        requestPendingLanguage(locale);
    }

    private void requestPendingLanguage(String locale) {
        if (!pendingLanguageActivations.add(locale)) {
            return;
        }
        languageService.requestInstall(locale).whenComplete((content, failure) -> {
            pendingLanguageActivations.remove(locale);
            if (failure != null) {
                plugin.getLogger().log(Level.WARNING, "Unable to install language " + locale
                        + "; the previous configuration and language remain active", failure);
                return;
            }
            if (!plugin.isEnabled() || !locale.equalsIgnoreCase(configService.runtime().language())) {
                return;
            }
            if (!FoliaScheduler.runGlobal(plugin, () -> reloadAll(false))) {
                plugin.getLogger().warning("Installed locale " + locale
                        + " will activate on the next reload or restart because scheduling was unavailable.");
            }
        });
    }

    private static String compactChangeValue(String value) {
        return value.length() <= 120 ? value : value.substring(0, 117) + "…";
    }
}
