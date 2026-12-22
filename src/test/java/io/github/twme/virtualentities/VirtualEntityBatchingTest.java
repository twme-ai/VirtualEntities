package io.github.twme.virtualentities;

import com.github.retrooper.packetevents.manager.server.ServerManager;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.Location;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBundle;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityAnimation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityAnimation.EntityAnimationType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityStatus;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerHurtAnimation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetPassengers;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSwingAnimation;
import io.github.twme.virtualentities.metadata.GeneratedEntityMetadataKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/** Covers incremental metadata, spawn bundles, grouped removal, and one-time effects. */
class VirtualEntityBatchingTest {
    private static ServerManager serverManager;

    private final List<PacketWrapper<?>> packets = new ArrayList<>();
    private final VirtualViewer viewer =
            VirtualViewer.of(UUID.randomUUID(), ClientVersion.V_1_21_11, packets::add);
    private final VirtualEntityManager manager = VirtualEntities.create();

    @BeforeAll
    static void initializePacketEvents() {
        serverManager = PacketEventsTestSupport.initialize();
    }

    @AfterEach
    void restoreServerVersion() {
        when(serverManager.getVersion()).thenReturn(ServerVersion.V_1_21_11);
    }

    @AfterAll
    static void clearPacketEvents() {
        PacketEventsTestSupport.clear();
    }

    @Test
    void sendsOnlyFieldsAssignedSinceTheLastSynchronization() {
        VirtualEntity entity = textDisplay();
        packets.clear();

        entity.syncMetadataChanges();
        assertTrue(packets.isEmpty(), "the spawn already sent every field");

        entity.metadata().set(GeneratedEntityMetadataKeys.TextDisplay.BACKGROUND_COLOR, 5);
        entity.syncMetadataChanges();
        assertEquals(List.of(index(entity, "BACKGROUND_COLOR")), sentIndexes(entity));

        packets.clear();
        entity.metadata().set(GeneratedEntityMetadataKeys.TextDisplay.BACKGROUND_COLOR, 5);
        entity.syncMetadataChanges();
        assertEquals(1, packets.size(), "assigning an equal value must be sent again");

        packets.clear();
        entity.metadata().set(GeneratedEntityMetadataKeys.TextDisplay.LINE_WIDTH, 90);
        entity.syncMetadata();
        assertEquals(2, sentIndexes(entity).size(), "a full synchronization sends every field");
        packets.clear();
        entity.syncMetadataChanges();
        assertTrue(packets.isEmpty(), "a full synchronization also covers pending changes");

        entity.metadata().set(GeneratedEntityMetadataKeys.TextDisplay.LINE_WIDTH, 70)
                .remove(GeneratedEntityMetadataKeys.TextDisplay.LINE_WIDTH);
        entity.syncMetadataChanges();
        assertTrue(packets.isEmpty(), "a removed field has no value to send");
    }

    @Test
    void lateViewersReceiveAllFieldsAfterIncrementalSynchronization() {
        VirtualEntity entity = textDisplay();
        entity.metadata().set(GeneratedEntityMetadataKeys.TextDisplay.BACKGROUND_COLOR, 5);
        entity.syncMetadataChanges();
        List<PacketWrapper<?>> late = new ArrayList<>();

        entity.addViewer(VirtualViewer.of(UUID.randomUUID(), ClientVersion.V_1_21_11, late::add));

        List<EntityData<?>> data = only(late, WrapperPlayServerEntityMetadata.class).getEntityMetadata();
        assertEquals(2, data.size());
    }

    @Test
    void bundlesMultiPacketSpawnsWhenBothProtocolsSupportIt() {
        textDisplay();
        assertEquals(4, packets.size());
        assertInstanceOf(WrapperPlayServerBundle.class, packets.get(0));
        assertInstanceOf(WrapperPlayServerSpawnEntity.class, packets.get(1));
        assertInstanceOf(WrapperPlayServerEntityMetadata.class, packets.get(2));
        assertInstanceOf(WrapperPlayServerBundle.class, packets.get(3));

        packets.clear();
        manager.bundle(this::textDisplay);
        assertEquals(4, packets.size(), "a spawn joins the surrounding bundle");
    }

