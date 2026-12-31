package me.bluefunny.atelier.client.axiom;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.protocol.Values;

final class FluidBrush {
    private static final int FULL = 8;
    private static final Direction[] HORIZONTAL = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};

    private final Canvas canvas;
    private final BlockState material;
    private final boolean snow;
    private final boolean water;
    private final boolean infinite;
    private final boolean support;
    private final double decay;
    private final Map<BlockPos, Cell> cells = new LinkedHashMap<>();

    private FluidBrush(Canvas canvas, JsonObject cfg) {
        this.canvas = canvas;
        material = switch (Values.text(cfg, "block", "water").strip()) {
            case "water", "minecraft:water" -> Blocks.WATER.defaultBlockState();
            case "lava", "minecraft:lava" -> Blocks.LAVA.defaultBlockState();
            case "snow", "minecraft:snow" -> Blocks.SNOW.defaultBlockState();
            default -> throw new IllegalArgumentException("Fluid ball block must be water, lava or snow; use amount");
        };
        snow = material.is(Blocks.SNOW);
        water = material.is(Blocks.WATER);
        infinite = Values.flag(cfg, "infiniteSources", true);
        support = Values.flag(cfg, "requireSupportToFlow", true);
        decay = (double) FULL / Math.max(1, Values.integer(cfg, "flowLength", 8, 0, 32));
    }

    static void apply(Canvas c, JsonObject cfg, Set<BlockPos> cells) {
        var brush = new FluidBrush(c, cfg);
        int quality = Values.integer(cfg, "quality", 10, 1, 16);
        boolean edges = Values.flag(cfg, "fillEdges", true);
        boolean remove = Values.flag(cfg, "removeFluidsWithoutSource", true);
        double amount = amount(cfg);
        if (amount == 0) {
            return;
        }

        brush.seed(cells, amount, edges);
        if (brush.cells.isEmpty()) {
            return;
        }
        brush.settle();
        for (int step = 0; step < quality && brush.spread(); step++) {
            brush.settle();
        }
        if (remove) {
            brush.connectSources();
        }
        brush.write(remove);
    }

    private static double amount(JsonObject cfg) {
        if (!cfg.has("amount")) {
            return FULL;
        }
        var value = cfg.get("amount");
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                BigDecimal number = value.getAsBigDecimal();
                if (number.signum() >= 0 && number.compareTo(BigDecimal.valueOf(FULL)) <= 0) {
                    return number.doubleValue();
                }
            } catch (NumberFormatException ignored) {
                // Non-finite numbers use the same field error.
            }
        }
        throw new IllegalArgumentException("amount must be a finite number between 0 and 8");
    }

    private void seed(Set<BlockPos> positions, double amount, boolean edges) {
        canvas.cost(positions.size());
        var order = new ArrayList<>(positions);
        order.sort(Comparator.naturalOrder());
        for (var pos : order) {
            canvas.cost(1);
            if (!canvas.area.contains(pos)) {
                throw new IllegalArgumentException("Include fluid ball seed " + pos.toShortString() + " in from/to");
            }
            var cell = original(pos);
            if (cell == null) {
                continue;
            }
            if (!edges) {
                canvas.cost(1);
                var below = original(pos.below());
                if (below != null && !below.host && below.amount < FULL) {
                    continue;
                }
            }
            cell.amount = Math.min(FULL, cell.amount + amount);
            cell.pinned = infinite && !cell.host && cell.amount == FULL;
            cells.put(cell.pos, cell);
        }
    }

    private Cell original(BlockPos pos) {
        if (!canvas.selected(pos)) {
            return null;
        }
        var state = canvas.at(pos);
        if (state.is(Blocks.VOID_AIR) || state.hasBlockEntity() || canvas.entity(pos) != Canvas.ENTITY_NONE) {
            return null;
        }
        if (state.is(material.getBlock())) {
            int level = state.getValue(snow ? BlockStateProperties.LAYERS : BlockStateProperties.LEVEL);
            boolean falling = !snow && level >= FULL;
            int amount = snow ? level : falling ? FULL : FULL - level;
            return new Cell(pos, state, false, amount, falling, infinite && amount == FULL && !falling);
        }
        if (!state.getFluidState().isEmpty()) {
            return null;
        }
        if (state.hasProperty(BlockStateProperties.WATERLOGGED)) {
            return water ? new Cell(pos, state, true, 0, false, false) : null;
        }
        return state.canBeReplaced() ? new Cell(pos, state, false, 0, false, false) : null;
    }

    private Cell sample(BlockPos pos) {
        var cell = cells.get(pos);
        return cell == null ? original(pos) : cell;
    }

    private void settle() {
        canvas.cost(cells.size());
        var tops = new ArrayList<Cell>();
        for (var cell : cells.values()) {
            if (!cell.host && cell.amount > 0) {
                tops.add(cell);
            }
        }
        tops.sort(Comparator.comparingInt((Cell cell) -> cell.pos.getY()).reversed());
        var settled = new HashSet<BlockPos>();
        var column = new ArrayList<Cell>();
        for (var top : tops) {
            if (settled.contains(top.pos)) {
                continue;
            }
            column.clear();
            var current = top;
            int pin = -1;
            double volume = 0;
            while (current != null) {
                if (cells.containsKey(current.pos)) {
                    settled.add(current.pos);
                }
                if (pin < 0) {
                    if (current.pinned) {
                        pin = column.size();
                    } else {
                        volume += current.amount;
                    }
                }
                column.add(current);
                if (current.host) {
                    break;
                }
                canvas.cost(1);
                current = sample(current.pos.below());
            }

            // Pack finite volume from the bottom up. A pinned cell feeds only the column below it.
            for (int i = column.size() - 1; i >= 0; i--) {
                var cell = column.get(i);
                boolean fed = pin >= 0 && i >= pin;
                double next = fed ? FULL : Math.min(FULL, volume);
                if (!fed) {
                    volume -= next;
                }
                // A host terminates the column, so only cells with a cell below can be falling.
                boolean falling = fed && i > pin && i + 1 < column.size();
                if (cell.amount != next || cell.falling != falling) {
                    cells.putIfAbsent(cell.pos, cell);
                    cell.amount = next;
                    cell.falling = falling;
                }
            }
        }
    }

    private boolean spread() {
        canvas.cost(cells.size());
        var active = new ArrayList<Cell>();
        for (var cell : cells.values()) {
            if (!cell.host && cell.amount > 0) {
                cell.active = true;
                active.add(cell);
            }
        }
        var transfers = new ArrayList<Transfer>();
        for (var cell : active) {
            canvas.cost(HORIZONTAL.length);
            for (var direction : HORIZONTAL) {
                var other = sample(cell.pos.relative(direction));
                if (other == null || other.active && cell.pos.compareTo(other.pos) > 0) {
                    continue;
                }
                var from = cell.amount >= other.amount ? cell : other;
                var to = from == cell ? other : cell;
                double gap = from.amount - to.amount - decay;
                if (gap > 0 && !from.host && (!support || supported(from))) {
                    cells.putIfAbsent(other.pos, other);
                    from.outgoing++;
                    transfers.add(new Transfer(from, to, from.pinned ? gap : gap / 2));
                }
            }
        }
        // Evaluate all faces against the same volumes, then share donors and cap recipient capacity.
        canvas.cost(transfers.size());
        for (var transfer : transfers) {
            transfer.to.incoming += transfer.requested();
        }
        canvas.cost(transfers.size());
        for (var transfer : transfers) {
            var to = transfer.to;
            var from = transfer.from;
            double moved = transfer.requested() * Math.min(1, (FULL - to.amount) / to.incoming);
            to.delta += moved;
            if (!from.pinned) {
                from.delta -= moved;
            }
        }
        canvas.cost(cells.size());
        for (var cell : cells.values()) {
            cell.amount = Math.clamp(cell.amount + cell.delta, 0, FULL);
            cell.active = false;
            cell.outgoing = 0;
            cell.incoming = 0;
            cell.delta = 0;
        }
        return !transfers.isEmpty();
    }

    private boolean supported(Cell cell) {
        canvas.cost(1);
        var pos = cell.pos.below();
        var below = sample(pos);
        if (below != null) {
            return below.host || (below.amount == FULL && !below.falling);
        }
        // Simulation is closed at the workspace edge, but an unreadable floor inside is not a wall.
        if (canvas.area.contains(pos) && (!canvas.known(pos) || canvas.at(pos).is(Blocks.VOID_AIR))) {
            throw new IllegalArgumentException("Unknown fluid support at " + pos.toShortString());
        }
        return true;
    }

    private void connectSources() {
        canvas.cost(cells.size());
        var queue = new ArrayDeque<Cell>();
        for (var cell : cells.values()) {
            int amount = cell.rounded();
            if (amount == FULL || (amount > 0 && touchesSource(cell.pos))) {
                cell.connected = true;
                if (!cell.host) {
                    queue.addLast(cell);
                }
            }
        }
        while (!queue.isEmpty()) {
            var cell = queue.removeFirst();
            canvas.cost(HORIZONTAL.length);
            for (var direction : HORIZONTAL) {
                var next = cells.get(cell.pos.relative(direction));
                if (next != null && !next.connected && next.rounded() > 0) {
                    next.connected = true;
                    if (!next.host) {
                        queue.addLast(next);
                    }
                }
            }
        }
    }

    private boolean touchesSource(BlockPos pos) {
        // An unchanged adjacent source can anchor cleanup without adding any untouched fluid to the write set.
        canvas.cost(HORIZONTAL.length);
        for (var direction : HORIZONTAL) {
            var neighbor = pos.relative(direction);
            if (!cells.containsKey(neighbor)) {
                var original = original(neighbor);
                if (original != null && original.rounded() == FULL) {
                    return true;
                }
            }
        }
        return false;
    }

    private void write(boolean remove) {
        canvas.cost(cells.size());
        var writes = new ArrayList<Cell>();
        for (var cell : cells.values()) {
            int amount = remove && !cell.connected ? 0 : cell.rounded();
            if (amount == 0) {
                cell.output = cell.original.is(material.getBlock()) ? Canvas.AIR : cell.original;
            } else if (cell.host) {
                cell.output = cell.original.setValue(BlockStateProperties.WATERLOGGED, true);
            } else if (snow) {
                cell.output = material.setValue(BlockStateProperties.LAYERS, amount);
            } else {
                int level = cell.falling && amount == FULL ? FULL : FULL - amount;
                cell.output = material.setValue(BlockStateProperties.LEVEL, level);
            }
            if (cell.output != cell.original) {
                writes.add(cell);
            }
        }
        canvas.requireCost(writes.size());
        for (var cell : writes) {
            canvas.put(cell.pos, cell.output);
        }
    }

    private record Transfer(Cell from, Cell to, double raw) {
        double requested() {
            return from.pinned ? raw : raw / from.outgoing;
        }
    }

    private static final class Cell {
        final BlockPos pos;
        final BlockState original;
        final boolean host;
        double amount;
        boolean falling;
        boolean pinned;
        boolean active;
        boolean connected;
        int outgoing;
        double incoming;
        double delta;
        BlockState output;

        Cell(BlockPos pos, BlockState original, boolean host, double amount, boolean falling, boolean pinned) {
            this.pos = pos.immutable();
            this.original = original;
            this.host = host;
            this.amount = amount;
            this.falling = falling;
            this.pinned = pinned;
        }

        int rounded() {
            return (int) Math.round(amount);
        }
    }
}
