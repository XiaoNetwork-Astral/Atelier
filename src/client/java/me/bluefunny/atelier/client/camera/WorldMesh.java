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
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.FastColor;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.camera.RasterCamera;
import me.bluefunny.atelier.camera.SurfaceQuality;
import me.bluefunny.atelier.client.BedGeometry;
import me.bluefunny.atelier.client.mixin.SpriteContentsAccessor;

public final class WorldMesh {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final Direction[] WATER_SIDES = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
    private static final ResourceLocation WATER_STILL = ResourceLocation.withDefaultNamespace("block/water_still");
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
        PoseStack pose = new PoseStack();
        var view = new Snapshot(level, snapshot);

        for (BlockPos pos : positions) {
            BlockState state = snapshot.get(pos);
            if (state.getBlock() instanceof BedBlock bed) {
                var sprite = Sheets.BED_TEXTURES[bed.getColor().getId()].sprite();
                var texture = textures.computeIfAbsent(sprite, WorldMesh::copyTexture);
                var collector = new QuadCollector(sprite) {
                    @Override
                    public VertexConsumer setNormal(float x, float y, float z) {
                        if (count == 4) {
                            mesh.add(new MeshQuad(finish(pos), texture, Direction.getNearest(x, y, z)));
                            count = 0;
                        }

                        return this;
                    }
                };
                BedGeometry.draw(state, pos, pose, collector);
            } else if (state.getRenderShape() == RenderShape.MODEL) {
                captureBlock(level, blockColors, snapshot, textures, mesh, pos, state, pose, view);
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
            if (normal.dot(Vec3.atLowerCornerOf(quad.outward.getNormal())) < 0) {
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
            List<MeshQuad> output, BlockPos pos, BlockState state, PoseStack pose, Snapshot view) {
        BakedModel model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
        for (Direction direction : DIRECTIONS) {
            if (Block.shouldRenderFace(state, view, pos, direction, pos.relative(direction))) {
                captureQuads(level, blockColors, snapshot, textures, output, pos, state, direction, model, pose);
            }
        }

        captureQuads(level, blockColors, snapshot, textures, output, pos, state, null, model, pose);
    }

    // Never sample hidden neighbours from the live world to decide whether to remove a face.
    private record Snapshot(ClientLevel level, Map<BlockPos, BlockState> states)
            implements
                BlockGetter {
        public BlockState getBlockState(BlockPos pos) {
            return states.getOrDefault(pos, Blocks.AIR.defaultBlockState());
        }

        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        public int getMinBuildHeight() {
            return level.getMinBuildHeight();
        }

        public int getHeight() {
            return level.getHeight();
        }
    }

    private static void captureQuads(ClientLevel level, BlockColors blockColors,
            Map<BlockPos, BlockState> snapshot, Map<TextureAtlasSprite, RasterCamera.Texture> textures,
            List<MeshQuad> output, BlockPos pos, BlockState state, Direction direction, BakedModel model,
            PoseStack pose) {
        for (BakedQuad quad : model.getQuads(state, direction, RandomSource.create(state.getSeed(pos)))) {
            TextureAtlasSprite sprite = quad.getSprite();
            RasterCamera.Texture texture = textures.computeIfAbsent(sprite, WorldMesh::copyTexture);
            // Opaque blocks carry no skylight inside their own cells. Sample in front of the face.
            float illumination = illumination(LevelRenderer.getLightColor(level, pos.relative(quad.getDirection())));
            int tint = quad.getTintIndex() < 0
                    ? 0xffffffff
                    : blockColors.getColor(state, level, pos, quad.getTintIndex());
            float red = ((tint >>> 16) & 255) / 255.0f;
            float green = ((tint >>> 8) & 255) / 255.0f;
            float blue = (tint & 255) / 255.0f;
            float[] brightness = new float[4];
            int[] lightmap = {0, 0, 0, 0};
            int[] packedVertices = quad.getVertices();

            for (int i = 0; i < 4; i++) {
                brightness[i] = (quad.isShade() ? level.getShade(quad.getDirection(), true) : 1.0f)
                        * ambientOcclusion(snapshot, pos, quad.getDirection(), packedVertices, i) * illumination;
            }

            QuadCollector collector = new QuadCollector(sprite);
            collector.putBulkData(pose.last(), quad, brightness, red, green, blue, 1.0f, lightmap, 0, true);
            RasterCamera.Vertex[] vertices = collector.finish(pos);
            if (vertices != null) {
                output.add(new MeshQuad(vertices, texture, quad.getDirection()));
            }
        }
    }

    private static float ambientOcclusion(Map<BlockPos, BlockState> snapshot, BlockPos pos, Direction face,
            int[] packedVertices, int vertexIndex) {
        if (face == null) {
            return 1.0f;
        }

        int base = vertexIndex * 8;
        float x = Float.intBitsToFloat(packedVertices[base]);
        float y = Float.intBitsToFloat(packedVertices[base + 1]);
        float z = Float.intBitsToFloat(packedVertices[base + 2]);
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

        TextureAtlasSprite sprite = Minecraft.getInstance().getModelManager()
                .getAtlas(ModelBakery.WATER_FLOW.atlasLocation())
                .getSprite(lava ? ResourceLocation.withDefaultNamespace("block/lava_still") : WATER_STILL);
        RasterCamera.Texture texture = textures.computeIfAbsent(sprite, WorldMesh::copyTexture);
        int tint = lava ? -1 : blockColors.getColor(Blocks.WATER.defaultBlockState(), level, pos, 0);
        float illumination = lava ? 1 : illumination(LevelRenderer.getLightColor(level, pos.above()));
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
            float shade = level.getShade(side, true);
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
        int frame = contents.getUniqueFrames().findFirst().orElse(0);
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
                pixels[y * width + x] = FastColor.ABGR32.fromArgb32(
                        image.getPixelRGBA(frameX + x, frameY + y));
            }
        }

        return new RasterCamera.Texture(width, height, pixels);
    }

