package me.bluefunny.atelier.server;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.axiom.AnnotationSpec;
import me.bluefunny.atelier.protocol.Values;

/** Check world assets across the existing integrated server shutdown and reopen. */
final class WorldAssetProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger(WorldAssetProbe.class);
    private static final String MARKER_NAME = "Reopened boundary";
    private static final String FINAL_TEXT = "Grenze – 東\nReview complete";

    private record Note(UUID id, long previousRevision, BlockPos position) {
    }

    private final UUID owner;
    private final Path save;
    private final WeakReference<ServerLevel> originalLevel;
    private final WeakReference<AnnotationLedger> originalLedger;
    private final BlockBox area;
    private final UUID marker;
    private final Note note;
    private final SavedBlueprintCheck blueprint;

    private WorldAssetProbe(ServerPlayer player, BlockBox area, UUID marker, AnnotationLedger ledger,
            Note note, SavedBlueprintCheck blueprint) {
        var level = player.serverLevel();
        owner = player.getUUID();
        save = level.getServer().getWorldPath(LevelResource.ROOT);
        originalLevel = new WeakReference<>(level);
        originalLedger = new WeakReference<>(ledger);
        this.area = area;
        this.marker = marker;
        this.note = note;
        this.blueprint = blueprint;
    }

    static WorldAssetProbe publish(ServerPlayer player) {
        var level = player.serverLevel();
        require(level == level.getServer().overworld(), "World assets must be saved in the overworld");
        var pos = player.blockPosition();
        // Keep the fixture in the returning player's chunk and away from the construction samples.
        var anchor = new BlockPos((pos.getX() & ~15) + 4, 224, (pos.getZ() & ~15) + 4);
        require(loaded(level, anchor), "The world asset fixture chunk is not loaded before saving");
        var area = BlockBox.of(anchor, anchor.offset(2, 1, 3));
        var marker = spawnMarker(level, area);

        // Seed the authoritative saved data without opening a conversation, selection or undo action.
        var ledger = AnnotationLedger.get(level);
        var owner = player.getUUID();
        var id = UUID.randomUUID();
        var first = ledger.create(owner, id,
                AnnotationSpec.parse(text("text", "Grenze – 西\nReview pending", anchor.above(4))));
        var destination = anchor.offset(1, 5, 1);
        var edit = text("edit", FINAL_TEXT, destination);
        var revised = ledger.replace(owner, id, first.revision(), first.spec().change(edit));
        require(revised.revision() == first.revision() + 1, "Shared annotation revision did not advance before save");
        return new WorldAssetProbe(player, area, marker, ledger, new Note(id, first.revision(), destination),
                SavedBlueprintCheck.publish(player));
    }

    boolean verifyWhenLoaded(ServerPlayer player) {
        var level = player.serverLevel();
        var server = level.getServer();
        require(owner.equals(player.getUUID()) && level == server.overworld(),
                "The world asset owner did not rejoin the overworld");
        require(level != originalLevel.get() && save.equals(server.getWorldPath(LevelResource.ROOT)),
                "World asset verification must use a new instance of the same save");
        if (!loaded(level, area.min())) {
            return false;
        }
        var entity = level.getEntity(marker);
        if (entity == null) {
            return false;
        }
        checkMarker(level, entity, marker, area);
        var ledger = AnnotationLedger.get(level);
        require(ledger != originalLedger.get(), "World reopen reused the original shared annotation ledger");
        checkNote(ledger.find(note.id()));
        var nether = server.getLevel(Level.NETHER);
        require(nether != null && AnnotationLedger.get(nether).find(note.id()) == null,
                "Reopened shared annotation leaked into another dimension");
        rejectPreviousRevision(ledger);
        blueprint.verify(player);
        LOGGER.info("Atelier world reopen verified: Marker, shared annotation and shared blueprint");
        return true;
    }

    private static UUID spawnMarker(ServerLevel level, BlockBox area) {
        var command = Values.box(area);
        command.addProperty("op", "create");
        command.addProperty("type", "minecraft:marker");
        var config = new JsonObject();
        config.addProperty("name", MARKER_NAME);
        command.add("config", config);
        var plan = MarkerArea.plan(level, command, area, List.of());
        var image = plan.after().values().iterator().next();
        var entity = image.detached(level);
        require(level.addFreshEntity(entity) && level.getEntity(image.id()) == entity,
                "Could not insert the vanilla Marker into the saved world");
        checkMarker(level, entity, image.id(), area);
        return image.id();
    }

    private static void checkMarker(ServerLevel level, Entity entity, UUID id, BlockBox area) {
        require(entity.getType() == EntityType.MARKER && id.equals(entity.getUUID())
                && entity.level() == level && Vec3.atCenterOf(area.min()).equals(entity.position()),
                "Wrong world Marker identity or position");
        var marker = MarkerArea.read(entity);
        require(marker != null && MARKER_NAME.equals(marker.name()) && area.equals(marker.box()),
                "Wrong world Marker name or range");
    }

    private void checkNote(AnnotationLedger.Item item) {
        require(item != null && note.id().equals(item.id()) && owner.equals(item.owner())
                && item.revision() == note.previousRevision() + 1,
                "Wrong reopened shared annotation identity or revision");
        var spec = item.spec();
        require("text".equals(spec.mode()) && spec.points().equals(List.of(note.position()))
                && FINAL_TEXT.equals(Values.text(spec.config(), "text", "")),
                "Wrong reopened shared annotation coordinates or text");
    }

    private void rejectPreviousRevision(AnnotationLedger ledger) {
        long revision = ledger.revision();
        var stale = AnnotationSpec.parse(text("text", "Stale text", note.position().west()));
        try {
            ledger.replace(owner, note.id(), note.previousRevision(), stale);
            throw new AssertionError("Reopened shared annotation accepted its previous revision");
        } catch (IllegalArgumentException rejected) {
            require(rejected.getMessage().contains("revision changed"),
                    "Reopened shared annotation rejected the stale revision for the wrong reason");
        }
        require(ledger.revision() == revision, "Rejected annotation update advanced the ledger revision");
        checkNote(ledger.find(note.id()));
    }

    private static JsonObject text(String mode, String text, BlockPos at) {
        var args = new JsonObject();
        args.addProperty("mode", mode);
        args.addProperty("text", text);
        var points = new JsonArray();
        points.add(Values.point(at));
        args.add("points", points);
        return args;
    }

    private static boolean loaded(ServerLevel level, BlockPos pos) {
        return level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
