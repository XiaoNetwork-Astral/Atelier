package me.bluefunny.atelier.client.camera;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;

import org.joml.Vector3fc;

import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.ARGB;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.camera.RasterCamera;
import me.bluefunny.atelier.camera.SurfaceQuality;
import me.bluefunny.atelier.client.mixin.SpriteContentsAccessor;

public final class WorldMesh {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final Direction[] WATER_SIDES = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
    private static final Identifier WATER_STILL = Identifier.withDefaultNamespace("block/water_still");
    private static final int WATER_ALPHA = 144;
    private static final RasterCamera.Texture UNKNOWN = unknownTexture();

    private final List<MeshQuad> quads;
    private final List<BlockBox> unavailable;

    private WorldMesh(List<MeshQuad> quads, List<BlockBox> unavailable) {
        this.quads = List.copyOf(quads);
        this.unavailable = List.copyOf(unavailable);
    }

    public static WorldMesh capture(ClientLevel level, Map<BlockPos, BlockState> blocks) {
        if (level == null || blocks == null) {
            throw new IllegalArgumentException("Level and block snapshot are required");
        }
        Map<BlockPos, BlockState> snapshot = new HashMap<>();
        for (Map.Entry<BlockPos, BlockState> entry : blocks.entrySet()) {
            BlockPos pos = entry.getKey();
            BlockState state = entry.getValue();
            if (pos != null && state != null && !state.isAir()) {
                snapshot.put(pos.immutable(), state);
            }
        }

        return captureSnapshot(level, snapshot, List.of());
    }

    static WorldMesh captureSnapshot(ClientLevel level, Map<BlockPos, BlockState> snapshot,
            List<BlockBox> unavailable) {
        RenderSystem.assertOnRenderThread();
        Minecraft minecraft = Minecraft.getInstance();
        BlockColors blockColors = minecraft.getBlockColors();
        Map<TextureAtlasSprite, RasterCamera.Texture> textures = new IdentityHashMap<>();
        List<MeshQuad> mesh = new ArrayList<>();
        List<BlockPos> positions = new ArrayList<>(snapshot.keySet());
        positions.sort(Comparator.naturalOrder());

        for (BlockPos pos : positions) {
            BlockState state = snapshot.get(pos);
            if (state.getRenderShape() == RenderShape.MODEL) {
                captureBlock(level, blockColors, snapshot, textures, mesh, pos, state);
            }

            if (isWater(state.getFluidState()) || state.getFluidState().is(FluidTags.LAVA)) {
                captureFluid(level, blockColors, snapshot, textures, mesh, pos, state);
            }
        }
        return new WorldMesh(mesh, unavailable);
    }

    public BufferedImage render(RasterCamera.View view) {
        RasterCamera raster = new RasterCamera(view);
        for (MeshQuad quad : quads) {
            RasterCamera.Vertex[] v = quad.vertices;
            raster.quad(v[0], v[1], v[2], v[3], quad.texture);
        }

        for (var box : unavailable) {
            var floor = box.aabb();
            double y = floor.minY + 0.005;
            raster.quad(new RasterCamera.Vertex(floor.minX, y, floor.minZ, 0, 0, -1),
                    new RasterCamera.Vertex(floor.minX, y, floor.maxZ, 0, 1, -1),
                    new RasterCamera.Vertex(floor.maxX, y, floor.maxZ, 1, 1, -1),
                    new RasterCamera.Vertex(floor.maxX, y, floor.minZ, 1, 0, -1), UNKNOWN);
        }

        return raster.image();
    }

    private static RasterCamera.Texture unknownTexture() {
        int size = 32;
        int[] pixels = new int[size * size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if ((x + y) % 4 == 0) {
                    pixels[y * size + x] = 0xff494155;
                } else if ((x + y) % 4 == 1) {
                    pixels[y * size + x] = 0xff716782;
                }
            }
        }