    @Test
    void neverSendsBundlesFromServersWithoutThatPacket() {
        when(serverManager.getVersion()).thenReturn(ServerVersion.V_1_19_3);
        VirtualEntity pig = manager.entity(EntityTypes.PIG).metadata().build();
        pig.metadata().set(GeneratedEntityMetadataKeys.Pig.BOOST_TIME, 1);

        // A newer client can join an older server through protocol translation.
        pig.addViewer(viewer).spawn(location());
        manager.bundle(() -> pig.teleport(location()));

        assertEquals(3, packets.size());
        assertTrue(packets.stream().noneMatch(WrapperPlayServerBundle.class::isInstance));
    }

    @Test
    void deliversRemovalOfTheLastEntityInsideABundle() {
        VirtualEntity entity = textDisplay();
        packets.clear();

        manager.bundle(entity::remove);

        assertArrayEquals(
                new int[]{entity.entityId()},
                only(packets, WrapperPlayServerDestroyEntities.class).getEntityIds()
        );
    }

    @Test
    void removesVehicleTreesWithOnePacket() {
        VirtualEntity passenger = textDisplay();
        VirtualEntity other = textDisplay();
        VirtualEntity root = textDisplay().addPassenger(passenger).addPassenger(other);
        packets.clear();

        manager.removeAll(List.of(passenger, other, root));

        assertEquals(3, packets.size());
        assertArrayEquals(
                new int[]{root.entityId(), passenger.entityId(), other.entityId()},
                only(packets, WrapperPlayServerDestroyEntities.class).getEntityIds()
        );
        assertTrue(manager.entities().isEmpty());
        manager.close();
        manager.removeAll(List.of(root));
        assertEquals(3, packets.size());
    }

    @Test
    void keepsRemovalsInOrderAroundOtherPackets() {
        VirtualEntity first = textDisplay();
        VirtualEntity second = textDisplay();
        VirtualEntity vehicle = textDisplay().addPassenger(second);
        packets.clear();

        manager.removeAll(List.of(first, second));

        assertEquals(6, packets.size());
        assertInstanceOf(WrapperPlayServerDestroyEntities.class, packets.get(1));
        assertInstanceOf(WrapperPlayServerSetPassengers.class, packets.get(2));
        assertInstanceOf(WrapperPlayServerDestroyEntities.class, packets.get(3));
        assertFalse(vehicle.isRemoved());
    }

    @Test
    void sendsOneRemovalPerPacketOnOneSeventeen() {
        when(serverManager.getVersion()).thenReturn(ServerVersion.V_1_17);
        VirtualEntity first = manager.entity(EntityTypes.PIG).build().addViewer(viewer).spawn(location());
        VirtualEntity second = manager.entity(EntityTypes.PIG).build().addViewer(viewer).spawn(location());
        packets.clear();

        manager.removeAll(List.of(first, second));

        assertEquals(2, packets.size());
    }

    @Test
    void rejectsRemovingEntitiesOfAnotherManager() {
        VirtualEntity own = textDisplay();
        VirtualEntity foreign = VirtualEntities.create().entity(EntityTypes.PIG).build();

        assertThrows(IllegalArgumentException.class, () -> manager.removeAll(List.of(own, foreign)));
        assertFalse(own.isRemoved());
    }

    @Test
    void selectsAnimationPacketsForTheServerProtocol() {
        VirtualEntity pig = manager.entity(EntityTypes.PIG).build().addViewer(viewer).spawn(location());

        for (ServerVersion version : List.of(ServerVersion.V_1_9_4, ServerVersion.V_1_19_3)) {
            when(serverManager.getVersion()).thenReturn(version);
            assertEquals(EntityAnimationType.HURT, legacyAnimation(() -> pig.playHurtAnimation(90)));
        }
        for (ServerVersion version : List.of(ServerVersion.V_1_19_4, ServerVersion.V_26_4)) {
            when(serverManager.getVersion()).thenReturn(version);
            assertEquals(90, effect(WrapperPlayServerHurtAnimation.class, () -> pig.playHurtAnimation(90)).getYaw());
            effect(WrapperPlayServerHurtAnimation.class, () -> pig.playAnimation(EntityAnimationType.HURT));
        }

        when(serverManager.getVersion()).thenReturn(ServerVersion.V_26_2);
        assertEquals(EntityAnimationType.SWING_OFF_HAND,
                legacyAnimation(() -> pig.playAnimation(EntityAnimationType.SWING_OFF_HAND)));
        when(serverManager.getVersion()).thenReturn(ServerVersion.V_26_3);
        assertEquals(InteractionHand.OFF_HAND, effect(WrapperPlayServerSwingAnimation.class,
                () -> pig.playAnimation(EntityAnimationType.SWING_OFF_HAND)).getHand());
        assertEquals(EntityAnimationType.CRITICAL_HIT,
                legacyAnimation(() -> pig.playAnimation(EntityAnimationType.CRITICAL_HIT)));
        assertEquals(3, effect(WrapperPlayServerEntityStatus.class, () -> pig.playStatus(3)).getStatus());
    }

