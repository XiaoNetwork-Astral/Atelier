package dev.axiomatelier.client.ui;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

import org.slf4j.LoggerFactory;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import dev.axiomatelier.client.AtelierSession;
import dev.axiomatelier.protocol.ChatApi;

public final class ApiScreen extends Screen {
    private final Screen parent;
    private final AtelierSession session;
    private final Path confirmations;
    private EditBox endpointField;
    private EditBox modelField;
    private SecretEditBox keyField;
    private Button visionButton;
    private URI address;
    private String httpDestination;
    private boolean vision;
    private Component notice = Component.empty();
    private int left;
    private int top;
    private int panelTop;
    private int scroll;
    private int panelWidth;
    private int panelHeight;

    public ApiScreen(Screen parent, AtelierSession session) {
        this(parent, session, session.descriptor().resolveSibling("http-consents.txt"));
    }

    ApiScreen(Screen parent, AtelierSession session, Path confirmations) {
        super(Component.translatable("atelier.api.title"));
        this.parent = parent;
        this.session = session;
        this.confirmations = confirmations;
    }

    @Override
    protected void init() {
        String endpoint = endpointField == null ? "" : endpointField.getValue();
        String model = modelField == null ? "" : modelField.getValue();
        String key = keyField == null ? "" : keyField.getValue();

        panelWidth = Math.min(560, Math.max(1, width - 16));
        panelHeight = Math.min(226, Math.max(1, height - 12));
        left = (width - panelWidth) / 2;
        panelTop = (height - panelHeight) / 2;
        scroll = Math.max(0, Math.min(scroll, Math.max(0, 226 - panelHeight)));
        top = panelTop - scroll;
        int fieldX = left + 10;
        int fieldWidth = Math.max(1, panelWidth - 20);

        endpointField = new EditBox(font, fieldX, top + 33, fieldWidth, 20,
                Component.translatable("atelier.api.endpoint"));
        endpointField.setMaxLength(2048);
        endpointField.setResponder(this::updateAddress);
        endpointField.setValue(endpoint);
        endpointField.setHint(Component.translatable("atelier.api.endpoint_hint"));
        addRenderableWidget(endpointField);
        setVisible(endpointField);

        modelField = new EditBox(font, fieldX, top + 83, fieldWidth, 20,
                Component.translatable("atelier.api.model"));
        modelField.setMaxLength(256);
        modelField.setValue(model);
        modelField.setHint(Component.translatable("atelier.api.model_hint"));
        addRenderableWidget(modelField);
        setVisible(modelField);

        keyField = new SecretEditBox(font, fieldX, top + 121, fieldWidth, 20,
                Component.translatable("atelier.api.key"));
        keyField.setMaxLength(4096);
        keyField.setValue(key);
        keyField.setHint(Component.translatable("atelier.api.key_hint"));
        keyField.setFormatter((text, index) -> FormattedCharSequence.forward("•".repeat(text.length()), Style.EMPTY));
        addRenderableWidget(keyField);
        setVisible(keyField);

        visionButton = Button.builder(visionText(), button -> {
            vision = !vision;
            button.setMessage(visionText());
        }).bounds(fieldX, top + 148, fieldWidth, 20).build();
        addRenderableWidget(visionButton);
        setVisible(visionButton);

        int buttonGap = 8;
        int buttonWidth = Math.min(220, Math.max(1, (fieldWidth - buttonGap) / 2));
        int buttonX = left + (panelWidth - buttonWidth * 2 - buttonGap) / 2;
        int buttonY = top + 198;
        Button connect = addRenderableWidget(
                Button.builder(Component.translatable("atelier.api.connect"), button -> connect())
                        .bounds(buttonX, buttonY, buttonWidth, 20).build());
        setVisible(connect);
        Button back = addRenderableWidget(Button.builder(Component.translatable("gui.back"), button -> onClose())
                .bounds(buttonX + buttonWidth + buttonGap, buttonY, buttonWidth, 20).build());
        setVisible(back);
        if (endpointField.visible) {
            setInitialFocus(endpointField);
        }
    }

    private void setVisible(net.minecraft.client.gui.components.AbstractWidget widget) {
        widget.visible = widget.getY() >= panelTop && widget.getY() + widget.getHeight() <= panelTop + panelHeight;
        widget.active = widget.visible;
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        int next = Math.max(0, Math.min(Math.max(0, 226 - panelHeight),
                scroll - (int) Math.signum(vertical) * 10));
        if (scroll != next) {
            scroll = next;
            rebuildWidgets();
        }
        return true;
    }

    private Component visionText() {
        return Component.translatable(vision ? "atelier.api.vision_on" : "atelier.api.vision_off");
    }

