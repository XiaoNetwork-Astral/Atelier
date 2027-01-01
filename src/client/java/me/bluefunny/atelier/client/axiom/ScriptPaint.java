package me.bluefunny.atelier.client.axiom;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.mask.LuaHelper;

import org.luaj.vm2.Globals;
import org.luaj.vm2.Lua;
import org.luaj.vm2.LuaClosure;
import org.luaj.vm2.LuaError;
import org.luaj.vm2.LuaFunction;
import org.luaj.vm2.LuaTable;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.Prototype;
import org.luaj.vm2.Varargs;
import org.luaj.vm2.compiler.LuaC;
import org.luaj.vm2.lib.DebugLib;
import org.luaj.vm2.lib.VarArgFunction;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

/**
 * The editor's native ids, block functions and Lua dialect in a fresh expression environment. No libraries with I/O,
 * chunk loading, bytecode loading, shared globals or editor callbacks.
 */
final class ScriptPaint {
    private ScriptPaint() {
    }

    static void run(Canvas c, JsonObject cfg) {
        var mode = Canvas.choice(cfg, "mode", "brush", "command");
        Set<BlockPos> cells;
        if (mode.equals("command")) {
            if (cfg.has("points") || cfg.has("brush") || cfg.has("radius") || cfg.has("brushHeight")) {
                throw new IllegalArgumentException("A script command uses at, not a brush or points");
            }
            cells = Set.of(c.point(cfg, "at"));
        } else {
            if (cfg.has("at")) {
                throw new IllegalArgumentException("Use at with mode=command");
            }
            cells = c.stroke(cfg).cells();
        }
        var execute = c.source(cfg);
        var brush = compile(c, cfg, true);
        for (var p : cells) {
            c.cost(1);
            if (c.at(p).is(Blocks.VOID_AIR) || !execute.test(p)) {
                continue;
            }
            var result = brush.evaluate(p).arg1();
            if (result.isnil()) {
                continue;
            }
            if (!result.isint()) {
                throw new IllegalArgumentException("Lua brush must return a block ID such as blocks.stone or nil");
            }
            BlockState state = LuaHelper.internalIdToState(result.toint());
            if (state == null) {
                throw new IllegalArgumentException("Lua brush returned an unknown block ID");
            }
            output(c, p, state);
        }
    }

    private static final Set<String> CONDITION_FIELDS = Set.of("script", "variables", "parameters");

    static Predicate<BlockPos> condition(Canvas c, JsonElement value) {
        var cfg = value.isJsonObject() ? value.getAsJsonObject() : null;
        if (cfg == null || !CONDITION_FIELDS.containsAll(cfg.keySet())) {
            throw new IllegalArgumentException("lua expects script with optional variables and parameters");
        }
        var predicate = compile(c, cfg, false);
        return p -> {
            var result = predicate.evaluate(p);
            if (result.narg() != 1 || !result.arg1().isboolean()) {
                throw new IllegalArgumentException("Lua condition must return exactly one boolean");
            }
            return result.arg1().toboolean();
        };
    }

    private record Program(Globals globals, LuaClosure closure, Meter meter, String name) {
        Varargs evaluate(BlockPos p) {
            try {
                LuaHelper.setPosition(globals, p.getX(), p.getY(), p.getZ());
                meter.begin();
                var result = closure.invoke();
                meter.finish();
                return result;
            } catch (LuaError ex) {
                throw failure(name, ex);
            } catch (StackOverflowError ex) {
                throw new IllegalArgumentException("Lua " + name + " runtime error: stack limit exceeded", ex);
            }
        }
    }

    private static IllegalArgumentException failure(String name, LuaError ex) {
        if (ex.getCause() instanceof IllegalArgumentException rejected) {
            return rejected;
        }
        return new IllegalArgumentException("Lua " + name + " runtime error: " + ex.getMessage(), ex);
    }

