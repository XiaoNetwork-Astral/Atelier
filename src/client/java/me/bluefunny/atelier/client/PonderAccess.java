package me.bluefunny.atelier.client;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.PoseStack;

import org.joml.Matrix4f;

import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleResources;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** Named bridge to the Create-Fly Ponder APIs; all scene code comes from the installed registry. */
final class PonderAccess {
    private static final String ROOT = "com.zurrtum.create.client.ponder.";
    private static final String FOUNDATION = "foundation.";
    private static final String ELEMENT = FOUNDATION + "element.";
    private static final String INSTRUCTION = FOUNDATION + "instruction.";
    private static final String REGISTRATION = "api.registration.";

    record Order(Identifier id, boolean before) {
    }

    private final Class<?> sectionType = type("api.element.WorldSectionElement");
    private final Class<?> sectionImpl = type(ELEMENT + "WorldSectionElementImpl");
    private final Class<?> textType = type(ELEMENT + "TextWindowElement");
    private final Class<?> inputType = type(ELEMENT + "InputWindowElement");
    private final Class<?> highlightType = type(INSTRUCTION + "HighlightValueBoxInstruction");
    private final Class<?> fadeOutType = type(INSTRUCTION + "FadeOutOfSceneInstruction");
    private final Class<?> gameIconType = type("enums.PonderGuiTextures");
    private final Class<?> textInstruction = type(INSTRUCTION + "TextInstruction");
    private final Class<?> inputInstruction = type(INSTRUCTION + "ShowInputInstruction");
    private final Class<?> sceneType = type(FOUNDATION + "PonderScene");
    private final Class<?> registryType = type(REGISTRATION + "SceneRegistryAccess");
    private final Class<?> boardType = type(REGISTRATION + "StoryBoardEntry");
    private final Class<?> orderType = type(REGISTRATION + "StoryBoardEntry$SceneOrderingEntry");
    private final Class<?> localizationType = type(FOUNDATION + "registration.PonderLocalization");
    private final Class<?> levelType = type("api.level.PonderLevel");
    private final Class<?> elementType = type("api.element.PonderElement");
    private final Class<?> timingType = type(INSTRUCTION + "TickingInstruction");

    private final Constructor<?> emptyLevel = levelType.getConstructor(BlockPos.class, Level.class,
            ParticleResources.class);
    private final Field particleEngine = field(Minecraft.class, "particleEngine");
    private final Field particleResources = field(ParticleEngine.class, "resourceManager");

    private final Method registered = registryType.getMethod("getRegisteredEntries");
    private final Method compile = registryType.getMethod("compile", Collection.class);
    private final Method compileScene = type(FOUNDATION + "registration.PonderSceneRegistry")
            .getMethod("compileScene", localizationType, boardType, levelType);
    private final Method ordering = boardType.getMethod("getOrderingEntries");
    private final Method orderId = orderType.getMethod("sceneId");
    private final Method orderKind = orderType.getMethod("type");
    private final Method schematic = boardType.getMethod("getSchematicLocation");
    private final Method sceneTitle = sceneType.getMethod("getTitle");
    private final Method sceneId = sceneType.getMethod("getId");
    private final Method sceneLevel = sceneType.getMethod("getLevel");
    private final Method blockMap = levelType.getMethod("getBlockMap");
    private final Method sceneElements = sceneType.getMethod("getElements");
    private final Method sceneTick = sceneType.getMethod("tick", Minecraft.class, boolean.class);
    private final Method sceneTime = sceneType.getMethod("getCurrentTime");
    private final Method sceneDuration = sceneType.getMethod("getTotalTime");
    private final Method keyframes = sceneType.getMethod("getKeyframeCount");
    private final Method keyframe = sceneType.getMethod("getKeyframeTime", int.class);
    private final Method sceneRelease = sceneType.getMethod("clear");
    private final Method visible = elementType.getMethod("isVisible");
    private final Method whileSkipping = elementType.getMethod("whileSkipping", sceneType);
    private final Method transform = sectionImpl.getMethod("transformMS", PoseStack.class, float.class);
    private final Method shared = type(REGISTRATION + "LangRegistryAccess").getMethod("getShared", Identifier.class);
    private final Field schedule = field(sceneType, "schedule");
    private final Field active = field(sceneType, "activeSchedule");
    private final Field selection = field(sectionImpl, "section");
    private final Field fadeElement = field(fadeOutType, "element");
    private final Field textElement = field(textInstruction, "element");
    private final Field inputElement = field(inputInstruction, "element");
    private final Field textGetter = field(textType, "textGetter");
    private final Field inputKey = field(inputType, "key");
    private final Field inputIcon = field(inputType, "icon");
    private final Field inputItem = field(inputType, "item");
    private final Field itemKey = field(inputItem.getType(), "key");
    private final Field stackField = field(itemKey.getType(), "stack");
    private final Field inputTarget = field(inputType, "sceneSpace");
    private final Field inputDirection = field(inputType, "direction");
    private final Field highlightTarget = field(highlightType, "vec");
    private final Field highlightExtents = field(highlightType, "expands");
    private final Field remaining = field(timingType, "remainingTicks");
    private final Field specificDefaults = localizationType.getField("specific");
    private final Field sharedDefaults = localizationType.getField("shared");

