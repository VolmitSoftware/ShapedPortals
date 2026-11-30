package com.volmit.shapedportals;

import art.arcane.volmlib.integration.ReloadAware;
import io.github.slimjar.app.builder.SpigotApplicationBuilder;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * The plugin class. Startup, shutdown and services live in {@link ShapedPortalsLifecycle}: the packed jar keeps every
 * class this one names outside its compressed runtime, so this class stays small.
 */
public final class ShapedPortals extends JavaPlugin implements ReloadAware {
    private final ShapedPortalsLifecycle lifecycle;

    public ShapedPortals() {
        getLogger().info("Loading libraries...");
        new SpigotApplicationBuilder(this).build();
        getLogger().info("Libraries loaded.");
        lifecycle = new ShapedPortalsLifecycle(this);
    }

    public ShapedPortalsLifecycle lifecycle() {
        return lifecycle;
    }

    @Override
    public void onEnable() {
        lifecycle.enable();
    }

    @Override
    public void onDisable() {
        lifecycle.stop();
    }

    @Override
    public CompletionStage<Void> commitReload(PreUnloadReason reason) {
        lifecycle.stop();
        return CompletableFuture.completedFuture(null);
    }
}
