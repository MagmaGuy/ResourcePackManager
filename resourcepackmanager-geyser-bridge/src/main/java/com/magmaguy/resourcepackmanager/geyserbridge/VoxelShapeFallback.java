package com.magmaguy.resourcepackmanager.geyserbridge;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import org.cloudburstmc.nbt.NbtMap;
import org.cloudburstmc.nbt.NbtType;
import org.cloudburstmc.nbt.NbtUtils;
import org.cloudburstmc.protocol.bedrock.data.SerializableVoxelShape;
import org.cloudburstmc.protocol.bedrock.netty.BedrockPacketWrapper;
import org.cloudburstmc.protocol.bedrock.netty.codec.packet.BedrockPacketCodec;
import org.cloudburstmc.protocol.bedrock.packet.StartGamePacket;
import org.cloudburstmc.protocol.bedrock.packet.VoxelShapesPacket;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Geyser 2.12.2 sends an empty registry immediately before StartGame. Bedrock 26.70/71
 * resolves even vanilla geometry against that registry. Fill only the empty placeholder,
 * in place, keeping Geyser's packet ordering and any future or third-party registry intact.
 */
final class VoxelShapeFallback extends ChannelOutboundHandlerAdapter {
    private static final String HANDLER = "rspm-voxel-shapes";
    private static final Registry VANILLA = loadRegistry();

    static void install(ChannelPipeline pipeline) {
        if (pipeline.get(HANDLER) == null) {
            pipeline.addAfter(BedrockPacketCodec.NAME, HANDLER, new VoxelShapeFallback());
        }
    }

    @Override
    public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
        if (message instanceof BedrockPacketWrapper wrapper) {
            if (wrapper.getPacket() instanceof VoxelShapesPacket packet) {
                if (packet.getShapes() != null && packet.getShapes().isEmpty()
                        && packet.getNameMap() != null && packet.getNameMap().isEmpty()
                        && packet.getCustomShapeCount() == 0) {
                    packet.setShapes(VANILLA.shapes());
                    packet.setNameMap(VANILLA.names());
                }
                context.pipeline().remove(this);
            } else if (wrapper.getPacket() instanceof StartGamePacket) {
                context.pipeline().remove(this);
            }
        }
        context.write(message, promise);
    }

    private record Registry(List<SerializableVoxelShape> shapes, Map<String, Integer> names) {}

    private static Registry loadRegistry() {
        try (var stream = Objects.requireNonNull(VoxelShapeFallback.class.getResourceAsStream("voxel_shapes.26_70.nbt"));
             var reader = NbtUtils.createNetworkReader(stream)) {
            NbtMap root = (NbtMap) reader.readTag();
            List<SerializableVoxelShape> shapes = new ArrayList<>();
            for (NbtMap shape : root.getList("shapes", NbtType.COMPOUND)) {
                NbtMap cells = shape.getCompound("cells");
                var grid = new SerializableVoxelShape.SerializableCells(
                        cells.getByte("x_size"), cells.getByte("y_size"), cells.getByte("z_size"),
                        cells.getList("storage", NbtType.BYTE).stream().map(b -> (short) Byte.toUnsignedInt(b)).toList());
                shapes.add(new SerializableVoxelShape(grid, shape.getList("x_coordinates", NbtType.FLOAT),
                        shape.getList("y_coordinates", NbtType.FLOAT), shape.getList("z_coordinates", NbtType.FLOAT)));
            }
            Map<String, Integer> names = new LinkedHashMap<>();
            for (NbtMap entry : root.getList("name_map", NbtType.COMPOUND)) {
                names.put(entry.getString("name"), Short.toUnsignedInt(entry.getShort("id")));
            }
            return new Registry(List.copyOf(shapes), Map.copyOf(names));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
