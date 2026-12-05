package com.volmit.shapedportals.portal;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PortalIntegrityServiceTest {
    @Test
    void solidFrameMaterialsRemainBoundariesRegardlessOfTheCreationWhitelist() {
        assertThat(PortalIntegrityService.isFrameBoundaryMaterial(Material.DIRT)).isTrue();
        assertThat(PortalIntegrityService.isFrameBoundaryMaterial(Material.GRASS_BLOCK)).isTrue();
        assertThat(PortalIntegrityService.isFrameBoundaryMaterial(Material.GLASS)).isTrue();
        assertThat(PortalIntegrityService.isFrameBoundaryMaterial(Material.AIR)).isFalse();
        assertThat(PortalIntegrityService.isFrameBoundaryMaterial(Material.CAVE_AIR)).isFalse();
        assertThat(PortalIntegrityService.isFrameBoundaryMaterial(Material.FIRE)).isFalse();
        assertThat(PortalIntegrityService.isFrameBoundaryMaterial(Material.NETHER_PORTAL)).isFalse();
    }

    @Test
    void repairChecksWaitForUnloadedChunksBeforeRegionOwnership() {
        UUID world = UUID.randomUUID();
        ChunkKey near = new ChunkKey(world, 0, 0);
        ChunkKey far = new ChunkKey(world, 1, 0);
        Set<ChunkKey> chunks = Set.of(near, far);

        assertThat(PortalIntegrityService.deferral(chunks, chunk -> true, chunk -> true)).isNull();
        assertThat(PortalIntegrityService.deferral(chunks, chunk -> true, near::equals))
                .isEqualTo(PortalIntegrityService.Deferral.SPLIT_REGIONS);
        assertThat(PortalIntegrityService.deferral(chunks, near::equals, near::equals))
                .isEqualTo(PortalIntegrityService.Deferral.UNLOADED_CHUNKS);
    }
}
