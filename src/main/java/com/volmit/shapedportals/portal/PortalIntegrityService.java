package com.volmit.shapedportals.portal;

import art.arcane.volmlib.util.scheduling.FoliaScheduler;
import art.arcane.volmlib.util.scheduling.SchedulerUtils;
import com.volmit.shapedportals.ShapedPortals;
import com.volmit.shapedportals.config.ConfigService;
import com.volmit.shapedportals.config.RuntimeConfig;
import com.volmit.shapedportals.integration.WormholesIntegration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.EndPortalFrame;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.logging.Level;

public final class PortalIntegrityService {
    private final ShapedPortals plugin;
    private final ConfigService configService;
    private final PortalRegistry registry;
    private final Set<UUID> pending = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Deferral> deferred = new ConcurrentHashMap<>();
    private final AtomicInteger cursor = new AtomicInteger();
    private SchedulerUtils.TaskHandle sweepTask;
    private long accumulatedTicks;

    public PortalIntegrityService(ShapedPortals plugin, ConfigService configService, PortalRegistry registry) {
        this.plugin = plugin;
        this.configService = configService;
        this.registry = registry;
    }

    public void start() {
        sweepTask = SchedulerUtils.scheduleSyncTask(plugin, 20L, this::sweepTick, true);
    }

    public void stop() {
        if (sweepTask != null) {
            sweepTask.cancel();
        }
        pending.clear();
        deferred.clear();
    }

    public void markDirty(Set<UUID> portalIds, long delayTicks) {
        for (UUID portalId : portalIds) {
            markDirty(portalId, delayTicks);
        }
    }

    public void markDirty(UUID portalId, long delayTicks) {
        if (!configService.runtime().integrityEnabled()) {
            return;
        }
        PortalRecord record = registry.get(portalId);
        if (record == null || !pending.add(portalId)) {
            return;
        }
        World world = Bukkit.getWorld(record.worldId());
        if (world == null) {
            pending.remove(portalId);
            return;
        }
        boolean scheduled = FoliaScheduler.runRegion(plugin,
                new Location(world, record.anchor().x(), record.anchor().y(), record.anchor().z()),
                () -> {
                    pending.remove(portalId);
                    audit(record);
                }, Math.max(1L, delayTicks));
        if (!scheduled) {
            pending.remove(portalId);
        }
    }

    private void sweepTick() {
        RuntimeConfig config = configService.runtime();
        if (!config.integrityEnabled()) {
            accumulatedTicks = 0L;
            deferred.clear();
            return;
        }
        accumulatedTicks += 20L;
        if (accumulatedTicks < config.integrityCheckIntervalTicks()) {
            return;
        }
        accumulatedTicks = 0L;

        List<PortalRecord> records = registry.allRecords();
        if (records.isEmpty()) {
            cursor.set(0);
            return;
        }
        int start = Math.floorMod(cursor.getAndAdd(config.maximumIntegrityChecksPerCycle()), records.size());
        int checks = Math.min(config.maximumIntegrityChecksPerCycle(), records.size());
        for (int index = 0; index < checks; index++) {
            markDirty(records.get((start + index) % records.size()).id(), 1L);
        }
    }

    private void audit(PortalRecord record) {
        RuntimeConfig config = configService.runtime();
        if (!config.integrityEnabled()) {
            return;
        }
        World world = Bukkit.getWorld(record.worldId());
        if (world == null) {
            return;
        }
        Deferral deferral = deferral(world, record);
        if (deferral != null) {
            deferred.put(record.id(), deferral);
            return;
        }
        deferred.remove(record.id());
        if (WormholesIntegration.owns(world, record.interior())) {
            if (WormholesIntegration.submit(world, record.interior(), record.axis(), null)
                    == WormholesIntegration.Result.ACCEPTED) {
                registry.unregister(record.id());
            }
            return;
        }

        PortalRecord authoritative = synchronizeFrameMaterialSnapshot(world, record);
        if (authoritative == null) {
            return;
        }

        PortalType type = authoritative.type();
        for (BlockPosition position : authoritative.interior()) {
            Block block = position.block(world);
            if (block.getType() == type.interiorMaterial()) {
                if (!type.matches(block.getBlockData(), authoritative.axis())) {
                    deactivate(world, authoritative);
                    return;
                }
                continue;
            }
            Set<Material> replaceable = type == PortalType.END
                    ? config.endInteriorMaterials()
                    : config.interiorMaterials();
            if (!replaceable.contains(block.getType())) {
                deactivate(world, authoritative);
                return;
            }
        }

        BlockData portalData = type.createBlockData(authoritative.axis());
        try {
            for (BlockPosition position : authoritative.interior()) {
                Block block = position.block(world);
                if (block.getType() != type.interiorMaterial()) {
                    block.setBlockData(portalData.clone(), false);
                }
            }
        } catch (Throwable exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed to repair shaped portal " + authoritative.id(), exception);
        }
    }