    @Test
    void encodesEveryAnimationOnEverySupportedServerVersion() {
        VirtualEntity player = manager.entity(EntityTypes.PLAYER).build().addViewer(viewer).spawn(location());
        for (ServerVersion version : ServerVersion.values()) {
            if (version == ServerVersion.ERROR || version.isOlderThan(ServerVersion.V_1_9_4)) {
                continue;
            }
            when(serverManager.getVersion()).thenReturn(version);
            packets.clear();
            for (EntityAnimationType animation : EntityAnimationType.values()) {
                player.playAnimation(animation);
            }
            player.playStatus(2);
            assertEquals(EntityAnimationType.values().length + 1, packets.size());
            packets.forEach(packet -> encode(version, packet));
        }
    }

    @Test
    void rejectsEffectsThatClientsCannotApply() {
        VirtualEntity display = textDisplay();
        VirtualEntity pig = manager.entity(EntityTypes.PIG).build();

        assertThrows(IllegalArgumentException.class,
                () -> display.playAnimation(EntityAnimationType.SWING_MAIN_ARM));
        assertThrows(IllegalArgumentException.class, () -> pig.playAnimation(EntityAnimationType.WAKE_UP));
        assertThrows(IllegalArgumentException.class, () -> pig.playStatus(128));
        assertThrows(IllegalArgumentException.class, () -> pig.playHurtAnimation(Float.NaN));
        assertThrows(IllegalStateException.class, () -> pig.playStatus(2), "the entity is not spawned");
    }

    private VirtualEntity textDisplay() {
        VirtualEntity entity = manager.entity(EntityTypes.TEXT_DISPLAY).metadata().build();
        entity.metadata().set(GeneratedEntityMetadataKeys.TextDisplay.LINE_WIDTH, 80);
        return entity.addViewer(viewer).spawn(location());
    }

    private static Location location() {
        return new Location(0, 64, 0, 0, 0);
    }

    private static int index(VirtualEntity entity, String field) {
        return entity.metadata().schema().require(field).index();
    }

    private List<Integer> sentIndexes(VirtualEntity entity) {
        WrapperPlayServerEntityMetadata packet = only(packets, WrapperPlayServerEntityMetadata.class);
        assertEquals(entity.entityId(), packet.getEntityId());
        return packet.getEntityMetadata().stream().map(EntityData::getIndex).toList();
    }

    private EntityAnimationType legacyAnimation(Runnable effect) {
        return effect(WrapperPlayServerEntityAnimation.class, effect).getType();
    }

    private <T> T effect(Class<T> packetType, Runnable effect) {
        packets.clear();
        effect.run();
        assertEquals(1, packets.size());
        return only(packets, packetType);
    }

    private static <T> T only(List<PacketWrapper<?>> packets, Class<T> packetType) {
        List<T> matches = packets.stream().filter(packetType::isInstance).map(packetType::cast).toList();
        assertEquals(1, matches.size(), () -> "expected one " + packetType.getSimpleName() + " in " + packets);
        return matches.get(0);
    }

    private static void encode(ServerVersion version, PacketWrapper<?> packet) {
        var netty = PacketEvents.getAPI().getNettyManager();
        Object buffer = netty.getByteBufAllocationOperator().buffer();
        try {
            packet.setServerVersion(version);
            packet.setClientVersion(version.toClientVersion());
            assertTrue(packet.getPacketId() >= 0,
                    () -> version + " has no ID for " + packet.getClass().getSimpleName());
            packet.setBuffer(buffer);
            packet.write();
            assertTrue(netty.getByteBufOperator().writerIndex(buffer) > 0);
        } finally {
            netty.getByteBufOperator().release(buffer);
        }
    }
}