        return new RasterCamera.Texture(size, size, pixels);
    }

    public int quadCount() {
        return quads.size();
    }

    public List<SurfaceQuality.Face> surfaces(BlockBox focus) {
        var box = focus.aabb().inflate(0.001);
        var selection = new ArrayList<MeshQuad>(96);
        int seen = 0;
        var random = new Random(42);
        for (var quad : quads) {
            var v = quad.vertices;
            if (!box.contains((v[0].x() + v[2].x()) * 0.5, (v[0].y() + v[2].y()) * 0.5,
                    (v[0].z() + v[2].z()) * 0.5)) {
                continue;
            }
            // Deterministic reservoir sampling avoids allocating a normal for every quad in a city block.
            seen++;
            int slot = selection.size() < 96 ? selection.size() : random.nextInt(seen);
            if (slot == selection.size() && slot < 96) {
                selection.add(quad);
            } else if (slot < selection.size()) {
                selection.set(slot, quad);
            }
        }

        var faces = new ArrayList<SurfaceQuality.Face>(selection.size());
        for (var quad : selection) {
            var v = quad.vertices;
            var a = at(v[0]);
            var b = at(v[1]);
            var c = at(v[2]);
            var d = at(v[3]);
            var center = a.add(b).add(c).add(d).scale(0.25);
            var cross = c.subtract(a).cross(d.subtract(b));
            double length = cross.length();
            if (length < 1e-9) {
                continue;
            }

            var normal = cross.scale(1 / length);
            if (normal.dot(Vec3.atLowerCornerOf(quad.outward.getUnitVec3i())) < 0) {
                normal = normal.scale(-1);
            }
            faces.add(new SurfaceQuality.Face(center, normal, length * 0.5));
        }

        return faces;
    }

    private static Vec3 at(RasterCamera.Vertex vertex) {
        return new Vec3(vertex.x(), vertex.y(), vertex.z());
    }

    private static void captureBlock(ClientLevel level, BlockColors blockColors,
            Map<BlockPos, BlockState> snapshot, Map<TextureAtlasSprite, RasterCamera.Texture> textures,
            List<MeshQuad> output, BlockPos pos, BlockState state) {
        BlockStateModel model = Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(state);
        List<BlockStateModelPart> parts = new ArrayList<>();
        model.collectParts(RandomSource.create(state.getSeed(pos)), parts);
        for (BlockStateModelPart part : parts) {
            for (Direction direction : DIRECTIONS) {
                BlockPos neighborPos = pos.relative(direction);
                BlockState neighbor = snapshot.getOrDefault(neighborPos, Blocks.AIR.defaultBlockState());
                if (Block.shouldRenderFace(state, neighbor, direction)) {
                    captureQuads(level, blockColors, snapshot, textures, output, pos, state, direction, part);
                }
            }

            captureQuads(level, blockColors, snapshot, textures, output, pos, state, null, part);
        }
    }

    private static void captureQuads(ClientLevel level, BlockColors blockColors,
            Map<BlockPos, BlockState> snapshot, Map<TextureAtlasSprite, RasterCamera.Texture> textures,
            List<MeshQuad> output, BlockPos pos, BlockState state, Direction direction, BlockStateModelPart part) {
        for (BakedQuad quad : part.getQuads(direction)) {
            TextureAtlasSprite sprite = quad.materialInfo().sprite();
            RasterCamera.Texture texture = textures.computeIfAbsent(sprite, WorldMesh::copyTexture);
            // Opaque blocks carry no skylight inside their own cells. Sample in front of the face.
            float illumination = illumination(LightCoordsUtil.getLightCoords(level, pos.relative(quad.direction())));
            int tint = quad.materialInfo().isTinted()
                    ? blockColors.getTintSource(state, quad.materialInfo().tintIndex()).colorInWorld(state, level, pos)
                    : -1;
            var override = quad.materialInfo().shadeDirectionOverride();
            float shade = level.cardinalLighting().byFace(override != null ? override : quad.direction());
            var vertices = new RasterCamera.Vertex[4];
            for (int i = 0; i < vertices.length; i++) {
                var p = quad.position(i);
                float light = shade * illumination * ambientOcclusion(snapshot, pos, quad.direction(), p);
                int color = ARGB.scaleRGB(tint | 0xff000000, light);
                long uv = quad.packedUV(i);
                float u = (UVPair.unpackU(uv) - sprite.getU0()) / (sprite.getU1() - sprite.getU0());
                float v = (UVPair.unpackV(uv) - sprite.getV0()) / (sprite.getV1() - sprite.getV0());
                vertices[i] = new RasterCamera.Vertex(pos.getX() + (double) p.x(), pos.getY() + (double) p.y(),
                        pos.getZ() + (double) p.z(), u, v, color);
            }

            output.add(new MeshQuad(vertices, texture, quad.direction()));
        }
    }

    private static float ambientOcclusion(Map<BlockPos, BlockState> snapshot, BlockPos pos, Direction face,
            Vector3fc vertex) {
        if (face == null) {
            return 1.0f;
        }

        float x = vertex.x();
        float y = vertex.y();
        float z = vertex.z();
        int[] tangentA;
        int[] tangentB;
        if (face.getAxis() == Direction.Axis.X) {
            tangentA = new int[]{0, y < 0.5f ? -1 : 1, 0};
            tangentB = new int[]{0, 0, z < 0.5f ? -1 : 1};
        } else if (face.getAxis() == Direction.Axis.Y) {
            tangentA = new int[]{x < 0.5f ? -1 : 1, 0, 0};
            tangentB = new int[]{0, 0, z < 0.5f ? -1 : 1};
        } else {
            tangentA = new int[]{x < 0.5f ? -1 : 1, 0, 0};
            tangentB = new int[]{0, y < 0.5f ? -1 : 1, 0};
        }

        BlockPos outside = pos.relative(face);
        BlockPos sideA = outside.offset(tangentA[0], tangentA[1], tangentA[2]);
        BlockPos sideB = outside.offset(tangentB[0], tangentB[1], tangentB[2]);
        BlockPos diagonal = outside.offset(tangentA[0] + tangentB[0], tangentA[1] + tangentB[1],
                tangentA[2] + tangentB[2]);
        int dark = (occludes(snapshot, sideA) ? 1 : 0) + (occludes(snapshot, sideB) ? 1 : 0)
                + (occludes(snapshot, diagonal) ? 1 : 0);
        return Math.max(0.84f, 1.0f - dark * 0.035f);
    }

    private static boolean occludes(Map<BlockPos, BlockState> snapshot, BlockPos pos) {
        BlockState state = snapshot.get(pos);
        return state != null && state.canOcclude();
    }

    private static float illumination(int packedLight) {
        int sky = (packedLight >>> 20) & 15;
        int block = (packedLight >>> 4) & 15;
        // Keep material legible in tunnels and outside the player's loaded lighting volume.
        return 0.68f + 0.32f * Math.max(sky, block) / 15.0f;
    }

    private static void captureFluid(ClientLevel level, BlockColors blockColors,
            Map<BlockPos, BlockState> snapshot, Map<TextureAtlasSprite, RasterCamera.Texture> textures,
            List<MeshQuad> output, BlockPos pos, BlockState state) {
        FluidState fluid = state.getFluidState();
        BlockState above = snapshot.getOrDefault(pos.above(), Blocks.AIR.defaultBlockState());
        boolean lava = fluid.is(FluidTags.LAVA);
        boolean surface = above.getFluidState().isEmpty() && !above.canOcclude();
        int sides = 0;

        for (int i = 0; i < WATER_SIDES.length; i++) {
            var neighbor = snapshot.getOrDefault(pos.relative(WATER_SIDES[i]), Blocks.AIR.defaultBlockState());
            if (!fluid.getType().isSame(neighbor.getFluidState().getType()) && !neighbor.canOcclude()) {
                sides |= 1 << i;
            }
        }

        if (!surface && sides == 0) {
            return;
        }

        TextureAtlasSprite sprite = Minecraft.getInstance().getAtlasManager()
                .getAtlasOrThrow(AtlasIds.BLOCKS)
                .getSprite(lava ? Identifier.withDefaultNamespace("block/lava_still") : WATER_STILL);
        RasterCamera.Texture texture = textures.computeIfAbsent(sprite, WorldMesh::copyTexture);
        int tint = lava
                ? -1
                : blockColors.getTintSource(Blocks.WATER.defaultBlockState(), 0)
                        .colorInWorld(Blocks.WATER.defaultBlockState(), level, pos);
        float illumination = lava ? 1 : illumination(LightCoordsUtil.getLightCoords(level, pos.above()));
        int red = Math.round(((tint >>> 16) & 255) * illumination);
        int green = Math.round(((tint >>> 8) & 255) * illumination);
        int blue = Math.round((tint & 255) * illumination);
        int color = (lava ? 255 : WATER_ALPHA) << 24 | red << 16 | green << 8 | blue;
        double y = pos.getY();
        double x = pos.getX();
        double z = pos.getZ();
        float ownHeight = fluid.getType().isSame(above.getFluidState().getType()) ? 1 : fluid.getOwnHeight();
        float nw = waterCornerHeight(snapshot, pos, ownHeight, -1, -1);
        float sw = waterCornerHeight(snapshot, pos, ownHeight, -1, 1);
        float se = waterCornerHeight(snapshot, pos, ownHeight, 1, 1);
        float ne = waterCornerHeight(snapshot, pos, ownHeight, 1, -1);
        RasterCamera.Vertex[] vertices = {
                new RasterCamera.Vertex(x, y + nw, z, 0, 0, color),
                new RasterCamera.Vertex(x, y + sw, z + 1, 0, 1, color),
                new RasterCamera.Vertex(x + 1, y + se, z + 1, 1, 1, color),
                new RasterCamera.Vertex(x + 1, y + ne, z, 1, 0, color)
        };

        if (surface) {
            output.add(new MeshQuad(vertices, texture, Direction.UP));
        }
        for (int i = 0; i < WATER_SIDES.length; i++) {
            if ((sides & (1 << i)) == 0) {
                continue;
            }

            var side = WATER_SIDES[i];
            int first = switch (side) {
                case WEST -> 0;
                case SOUTH -> 1;
                case EAST -> 2;
                default -> 3;
            };
            var a = vertices[first];
            var b = vertices[(first + 1) % 4];
            float shade = level.cardinalLighting().byFace(side);
            int sideColor = WATER_ALPHA << 24 | Math.round(red * shade) << 16 | Math.round(green * shade) << 8
                    | Math.round(blue * shade);
            output.add(new MeshQuad(new RasterCamera.Vertex[]{
                    new RasterCamera.Vertex(a.x(), a.y(), a.z(), 0, 0, sideColor),
                    new RasterCamera.Vertex(b.x(), b.y(), b.z(), 1, 0, sideColor),
                    new RasterCamera.Vertex(b.x(), y, b.z(), 1, 1, sideColor),
                    new RasterCamera.Vertex(a.x(), y, a.z(), 0, 1, sideColor)
            }, texture, side));
        }
    }

    private static float waterCornerHeight(Map<BlockPos, BlockState> snapshot, BlockPos pos, float own, int x, int z) {
        if (own >= 1) {
            return 1;
        }
        float weight = own >= 0.8f ? 10 : 1;
        float sum = own * weight;
        for (int i = 0; i < 3; i++) {
            var sample = pos.offset(i == 0 ? 0 : x, 0, i == 1 ? 0 : z);
            var state = snapshot.getOrDefault(sample, Blocks.AIR.defaultBlockState());
            var fluid = state.getFluidState();
            if (snapshot.get(pos).getFluidState().getType().isSame(fluid.getType())) {
                var above = snapshot.get(sample.above());
                if (above != null && fluid.getType().isSame(above.getFluidState().getType())) {
                    return 1;
                }

                float height = fluid.getOwnHeight();
                float weighted = height >= 0.8f ? 10 : 1;
                sum += height * weighted;
                weight += weighted;
            } else if (!state.canOcclude()) {
                weight++;
            }
        }

        return sum / weight;
    }

    private static boolean isWater(FluidState state) {
        return state.getType() == Fluids.WATER || state.getType() == Fluids.FLOWING_WATER;
    }

    private static RasterCamera.Texture copyTexture(TextureAtlasSprite sprite) {
        SpriteContents contents = sprite.contents();
        NativeImage image = ((SpriteContentsAccessor) (Object) contents).axiom$getOriginalImage();
        int width = Math.min(contents.width(), image.getWidth());
        int height = Math.min(contents.height(), image.getHeight());
        if (width <= 0 || height <= 0) {
            throw new IllegalStateException("Sprite has no readable pixels: " + contents.name());
        }

        int columns = Math.max(1, image.getWidth() / width);
        int frame = sprite.isAnimated() && !contents.getUniqueFrames().isEmpty()
                ? contents.getUniqueFrames().getInt(0)
                : 0;
        int rows = Math.max(1, image.getHeight() / height);
        int frameX = frame % columns * width;
        int frameY = frame / columns * height;
        if (frame < 0 || frame >= columns * rows) {
            frameX = 0;
            frameY = 0;
        }

        if (frameX + width > image.getWidth() || frameY + height > image.getHeight()) {
            frameX = 0;
            frameY = 0;
        }
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                pixels[y * width + x] = image.getPixel(frameX + x, frameY + y);
            }
        }

        return new RasterCamera.Texture(width, height, pixels);
    }

    private record MeshQuad(RasterCamera.Vertex[] vertices, RasterCamera.Texture texture, Direction outward) {
    }
}