    private PortalRecord synchronizeFrameMaterialSnapshot(World world, PortalRecord record) {
        ArrayList<Material> snapshot = new ArrayList<>(record.frame().size());
        for (BlockPosition position : record.frame()) {
            Block block = position.block(world);
            Material material = block.getType();
            if (!isFrameBoundary(record, block)) {
                deactivate(world, record);
                return null;
            }
            snapshot.add(material);
        }
        if (snapshot.equals(record.frameMaterialSnapshot())) {
            return record;
        }
        return registry.updateFrameMaterialSnapshot(record, snapshot);
    }

    static boolean isFrameBoundaryMaterial(Material material) {
        return !material.isAir()
                && material != Material.FIRE
                && material != Material.SOUL_FIRE
                && material != Material.NETHER_PORTAL;
    }

    private boolean isFrameBoundary(PortalRecord record, Block block) {
        if (record.type() == PortalType.END) {
            return block.getBlockData() instanceof EndPortalFrame frame && frame.hasEye();
        }
        return isFrameBoundaryMaterial(block.getType());
    }

    private void deactivate(World world, PortalRecord record) {
        try {
            for (BlockPosition position : record.interior()) {
                Block block = position.block(world);
                if (block.getType() == record.type().interiorMaterial()) {
                    block.setType(Material.AIR, false);
                }
            }
            registry.unregister(record.id());
        } catch (Throwable exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed to deactivate invalid shaped portal " + record.id(), exception);
        }
    }

    public DeferredChecks deferredChecks() {
        deferred.keySet().removeIf(portalId -> registry.get(portalId) == null);
        int unloadedChunks = 0;
        ArrayList<UUID> splitRegions = new ArrayList<>();
        for (Map.Entry<UUID, Deferral> entry : deferred.entrySet()) {
            if (entry.getValue() == Deferral.UNLOADED_CHUNKS) {
                unloadedChunks++;
            } else {
                splitRegions.add(entry.getKey());
            }
        }
        splitRegions.sort(null);
        return new DeferredChecks(unloadedChunks, List.copyOf(splitRegions));
    }

    private Deferral deferral(World world, PortalRecord record) {
        boolean folia = FoliaScheduler.isFoliaThreading(plugin.getServer());
        return deferral(record.chunks(),
                chunk -> world.isChunkLoaded(chunk.x(), chunk.z()),
                chunk -> !folia || FoliaScheduler.isOwnedByCurrentRegion(world, chunk.x(), chunk.z()));
    }

    static Deferral deferral(Set<ChunkKey> chunks, Predicate<ChunkKey> loaded, Predicate<ChunkKey> owned) {
        for (ChunkKey chunk : chunks) {
            if (!loaded.test(chunk)) {
                return Deferral.UNLOADED_CHUNKS;
            }
        }
        for (ChunkKey chunk : chunks) {
            if (!owned.test(chunk)) {
                return Deferral.SPLIT_REGIONS;
            }
        }
        return null;
    }

    enum Deferral {
        UNLOADED_CHUNKS,
        SPLIT_REGIONS
    }

    public record DeferredChecks(int unloadedChunks, List<UUID> splitRegions) {
    }
}