    private final Object registry;
    private final Object localization;
    private final List<Object> orderedCues = new ArrayList<>();
    private final Map<Object, Integer> highlightTime = new IdentityHashMap<>();
    private final Set<Object> observedHighlights = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Object> knownWindows = Collections.newSetFromMap(new IdentityHashMap<>());

    private PonderAccess(Class<?> index) throws ReflectiveOperationException {
        registry = index.getMethod("getSceneAccess").invoke(null);
        localization = index.getMethod("getLangAccess").invoke(null);
    }

    static PonderAccess open() throws ReflectiveOperationException {
        Class<?> index;
        try {
            index = type(FOUNDATION + "PonderIndex");
        } catch (ClassNotFoundException absent) {
            return null;
        }
        return new PonderAccess(index);
    }

    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(ROOT + name, false, PonderAccess.class.getClassLoader());
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        if (!field.trySetAccessible()) {
            throw new IllegalAccessException(name);
        }
        return field;
    }

    List<Object> entries(Identifier item) throws ReflectiveOperationException {
        List<Object> matches = new ArrayList<>();
        for (Object registeredEntry : (Collection<?>) registered.invoke(registry)) {
            var entry = (Map.Entry<?, ?>) registeredEntry;
            if (item.equals(entry.getKey())) {
                matches.add(entry.getValue());
            }
        }
        return matches;
    }

    boolean hasOrder(List<Object> boards) throws ReflectiveOperationException {
        for (Object board : boards) {
            if (!((List<?>) ordering.invoke(board)).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    List<Order> ordering(Object board) throws ReflectiveOperationException {
        List<Order> orders = new ArrayList<>();
        for (Object entry : (List<?>) ordering.invoke(board)) {
            orders.add(
                    new Order((Identifier) orderId.invoke(entry), "BEFORE".equals(enumName(orderKind.invoke(entry)))));
        }
        return orders;
    }

    Object metadata(Object board) throws ReflectiveOperationException {
        // An empty virtual level gives add-ons registry access without placing a schematic.
        Minecraft minecraft = Minecraft.getInstance();
        Object context = minecraft.level == null
                ? null
                : emptyLevel.newInstance(BlockPos.ZERO, minecraft.level,
                        particleResources.get(particleEngine.get(minecraft)));
        return compileScene.invoke(null, localization, board, context);
    }

    Object compile(Object board) throws ReflectiveOperationException {
        Identifier id = (Identifier) schematic.invoke(board);
        Identifier resource = Identifier.fromNamespaceAndPath(id.getNamespace(), "ponder/" + id.getPath() + ".nbt");
        if (Minecraft.getInstance().getResourceManager().getResource(resource).isEmpty()) {
            throw new PonderReader.Failure("The registered Ponder schematic is not installed on this client");
        }
        return ((List<?>) compile.invoke(registry, List.of(board))).getFirst();
    }

    Identifier id(Object scene) throws ReflectiveOperationException {
        return (Identifier) sceneId.invoke(scene);
    }

    String title(Object scene) throws ReflectiveOperationException {
        return translated(scene, (String) sceneTitle.invoke(scene));
    }

    Map<?, ?> blocks(Object scene) throws ReflectiveOperationException {
        // Read the simulation's own stored states, not a nominal schematic or a real level.
        return (Map<?, ?>) blockMap.invoke(sceneLevel.invoke(scene));
    }

    int time(Object scene) throws ReflectiveOperationException {
        return (int) sceneTime.invoke(scene);
    }

    int duration(Object scene) throws ReflectiveOperationException {
        return (int) sceneDuration.invoke(scene);
    }

    int[] intervals(Object scene) throws ReflectiveOperationException {
        int duration = duration(scene);
        int count = (int) keyframes.invoke(scene);
        int[] times = new int[count + 1];
        int size = 0;
        for (int i = 0; i < count; i++) {
            int time = (int) keyframe.invoke(scene, i);
            if (time > 0 && time < duration) {
                times[size++] = time;
            }
        }
        Arrays.sort(times, 0, size);
        int unique = 0;
        for (int i = 0; i < size; i++) {
            if (unique == 0 || times[i] != times[unique - 1]) {
                times[unique++] = times[i];
            }
        }
        // The native clock stops advancing at duration, but concurrent scripted actions can still finish.
        times[unique++] = Integer.MAX_VALUE;
        return unique == times.length ? times : Arrays.copyOf(times, unique);
    }

    void listen(Object scene) throws ReflectiveOperationException {
        for (Object cue : (List<?>) schedule.get(scene)) {
            if (textInstruction.isInstance(cue)) {
                Object window = textElement.get(cue);
                knownWindows.add(window);
                orderedCues.add(window);
            } else if (inputInstruction.isInstance(cue)) {
                Object window = inputElement.get(cue);
                knownWindows.add(window);
                orderedCues.add(window);
            } else if (highlightType.isInstance(cue)) {
                highlightTime.put(cue, remaining.getInt(cue));
                orderedCues.add(cue);
            }
        }
    }

    void tick(Object scene) throws ReflectiveOperationException {
        for (Object element : elements(scene)) {
            whileSkipping.invoke(element, scene);
        }
        Minecraft minecraft = Minecraft.getInstance();
        var camera = minecraft.getCameraEntity();
        try {
            sceneTick.invoke(scene, minecraft, false);
        } finally {
            if (minecraft.getCameraEntity() != camera) {
                minecraft.setCameraEntity(camera);
            }
        }
        observedHighlights.clear();
        for (var entry : highlightTime.entrySet()) {
            int now = remaining.getInt(entry.getKey());
            if (now != entry.getValue()) {
                observedHighlights.add(entry.getKey());
                entry.setValue(now);
            }
        }
    }

    boolean done(Object scene) throws ReflectiveOperationException {
        return ((List<?>) active.get(scene)).isEmpty();
    }

    void release(Object scene) throws ReflectiveOperationException {
        sceneRelease.invoke(scene);
    }

    private Set<?> elements(Object scene) throws ReflectiveOperationException {
        return (Set<?>) sceneElements.invoke(scene);
    }

    List<Object> sections(Object scene) throws ReflectiveOperationException {
        Set<Object> fadingOut = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object instruction : (List<?>) active.get(scene)) {
            if (fadeOutType.isInstance(instruction)) {
                Object element = fadeElement.get(instruction);
                if (element != null) {
                    fadingOut.add(element);
                }
            }
        }
        List<Object> sections = new ArrayList<>();
        for (Object element : elements(scene)) {
            if (sectionType.isInstance(element) && !fadingOut.contains(element) && (boolean) visible.invoke(element)) {
                if (!sectionImpl.isInstance(element)) {
                    throw new PonderReader.UnsupportedFrame(
                            "A visible Ponder section uses an unsupported implementation");
                }
                sections.add(element);
            }
        }
        return sections;
    }

    Iterable<?> positions(Object section) throws ReflectiveOperationException {
        return (Iterable<?>) selection.get(section);
    }

    Matrix4f transform(Object section) throws ReflectiveOperationException {
        PoseStack pose = new PoseStack();
        transform.invoke(section, pose, 1.0f);
        return pose.last().pose();
    }

    List<Object> overlays(Object scene) throws ReflectiveOperationException {
        Set<?> elements = elements(scene);
        List<Object> windows = new ArrayList<>();
        for (Object cue : orderedCues) {
            if (observedHighlights.contains(cue) || (elements.contains(cue) && (boolean) visible.invoke(cue))) {
                windows.add(cue);
            }
        }
        for (Object element : elements) {
            if (!knownWindows.contains(element) && (isText(element) || inputType.isInstance(element))
                    && (boolean) visible.invoke(element)) {
                windows.add(element);
            }
        }
        return windows;
    }

    boolean isText(Object element) {
        return textType.isInstance(element);
    }

    String text(Object scene, Object element) throws ReflectiveOperationException {
        return translated(scene, (String) ((Supplier<?>) textGetter.get(element)).get());
    }

    private String translated(Object scene, String value) throws ReflectiveOperationException {
        // Keep Ponder's current-language result. When an add-on has not shipped a translation,
        // use the registered source string instead of presenting the translation key as instruction text.
        Identifier id = id(scene);
        if (value == null) {
            return "";
        }
        String prefix = id.getNamespace() + ".ponder." + id.getPath() + ".";
        if (value.startsWith(prefix)) {
            Map<?, ?> defaults = (Map<?, ?>) ((Map<?, ?>) specificDefaults.get(localization)).get(id);
            if (defaults != null && defaults.get(value.substring(prefix.length())) instanceof String text) {
                return text;
            }
        }
        int sharedAt = value.indexOf(".ponder.shared.");
        if (sharedAt > 0) {
            Identifier key = Identifier.tryParse(value.substring(0, sharedAt) + ":" + value.substring(sharedAt + 15));
            if (key != null && ((Map<?, ?>) sharedDefaults.get(localization)).get(key) instanceof String text) {
                return text;
            }
        }
        return value;
    }

    JsonObject input(Object scene, Object element) throws ReflectiveOperationException {
        JsonObject cue = new JsonObject();
        if (highlightType.isInstance(element)) {
            cue.addProperty("action", valueBoxAction((Vec3) highlightExtents.get(element)));
            target(cue, (Vec3) highlightTarget.get(element));
            return cue;
        }
        Object icon = inputIcon.get(element);
        if (icon != null) {
            String kind = enumName(icon);
            String action = gameIconType.isInstance(icon) ? switch (kind) {
                case "ICON_LMB" -> "left_click";
                case "ICON_RMB" -> "right_click";
                case "ICON_SCROLL" -> "scroll";
                default -> "show_icon";
            } : "show_icon";
            cue.addProperty("action", action);
            if (action.equals("show_icon")) {
                cue.addProperty("icon", kind);
            }
        }
        Object key = inputKey.get(element);
        if (key != null) {
            cue.addProperty("modifier", translated(scene, (String) shared.invoke(localization, key)));
        }
        Object item = inputItem.get(element);
        if (item != null) {
            ItemStack stack = (ItemStack) stackField.get(itemKey.get(item));
            if (!stack.isEmpty()) {
                cue.addProperty("item", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                cue.addProperty("name", stack.getHoverName().getString());
            }
        }
        target(cue, (Vec3) inputTarget.get(element));
        cue.addProperty("direction", enumName(inputDirection.get(element)));
        return cue;
    }

    private static String valueBoxAction(Vec3 extents) {
        // The API uses the same instruction class for scroll controls and filter slots.
        if (flatBox(extents, 1 / 16.0, 1 / 4.0)
                || (extents.y == 1 / 16.0 && extents.x == 1 / 6.0f && extents.z == 1 / 6.0f)) {
            return "scroll";
        }
        if (flatBox(extents, 0, 11 / 128.0)
                || (extents.x == 0.1f && extents.y == 0.1f && extents.z == 0.1f)) {
            return "highlight_filter_slot";
        }
        return "highlight_value_box";
    }

    private static boolean flatBox(Vec3 size, double thin, double wide) {
        return (size.x == thin && size.y == wide && size.z == wide)
                || (size.y == thin && size.x == wide && size.z == wide)
                || (size.z == thin && size.x == wide && size.y == wide);
    }

    private static void target(JsonObject cue, Vec3 target) {
        if (Double.isFinite(target.x) && Double.isFinite(target.y) && Double.isFinite(target.z)) {
            JsonObject point = new JsonObject();
            point.addProperty("x", target.x);
            point.addProperty("y", target.y);
            point.addProperty("z", target.z);
            cue.add("target", point);
        }
    }

    private static String enumName(Object value) {
        return value instanceof Enum<?> enumeration ? enumeration.name() : "custom";
    }
}