    private void updateAddress(String value) {
        try {
            address = URI.create(value.strip());
        } catch (IllegalArgumentException invalid) {
            address = null;
        }
        httpDestination = ChatApi.remoteHttpDestination(address);
    }

    Component httpWarning() {
        return httpDestination == null ? Component.empty() : Component.translatable("atelier.api.http_warning");
    }

    private void connect() {
        URI selectedAddress = address;
        String selectedModel = modelField.getValue().strip();
        try {
            ChatApi.validate(selectedAddress, selectedModel);
        } catch (IllegalArgumentException invalid) {
            notice = Component.translatable("atelier.api.connect_failed");
            return;
        }
        notice = Component.empty();
        if (httpDestination != null) {
            String id = UUID.nameUUIDFromBytes(httpDestination.getBytes(StandardCharsets.UTF_8)).toString();
            if (!remembered(id)) {
                // Switching screens clears the masked field in removed().
                String key = keyField.getValue();
                minecraft.setScreen(new ConfirmScreen(approved -> {
                    minecraft.setScreen(this);
                    keyField.setValue(key);
                    if (approved) {
                        remember(id);
                        submit(selectedAddress, selectedModel);
                    }
                }, Component.translatable("atelier.api.http_title"),
                        Component.translatable("atelier.api.http_confirm", httpDestination),
                        Component.translatable("atelier.api.http_accept"), Component.translatable("gui.cancel")));
                return;
            }
        }
        submit(selectedAddress, selectedModel);
    }

    private boolean remembered(String id) {
        try {
            return Files.isRegularFile(confirmations) && Files.readAllLines(confirmations).contains(id);
        } catch (IOException failure) {
            return false;
        }
    }

    private void remember(String id) {
        try {
            Files.createDirectories(confirmations.getParent());
            Files.writeString(confirmations, id + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException failure) {
            LoggerFactory.getLogger("Axiom Atelier").warn("Could not save the HTTP confirmation");
        }
    }

    private void submit(URI selectedAddress, String selectedModel) {
        ChatApi api = null;
        String key = keyField.getValue();
        keyField.setValue("");
        try {
            api = new ChatApi(selectedAddress, selectedModel, key, vision);
            session.connectApi(api);
            minecraft.setScreen(parent);
        } catch (RuntimeException failure) {
            if (api != null) {
                api.close();
            }
            notice = Component.translatable("atelier.api.connect_failed");
        }
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        graphics.fill(left, panelTop, left + panelWidth, panelTop + panelHeight, 0xee101d27);
        graphics.fill(left, panelTop, left + 2, panelTop + panelHeight, 0xff83cbe2);
        super.render(graphics, mouseX, mouseY, delta);
        graphics.enableScissor(left, panelTop, left + panelWidth, panelTop + panelHeight);
        graphics.drawString(font, title, left + 10, top + 6, 0xffeef8fb, false);
        graphics.drawString(font, Component.translatable("atelier.api.endpoint"), left + 10, top + 21,
                0xffb9d2da, false);
        graphics.drawString(font, trim(httpWarning(), panelWidth - 20), left + 10, top + 59, 0xffffbf71, false);
        graphics.drawString(font, Component.translatable("atelier.api.model"), left + 10, top + 71,
                0xffb9d2da, false);
        graphics.drawString(font, Component.translatable("atelier.api.key"), left + 10, top + 109,
                0xffb9d2da, false);
        if (!notice.getString().isEmpty()) {
            graphics.drawString(font, trim(notice, panelWidth - 20), left + 10, top + 174, 0xffff9f8f, false);
        }
        graphics.disableScissor();
    }

    private Component trim(Component text, int availableWidth) {
        String visible = font.plainSubstrByWidth(text.getString(), Math.max(0, availableWidth));
        return Component.literal(visible);
    }

    @Override
    public void onClose() {
        if (keyField != null) {
            keyField.setValue("");
        }
        minecraft.setScreen(parent);
    }

    @Override
    public void removed() {
        if (keyField != null) {
            keyField.setValue("");
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private static final class SecretEditBox extends EditBox {
        private SecretEditBox(
                Font font,
                int x,
                int y,
                int width,
                int height,
                Component message) {
            super(font, x, y, width, height, message);
        }

        @Override
        protected MutableComponent createNarrationMessage() {
            return Component.translatable("atelier.api.key");
        }

        @Override
        public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
            if (isFocused() && isActive() && (Screen.isCopy(keyCode) || Screen.isCut(keyCode))) {
                return true;
            }
            return super.keyPressed(keyCode, scanCode, modifiers);
        }
    }
}