    private record MeshQuad(RasterCamera.Vertex[] vertices, RasterCamera.Texture texture, Direction outward) {
    }

    private static class QuadCollector implements VertexConsumer {
        private final TextureAtlasSprite sprite;
        private final float[] x = new float[4];
        private final float[] y = new float[4];
        private final float[] z = new float[4];
        private final float[] u = new float[4];
        private final float[] v = new float[4];
        private final int[] color = new int[4];
        int count;

        private QuadCollector(TextureAtlasSprite sprite) {
            this.sprite = sprite;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            if (count >= 4) {
                throw new IllegalStateException("A baked quad emitted more than four vertices");
            }

            this.x[count] = x;
            this.y[count] = y;
            this.z[count] = z;
            color[count] = 0xffffffff;
            count++;
            return this;
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            int index = currentIndex();
            color[index] = clamp(alpha) << 24 | clamp(red) << 16 | clamp(green) << 8 | clamp(blue);
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            int index = currentIndex();
            this.u[index] = sprite.getUOffset(u);
            this.v[index] = sprite.getVOffset(v);
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this;
        }

        RasterCamera.Vertex[] finish(BlockPos pos) {
            if (count != 4) {
                return null;
            }
            RasterCamera.Vertex[] result = new RasterCamera.Vertex[4];
            for (int i = 0; i < 4; i++) {
                // Leave baked model vertices in local floats until applying the world position.
                result[i] = new RasterCamera.Vertex(pos.getX() + (double) x[i], pos.getY() + (double) y[i],
                        pos.getZ() + (double) z[i], u[i], v[i], color[i]);
            }
            return result;
        }

        private int currentIndex() {
            if (count == 0) {
                throw new IllegalStateException("Vertex attributes arrived before a position");
            }
            return count - 1;
        }

        private static int clamp(int component) {
            return Math.max(0, Math.min(255, component));
        }
    }
}
