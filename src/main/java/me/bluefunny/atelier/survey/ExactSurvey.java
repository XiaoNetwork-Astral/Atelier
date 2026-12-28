package me.bluefunny.atelier.survey;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.WorkOrigin;

/** Read many small windows with one permission scope, one result and one deferred observation receipt. */
public final class ExactSurvey {
    static final int SNAPSHOT_BYTES = 32 * 1024 * 1024;
    private static final int WINDOW = 4096;
    private static final Set<String> MODES = Set.of("match", "section", "clearance", "corridor", "terrain",
            "connectivity", "cavities", "walk");
    private final BlockBox bounds;
    private final WorldSurvey.Dimensions size;
    private final String mode;
    private final boolean load;
    private final Map<BlockPos, BlockState> projection;
    private final SectionCells known = new SectionCells();
    private final BlockWindows windows;
    private final SpatialMeasure.Columns columns;
    private final AirSearch air;
    private final Walkability.Search walk;
    private final Runs section;
    private final String spec;
    private final BlockState target;
    private final JsonArray samples = new JsonArray();
    private final long volume;
    private long positive;
    private long negative;
    private long unknown;
    private WorldSurvey walkView;
    private BlockBox neighborhood;
    private boolean done;

    public static ExactSurvey begin(ServerPlayer player, JsonObject args, Map<BlockPos, BlockState> projection) {
        String mode = Values.text(args, "mode", "summary");
        if (!MODES.contains(mode)) {
            return null;
        }

        var level = WorkOrigin.level(player);
        var area = mode.equals("walk") ? Walkability.bounds(level, args) : Values.box(args);
        if (!mode.equals("section") && WorldSurvey.fitsWindow(area, Survey.MAX_VOLUME)) {
            return null;
        }

        WorldSurvey.checkRegion(player, area);
        if (!mode.equals("match")) {
            Values.integer(args, "step", 1, 1, Survey.MAX_STEP);
        }
        String requested = mode.equals("match") ? Values.required(args, "block") : null;
        var state = requested == null ? null : Values.state(level, requested);
        return new ExactSurvey(area, mode, args, projection, requested, state);
    }

    ExactSurvey(BlockBox area, String mode, JsonObject args, Map<BlockPos, BlockState> projection, String spec,
            BlockState target) {
        this.bounds = area;
        this.size = new WorldSurvey.Dimensions(area);
        this.mode = mode;
        this.load = Values.flag(args, "load", true);
        this.projection = projection;
        this.spec = spec;
        this.target = target;
        volume = Math.multiplyExact(Math.multiplyExact(size.x(), size.y()), size.z());
        boolean detail = Values.flag(args, "detail", false);
        columns = mode.equals("terrain") || mode.equals("corridor")
                ? new SpatialMeasure.Columns(area, args, detail, mode.equals("terrain"))
                : null;
        air = mode.equals("connectivity") || mode.equals("cavities")
                ? new AirSearch(area, mode, args, detail)
                : null;
        walk = mode.equals("walk") ? Walkability.begin(area, this::walkCell, args) : null;
        long offset = mode.equals("section") ? Values.whole(args, "offset", 0) : 0;
        if (offset < 0 || offset >= volume) {
            throw new IllegalArgumentException("Section offset must identify a cell in the requested region");
        }
        section = mode.equals("section") ? new Runs(offset) : null;
        if (columns == null) {
            // A section can contain a different state at every cell. Combine complete internal
            // pages in one reply until the actual response budget is exhausted.
            int limit = section == null ? WINDOW : Survey.MAX_SECTION_RUNS;
            windows = new BlockWindows(area, limit, mode.equals("match"), offset);
        } else {
            var last = new BlockPos(area.max().getX(), area.min().getY(), area.max().getZ());
            windows = new BlockWindows(BlockBox.of(area.min(), last), Math.max(1, WINDOW / area.sizeY()));
        }
    }

    public CompletableFuture<Boolean> advance(ServerPlayer player, BooleanSupplier cancelled,
            BiConsumer<LevelChunk, BlockPos> watch) {
        requireActive(cancelled);
        if (walk != null) {
            if (walkView != null && !walkView.currentChunks()) {
                walkView = null;
                neighborhood = null;
            }
            try {
                done = !walk.advance();
                return CompletableFuture.completedFuture(!done);
            } catch (MissingWindow missing) {
                var area = around(missing.at);
                return WorldSurvey.read(player, area, load, null, cancelled).thenApply(view -> {
                    requireActive(cancelled);
                    neighborhood = area;
                    walkView = view.withProjection(projection).inspect(watch);
                    // Use the delivered view while its tickets still cover the first reads.
                    try {
                        done = !walk.advance();
                        return !done;
                    } catch (MissingWindow nextWindow) {
                        return true;
                    }
                });
            }
        }
        if (!windows.hasNext()) {
            done = air == null || !air.advance();
            return CompletableFuture.completedFuture(!done);
        }

        var area = next();
        return WorldSurvey.read(player, area, load, null, cancelled).thenApply(view -> {
            requireActive(cancelled);
            view.withProjection(projection).inspect(watch);
            return accept(area, view::state);
        });
    }

