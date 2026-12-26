package me.bluefunny.atelier.client.axiom;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;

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

    static void run(Canvas c, JsonObject cfg, Set<BlockPos> cells) {
        String source = Values.required(cfg, "script");
        if (source.length() > 2048) {
            throw new IllegalArgumentException("Shorten the Lua brush to 2048 characters");
        }

        try {
            var program = LuaC.instance.compile(new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)),
                    "brush");
            validate(program);
            var environment = new Globals();
            var helpers = new Globals();
            LuaHelper.initializeGeneric(helpers, (x, y, z, state) -> c.put(new BlockPos(x, y, z), state));
            // Only import native pure material operations and the explicitly supplied output sink.
            for (String key : List.of("isSolid", "isBlockTagged", "getFluidBlockStateOrAir", "getSimplexNoise",
                    "getVoronoiEdgeNoise", "getBlockProperty", "getBlockRGB", "findClosestBlockToRGB",
                    "withBlockProperty", "setBlock", "blocks")) {
                environment.set(key, helpers.get(key));
            }

            environment.set("getBlock",
                    fn(a -> LuaValue.valueOf(LuaHelper.blockToInternalId(c.at(point(a)).getBlock()))));
            environment.set("getBlockState", fn(a -> LuaValue.valueOf(LuaHelper.stateToInternalId(c.at(point(a))))));
            environment.set("isSelected", fn(a -> LuaValue.valueOf(c.selected(point(a)))));
            environment.set("getHighestBlockYAt", fn(a -> {
                int x = a.checkint(1);
                int z = a.checkint(2);

                for (int y = c.area.max().getY(); y >= c.area.min().getY(); y--) {
                    c.cost(1);
                    if (!c.at(new BlockPos(x, y, z)).isAir()) {
                        return LuaValue.valueOf(y);
                    }
                }

                return LuaValue.NIL;
            }));
            var vars = new LuaTable();
            if (cfg.has("variables")) {
                cfg.getAsJsonObject("variables").entrySet().forEach(e -> vars.set(e.getKey(),
                        LuaValue.valueOf(Canvas.number(e.getValue(), e.getKey(), -1e9, 1e9))));
            }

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
            environment.set("variables", vars);
            environment.set("math", math(Canvas.random(cfg)));
            // Debug hooks are host-only. Expose no debug table to the script.
            environment.load(new Budget());
            environment.set("debug", LuaValue.NIL);
            var brush = new LuaClosure(program, environment);
            for (var p : cells) {
                LuaHelper.setPosition(environment, p.getX(), p.getY(), p.getZ());
                var result = brush.call();
                if (!result.isnil()) {
                    if (!result.isint()) {
                        throw new IllegalArgumentException("Return a block id such as blocks.stone or nil");
                    }

                    BlockState state = LuaHelper.internalIdToState(result.toint());
                    if (state == null) {
                        throw new IllegalArgumentException("Invalid brush result");
                    }
                    c.put(p, state);
                }
            }
        } catch (IOException | LuaError | StackOverflowError ex) {
            throw new IllegalArgumentException(
                    "Invalid or over-budget Lua brush. Use local numeric logic, blocks, getBlock or setBlock in the workspace.",
                    ex);
        }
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

    private static final class Budget extends DebugLib {
        int remaining = 1_500_000;
        final long end = System.nanoTime() + 100_000_000L;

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
            return "brush";
        }

        @Override
        public void onInstruction(int pc, Varargs v, int top) {
            if (--remaining <= 0 || (remaining & 255) == 0 && System.nanoTime() > end) {
                throw new LuaError("Brush instruction limit exceeded");
            }
        }
    }
}
