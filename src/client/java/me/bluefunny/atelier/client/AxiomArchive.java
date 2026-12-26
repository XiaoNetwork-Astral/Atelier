package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import com.moulberry.axiom.Axiom;
import com.moulberry.axiom.blueprint.BlueprintHeader;
import com.moulberry.axiom.blueprint.BlueprintIo;
import com.moulberry.axiom.downgrade.DowngradeVersion;
import com.moulberry.axiom.downgrade.DowngradeVersionList;
import com.moulberry.axiom.editor.schematic.SchematicLoader;
import com.moulberry.axiom.editor.windows.save_world.SaveSchematicAction;
import com.moulberry.axiom.utils.Authorization;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.util.FastColor;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.protocol.Values;

/** Axiom owns the location, on-disk format and version conversion. No editor clipboard is installed. */
record AxiomArchive(Path file, String name, String format, DowngradeVersion target) {

    private static final Pattern INVALID = Pattern
            .compile("[\\\\/:*?\"<>|\\p{Cntrl}]|(?i)^(?:CON|PRN|AUX|NUL|(?:COM|LPT)[0-9¹²³])(?:\\.|$)");

    static AxiomArchive resolve(Path game, JsonObject args, boolean exporting) {
        var format = Values.text(args, "format", "bp").toLowerCase(Locale.ROOT);
        var name = Values.required(args, "name");
        if (name.isBlank() || name.endsWith(".") || name.endsWith(" ") || INVALID.matcher(name).find()) {
            throw new IllegalArgumentException("Specify a valid file name without folders or device names");
        }

        Path directory = switch (format) {
            case "bp" -> Axiom.getInstance().getBlueprintDirectory();
            case "schem", "schematic", "litematic" -> SchematicLoader.getDefaultSchematicDir();
            case "nbt" -> AtelierPaths.directory(game).resolve("structures");
            default -> throw new IllegalArgumentException(
                    "Use bp or schem. Legacy schematic export requires an Axiom commercial license. Litematic and vanilla NBT are import-only.");
        };

        if (directory == null) {
            throw new IllegalStateException("Axiom has not initialized its structure directory yet");
        }
        if (exporting && (format.equals("litematic") || format.equals("nbt"))) {
            throw new IllegalArgumentException("Export a blueprint (.bp) or schematic (.schem or .schematic)");
        }
        if (name.toLowerCase(Locale.ROOT).endsWith("." + format)) {
            name = name.substring(0, name.length() - format.length() - 1);
        }

        if (name.isBlank() || name.endsWith(".") || name.endsWith(" ")) {
            throw new IllegalArgumentException("Missing file name before the suffix");
        }
        Path file = directory.resolve(name + "." + format);
        if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(file)
                || format.equals("nbt") && Files.isSymbolicLink(directory.getParent())) {
            throw new IllegalArgumentException("Use a regular structure file");
        }

        DowngradeVersion target = null;
        if (exporting && !format.equals("bp")) {
            var versions = DowngradeVersionList.getVersions();
            String selected = Values.text(args, "version", format.equals("schematic") ? "1.12" : "");
            int data = Structures.currentVersion();
            target = versions.stream()
                    .filter(v -> selected.isBlank()
                            ? v.getMinDataVersion() <= data && v.getMaxDataVersion() >= data
                            : v.getVersionString().equals(selected)
                                    || v.name().substring(1).replace('_', '.').equals(selected))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Use one of Axiom's schematic versions: " +
                            versions.stream().map(DowngradeVersion::getVersionString).toList()));
            if (target.getMaxDataVersion() < data && !Authorization.hasCommercialLicense()) {
                throw new IllegalStateException("Axiom requires a commercial license to export older versions");
            }
            if (target.getMinDataVersion() > data
                    || (target.getMaxDataVersion() < 1631) != format.equals("schematic")) {
                throw new IllegalArgumentException(
                        "Choose the matching format: schematic through 1.12, schem for newer versions up to this game version");
            }
        } else if (args.has("version")) {
            throw new IllegalArgumentException("Specify version only when exporting a schematic");
        }

        return new AxiomArchive(file, name, format, target);
    }

    void save(StructureClipboard data) {
        var author = Minecraft.getInstance().getUser().getName();
        try {
            Files.createDirectories(file.getParent());
            var tmp = Files.createTempFile(file.getParent(), ".atelier-", ".tmp");
            try {
                if (format.equals("bp")) {
                    var header = new BlueprintHeader(name, author, List.of(), 45, 35, false, data.region().count(),
                            data.containsAir());
                    try (var image = thumbnail(data); var out = Files.newOutputStream(tmp)) {
                        BlueprintIo.write(out, header, image, data.region(), data.entities(), List.of());
                    }
                } else {
                    if (!new SaveSchematicAction(tmp, data.region(), data.entities(), target, name, author,
                            new CompoundTag()).run()) {
                        throw new IllegalArgumentException(
                                "Axiom found incompatible blocks. Choose a compatible version or resolve conversion in the editor.");
                    }
                }

                if (Files.size(tmp) == 0) {
                    throw new IOException("Axiom returned no structure");
                }
                Files.move(tmp, file);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not save this structure without overwriting an existing file", e);
        }
    }

    StructureClipboard read() {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("No such file in the configured structure directory");
        }
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            if (format.equals("bp")) {
                try (var bp = BlueprintIo.readBlueprint(in)) {
                    return new StructureClipboard(bp.blockRegion(), bp.blockEntities());
                }
            }

            var nbt = NbtIo.readCompressed(in,
                    NbtAccounter.create(Math.min(Runtime.getRuntime().maxMemory() / 8, 256L << 20)));
            var loaded = switch (format) {
                case "schematic" -> SchematicLoader.loadLegacy(nbt);
                case "litematic" -> SchematicLoader.loadLitematic(nbt);
                default -> SchematicLoader.loadSponge(nbt);
            };
            return new StructureClipboard(loaded.blockRegion(), loaded.blockEntities());
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid or unsupported structure", e);
        }
    }

    private static NativeImage thumbnail(StructureClipboard data) {
        var region = data.region();
        var low = region.min();
        var high = region.max();
        int width = high.getX() - low.getX() + 1;
        int depth = high.getZ() - low.getZ() + 1;
        int edge = Math.max(width, depth);
        int size = 256;
        var image = new NativeImage(size, size, true);
        int[] top = new int[size * size];
        Arrays.fill(top, Integer.MIN_VALUE);
        region.forEachEntry((x, y, z, state) -> {
            if (state.isAir()) {
                return;
            }

            int u = (int) ((x - low.getX() + (edge - width) * 0.5) * size / edge);
            int v = (int) ((z - low.getZ() + (edge - depth) * 0.5) * size / edge);
            int color = state.getMapColor(region, new BlockPos(x, y, z)).col;
            int scale = (size + edge - 1) / edge;
            for (int px = u; px < Math.min(size, u + scale); px++) {
                for (int pz = v; pz < Math.min(size, v + scale); pz++) {
                    int i = px + pz * size;
                    if (y > top[i]) {
                        top[i] = y;
                        image.setPixelRGBA(px, pz, FastColor.ABGR32.fromArgb32(
                                0xff000000 | (color == 0 ? 0x9ab6bf : color)));
                    }
                }
            }
        });

        return image;
    }
}