    private static void requireActive(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new IllegalStateException("Survey stopped or the world, permissions or projection changed");
        }
    }

    private static final class MissingWindow extends RuntimeException {
        private final BlockPos at;

        private MissingWindow(BlockPos at) {
            super(null, null, false, false);
            this.at = at.immutable();
        }
    }

    private BlockState walkCell(BlockPos pos) {
        if (neighborhood == null || !neighborhood.contains(pos)) {
            throw new MissingWindow(pos);
        }
        var state = walkView.state(pos);
        if (state != null) {
            observe(pos);
        }
        return state;
    }

    private BlockBox around(BlockPos at) {
        int x = at.getX() & ~15;
        int z = at.getZ() & ~15;
        return BlockBox.of(new BlockPos(Math.max(x - 16, bounds.min().getX()), bounds.min().getY(),
                Math.max(z - 16, bounds.min().getZ())),
                new BlockPos(Math.min(x + 31, bounds.max().getX()), bounds.max().getY(),
                        Math.min(z + 31, bounds.max().getZ())));
    }

    private void observe(BlockPos pos) {
        if (!projection.containsKey(pos)) {
            known.add(pos);
        }
    }

    BlockBox next() {
        var slice = windows.next();
        if (columns == null) {
            return slice;
        }
        return BlockBox.of(slice.min(), new BlockPos(slice.max().getX(), bounds.max().getY(), slice.max().getZ()));
    }

    boolean accept(BlockBox page, Function<BlockPos, BlockState> read) {
        var measured = Survey.observing(read, this::observe);
        if (section != null) {
            done = !section.accept(page, read);
        } else if (columns != null) {
            boolean terrain = mode.equals("terrain");
            columns.add(page, terrain ? read : measured, terrain ? this::observe : null);
        } else if (air != null) {
            air.add(page, measured);
        } else {
            count(page, measured);
        }
        done |= !windows.hasNext() && air == null;
        return !done;
    }

    private void count(BlockBox page, Function<BlockPos, BlockState> measured) {
        JsonObject part;
        JsonArray examples;
        if (target != null) {
            part = WorldSurvey.match(page, spec, target, measured);
            positive += part.get("matched").getAsLong();
            negative += part.get("different").getAsLong();
            unknown += part.get("unknown").getAsLong();
            examples = part.getAsJsonArray("differences");
        } else {
            long cells = (long) page.sizeX() * page.sizeY() * page.sizeZ();
            part = Survey.clearance(page, measured, cells);
            positive += part.get("clear").getAsLong();
            negative += part.get("blocked").getAsLong();
            unknown += part.getAsJsonObject("volume").get("unknown").getAsLong();
            examples = part.getAsJsonArray("blockerSamples");
        }
        for (var example : examples) {
            if (samples.size() == 32) {
                break;
            }
            samples.add(example);
        }
    }

    public List<SectionCells> observed() {
        return section != null && section.tail != null ? List.of(known, section.tail) : List.of(known);
    }

    public JsonObject finish() {
        if (!done) {
            throw new IllegalStateException("Incomplete survey");
        }
        JsonObject value;
        if (section != null) {
            value = section.finish();
        } else if (walk != null) {
            value = walk.result();
        } else if (air != null) {
            value = air.result();
        } else if (columns != null) {
            value = columns.result();
        } else {
            value = new JsonObject();
            value.addProperty("ok", true);
            if (target != null) {
                value.addProperty("block", spec);
                value.addProperty("matched", positive);
                value.addProperty("unknown", unknown);
                value.addProperty("different", negative);
                value.add("differences", samples);
                return value;
            }

            value.addProperty("mode", "clearance");
            Survey.addVolume(value, volume, positive + negative, unknown);
            value.addProperty("measurable", unknown == 0);
            value.addProperty("clear", positive);
            value.addProperty("blocked", negative);
            value.add("blockerSamples", samples);
            value.addProperty("blockerSamplesTruncated", negative > samples.size());
        }
        return Survey.finish(value, bounds, size, null, volume);
    }

    /**
     * The continuation fields also take space. Keep a tentative tail only when a complete reply can still fit but a
     * paginated reply would have to stop earlier.
     */
    private final class Runs {
        private final long offset;
        private final JsonArray runs = new JsonArray();
        private final int completeHeader;
        private final int pageHeader;
        private BlockState state;
        private long length;
        private long cursor;
        private long readable;
        private int characters;
        private long nextDigit;
        private SectionCells tail;
        private long pageEnd;
        private long pageReadable;
        private long pageLength;
        private int pageRuns;

        private Runs(long offset) {
            this.offset = offset;
            cursor = offset;
            completeHeader = headerSize(false);
            pageHeader = headerSize(true) - digits(offset);
        }

        private int headerSize(boolean more) {
            var result = header(more);
            result.add("runs", new JsonArray());
            // Remove the three zero placeholders in the volume counters.
            return Survey.finish(result, bounds, size, null, volume).toString().length() - 3;
        }

        private int digits(long value) {
            int count = 1;
            while (value >= 10) {
                count++;
                value /= 10;
            }
            return count;
        }

        boolean accept(BlockBox area, Function<BlockPos, BlockState> read) {
            for (int y = area.min().getY(); y <= area.max().getY(); y++) {
                for (int z = area.min().getZ(); z <= area.max().getZ(); z++) {
                    for (int x = area.min().getX(); x <= area.max().getX(); x++) {
                        var pos = new BlockPos(x, y, z);
                        if (!append(pos, read.apply(pos))) {
                            return false;
                        }
                    }
                }
            }
            return true;
        }

        private boolean append(BlockPos pos, BlockState block) {
            JsonArray run = null;
            if (length == 0 || !Objects.equals(block, state)) {
                run = Survey.sectionRun(pos.getX(), pos.getY(), pos.getZ(), 1, block);
                characters += run.toString().length() + (runs.isEmpty() ? 0 : 1);
            } else if (length + 1 == nextDigit) {
                characters++;
            }

            long end = cursor + 1;
            long measured = readable + (block == null ? 0 : 1);
            int used = characters + digits(end - offset) + digits(measured) + digits(end - offset - measured);
            if (used + completeHeader > Survey.MAX_RESPONSE_CHARS) {
                return false;
            }
            if (tail == null && end < volume && used + pageHeader + digits(end) > Survey.MAX_RESPONSE_CHARS) {
                pageEnd = cursor;
                pageReadable = readable;
                pageLength = length;
                pageRuns = runs.size();
                tail = new SectionCells();
            }

            if (run != null) {
                closeRun();
                state = block;
                runs.add(run);
                length = 0;
                nextDigit = 10;
            } else if (length + 1 == nextDigit) {
                nextDigit = nextDigit > Long.MAX_VALUE / 10 ? Long.MAX_VALUE : nextDigit * 10;
            }
            cursor = end;
            readable = measured;
            length++;
            if (block != null && !projection.containsKey(pos)) {
                (tail == null ? known : tail).add(pos);
            }
            return true;
        }

        private void closeRun() {
            if (length != 0) {
                runs.get(runs.size() - 1).getAsJsonArray().set(3, new JsonPrimitive(length));
            }
        }

        private JsonObject header(boolean more) {
            var result = new JsonObject();
            result.addProperty("ok", true);
            result.addProperty("mode", "section");
            result.addProperty("traversal", "y,z,x (x fastest); runs continue across rows");
            result.addProperty("runFields", "[x,y,z,length,state]; absolute coordinates; ? means unreadable");
            result.addProperty("offset", offset);
            result.addProperty("totalCells", volume);
            if (more) {
                result.addProperty("nextOffset", cursor);
                result.addProperty("next", "The remaining exact states do not fit in the response page. "
                        + "Use the same bounds and source with offset=nextOffset. Only reported cells count as read.");
            }
            Survey.addVolume(result, cursor - offset, readable, cursor - offset - readable);
            return result;
        }

        JsonObject finish() {
            if (cursor < volume && tail != null) {
                cursor = pageEnd;
                readable = pageReadable;
                length = pageLength;
                while (runs.size() > pageRuns) {
                    runs.remove(runs.size() - 1);
                }
                tail = null;
            }
            if (cursor == offset) {
                return Values.error("One exact block state cannot fit in a 48000-character response.");
            }
            closeRun();
            var result = header(cursor < volume);
            result.add("runs", runs);
            return result;
        }
    }
}