    private static Program compile(Canvas c, JsonObject cfg, boolean brush) {
        var name = brush ? "brush" : "condition";
        String source = Values.required(cfg, "script");
        if (source.length() > 2048) {
            throw new IllegalArgumentException("Shorten the Lua " + name + " to 2048 UTF-16 code units");
        }

        Prototype program;
        try {
            program = LuaC.instance.compile(new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)), name);
        } catch (IOException | LuaError ex) {
            throw new IllegalArgumentException("Lua " + name + " syntax error: " + ex.getMessage(), ex);
        } catch (StackOverflowError ex) {
            throw new IllegalArgumentException("Lua " + name + " syntax is too deeply nested", ex);
        }

        validate(program);
        try {
            var environment = new Globals();
            var helpers = new Globals();
            LuaHelper.initializeGeneric(helpers, (x, y, z, state) -> {
                if (!brush) {
                    throw new LuaError("Lua conditions cannot write blocks");
                }
                output(c, new BlockPos(x, y, z), state);
            });
            for (String key : List.of("isSolid", "isBlockTagged", "getFluidBlockStateOrAir", "getSimplexNoise",
                    "getVoronoiEdgeNoise", "getBlockProperty", "getBlockRGB", "findClosestBlockToRGB",
                    "withBlockProperty", "blocks")) {
                environment.set(key, helpers.get(key));
            }

            environment.set("getBlock",
                    fn(a -> LuaValue.valueOf(LuaHelper.blockToInternalId(read(c, point(a)).getBlock()))));
            environment.set("getBlockState",
                    fn(a -> LuaValue.valueOf(LuaHelper.stateToInternalId(read(c, point(a))))));
            environment.set("getHighestBlockYAt", fn(a -> {
                int x = a.checkint(1);
                int z = a.checkint(2);
                int top = c.area.max().getY();
                c.inside(new BlockPos(x, top, z));

                for (int y = top; y >= c.area.min().getY(); y--) {
                    c.cost(1);
                    var p = new BlockPos(x, y, z);
                    if (!read(c, p).isAir() && c.collision(p)) {
                        return LuaValue.valueOf(y);
                    }
                }

                return LuaValue.NIL;
            }));
            if (brush) {
                environment.set("setBlock", helpers.get("setBlock"));
                environment.set("isSelected", fn(a -> LuaValue.valueOf(c.selected(point(a)))));
                var player = Minecraft.getInstance().player;
                var active = cfg.has("block") ? Canvas.block(cfg) : null;
                if (player != null && !AtelierClient.session().anchors().hidden(BlockBox.of(player.blockPosition()))) {
                    EditorInput.run(c, active == null ? Canvas.AIR : active, null, () -> {
                        LuaHelper.updateExtraVariables(environment);
                        return null;
                    });
                }

                environment.set("activeBlockState", active == null
                        ? LuaValue.NIL
                        : LuaValue.valueOf(LuaHelper.stateToInternalId(active)));
            }
            environment.set("variables", ScriptParameters.bind(cfg));
            environment.set("math", math(brush ? Canvas.random(cfg) : null));
            // Each environment owns its hook; every script on this canvas consumes the same meter.
            var meter = c.scriptMeter();
            environment.load(new Budget(meter));
            environment.set("debug", LuaValue.NIL);
            return new Program(environment, new LuaClosure(program, environment), meter, name);
        } catch (LuaError ex) {
            throw failure(name, ex);
        } catch (StackOverflowError ex) {
            throw new IllegalArgumentException("Lua " + name + " runtime error: stack limit exceeded", ex);
        }
    }

    private static BlockState read(Canvas c, BlockPos p) {
        var state = c.at(c.inside(p));
        if (!c.known(p) || state.is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("Lua cannot read " + p.toShortString() + " as a block");
        }
        return state;
    }

    private static void output(Canvas c, BlockPos p, BlockState state) {
        c.inside(p);
        if (!c.selected(p)) {
            c.cost(1);
            return;
        }
        if (state == null || state.is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("Provide a valid Lua brush material; VOID_AIR is not a material");
        }
        var before = read(c, p);
        if (state != before && (before.hasBlockEntity() || c.entity(p) == Canvas.ENTITY_PRESENT)) {
            throw new IllegalArgumentException("Lua brush cannot preserve block entity data at " + p.toShortString());
        }
        c.put(p, state, false);
    }

    private static BlockPos point(Varargs a) {
        return new BlockPos(a.checkint(1), a.checkint(2), a.checkint(3));
    }

    private static VarArgFunction fn(Function<Varargs, LuaValue> call) {
        return new VarArgFunction() {
            @Override
            public Varargs invoke(Varargs args) {
                return call.apply(args);
            }
        };
    }

    private static LuaTable math(Random random) {
        var math = new LuaTable();
        math.set("pi", LuaValue.valueOf(Math.PI));
        for (String id : List.of("sin", "cos", "tan", "atan", "atan2", "abs", "min", "max", "floor", "ceil", "sqrt",
                "exp", "log", "pow", "random")) {
            if (random == null && id.equals("random")) {
                continue;
            }
            math.set(id, fn(a -> {
                if (id.equals("random")) {
                    if (a.narg() == 0) {
                        return LuaValue.valueOf(random.nextDouble());
                    }

                    int lo = a.narg() == 1 ? 1 : a.checkint(1);
                    int hi = a.checkint(a.narg());
                    if (lo > hi) {
                        throw new LuaError("Invalid random interval");
                    }

                    return LuaValue.valueOf((int) random.nextLong(lo, (long) hi + 1));
                }
                double x = a.checkdouble(1);
                return LuaValue.valueOf(switch (id) {
                    case "sin" -> Math.sin(x);
                    case "cos" -> Math.cos(x);
                    case "tan" -> Math.tan(x);
                    case "atan" -> Math.atan(x);
                    case "atan2" -> Math.atan2(x, a.checkdouble(2));
                    case "abs" -> Math.abs(x);
                    case "floor" -> Math.floor(x);
                    case "ceil" -> Math.ceil(x);
                    case "sqrt" -> Math.sqrt(x);
                    case "exp" -> Math.exp(x);
                    case "log" -> Math.log(x);
                    case "pow" -> Math.pow(x, a.checkdouble(2));
                    case "max" -> Math.max(x, a.checkdouble(2));
                    default -> Math.min(x, a.checkdouble(2));
                });
            }));
        }

        return math;
    }

    private static void validate(Prototype p) {
        if (p.p.length > 0) {
            throw new IllegalArgumentException("Lua brush expressions cannot define nested functions");
        }
        for (int i = 0; i < p.code.length; i++) {
            int word = p.code[i];
            switch (Lua.GET_OPCODE(word)) {
                case Lua.OP_GETTABLE -> {
                    // Disallow indexing values such as strings whose VM-wide metatables belong to the editor.
                    int prev = i > 0 ? p.code[i - 1] : 0;
                    int name = Lua.GETARG_C(prev);
                    if (Lua.GET_OPCODE(prev) != Lua.OP_GETTABUP || Lua.GETARG_A(prev) != Lua.GETARG_B(word)
                            || !Lua.ISK(name)
                            || !Set.of("math", "blocks", "variables").contains(p.k[Lua.INDEXK(name)].tojstring())) {
                        throw new IllegalArgumentException("Only read fields of math, blocks or variables directly");
                    }
                }

                case Lua.OP_GETUPVAL, Lua.OP_SETTABUP, Lua.OP_SETUPVAL, Lua.OP_SETTABLE, Lua.OP_NEWTABLE,
                        Lua.OP_SELF, Lua.OP_CONCAT, Lua.OP_SETLIST, Lua.OP_CLOSURE ->
                    throw new IllegalArgumentException(
                            "Use local variables and block expressions without tables or string concatenation");
            }
        }
    }

    static final class Meter {
        private int remaining = 1_500_000;
        private long nanos = 100_000_000L;
        private long start;

        void begin() {
            start = System.nanoTime();
        }

        void finish() {
            nanos -= System.nanoTime() - start;
            if (nanos <= 0) {
                throw new LuaError("Lua execution time budget exceeded (100 ms)");
            }
        }

        void step() {
            if (--remaining <= 0) {
                throw new LuaError("Lua instruction budget exceeded (1500000 instructions)");
            }
            if ((remaining & 255) == 0 && System.nanoTime() - start >= nanos) {
                throw new LuaError("Lua execution time budget exceeded (100 ms)");
            }
        }
    }

    private static final class Budget extends DebugLib {
        private final Meter meter;

        Budget(Meter meter) {
            this.meter = meter;
        }

        @Override
        public void onCall(LuaFunction f) {
        }

        @Override
        public void onCall(LuaClosure f, Varargs a, LuaValue[] stack) {
        }

        @Override
        public void onReturn() {
        }

        @Override
        public String traceback(int level) {
            return "script";
        }

        @Override
        public void onInstruction(int pc, Varargs v, int top) {
            meter.step();
        }
    }
}
