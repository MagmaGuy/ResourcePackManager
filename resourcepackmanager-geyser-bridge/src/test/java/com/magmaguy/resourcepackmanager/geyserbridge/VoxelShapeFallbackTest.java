package com.magmaguy.resourcepackmanager.geyserbridge;

import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.cloudburstmc.protocol.bedrock.netty.BedrockPacketWrapper;
import org.cloudburstmc.protocol.bedrock.netty.codec.packet.BedrockPacketCodec;
import org.cloudburstmc.protocol.bedrock.packet.BedrockPacket;
import org.cloudburstmc.protocol.bedrock.packet.StartGamePacket;
import org.cloudburstmc.protocol.bedrock.packet.VoxelShapesPacket;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class VoxelShapeFallbackTest {
    @Test
    void fillsTheEmptyHandshakeWithTheVanillaRegistry() {
        var packet = placeholder();
        send(packet);
        assertEquals(287, packet.getShapes().size());
        assertEquals(220, packet.getNameMap().size());
        assertEquals(0, packet.getNameMap().get("minecraft:empty"));
        assertEquals(1, packet.getNameMap().get("minecraft:unit_cube"));
        assertEquals(List.of((short) 1), packet.getShapes().get(1).getCells().getStorage());
        assertTrue(packet.getNameMap().values().stream().allMatch(id -> id >= 0 && id < packet.getShapes().size()));
        for (var shape : packet.getShapes()) {
            var cells = shape.getCells();
            assertEquals(cells.getXSize() + 1, shape.getXCoordinates().size());
            assertEquals(cells.getYSize() + 1, shape.getYCoordinates().size());
            assertEquals(cells.getZSize() + 1, shape.getZCoordinates().size());
            assertEquals((cells.getXSize() * cells.getYSize() * cells.getZSize() + 7) / 8, cells.getStorage().size());
            assertTrue(cells.getStorage().stream().allMatch(value -> value >= 0 && value <= 255));
        }
    }

    @Test
    void leavesNonemptyRegistriesAndCustomCountsAlone() {
        var packet = placeholder();
        packet.setNameMap(Map.of("example:shape", 0));
        send(packet);
        assertEquals(Map.of("example:shape", 0), packet.getNameMap());
        assertTrue(packet.getShapes().isEmpty());
        packet = placeholder();
        packet.setCustomShapeCount(1);
        send(packet);
        assertTrue(packet.getNameMap().isEmpty());
        assertTrue(packet.getShapes().isEmpty());
    }

    @Test
    void retiresAtStartGameEvenIfGeyserStopsSendingThePlaceholder() {
        send(new StartGamePacket());
    }

    private static VoxelShapesPacket placeholder() {
        var packet = new VoxelShapesPacket();
        packet.setNameMap(Map.of());
        packet.setShapes(List.of());
        return packet;
    }

    private static void send(BedrockPacket packet) {
        var channel = new EmbeddedChannel();
        try {
            channel.pipeline().addLast(BedrockPacketCodec.NAME, new ChannelOutboundHandlerAdapter());
            VoxelShapeFallback.install(channel.pipeline());
            VoxelShapeFallback.install(channel.pipeline());
            var wrapper = BedrockPacketWrapper.create();
            wrapper.setPacket(packet);
            assertTrue(channel.writeOutbound(wrapper));
            assertSame(wrapper, channel.readOutbound());
            wrapper.release();
            assertNull(channel.pipeline().get(VoxelShapeFallback.class));
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
