package me.bluefunny.atelier.client.ui;

import com.moulberry.axiom.ContextMenuManager;
import com.moulberry.axiom.editor.EditorUI;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;

import org.lwjgl.glfw.GLFWNativeWin32;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.Minecraft;

/** Keep movement keys out of the Windows composition queue while playing. */
public final class GameplayInput {
    interface InputMethod extends StdCallLibrary {
        Pointer ImmAssociateContext(Pointer window, Pointer context);
    }

    private final InputMethod ime;
    private Pointer window;
    private Pointer previous;

    GameplayInput(InputMethod ime) {
        this.ime = ime;
    }

    public static void register() {
        if (!Platform.isWindows())
            return;
        try {
            var input = new GameplayInput(Native.load("imm32", InputMethod.class));
            ClientTickEvents.START_CLIENT_TICK.register(input::update);
            ScreenEvents.BEFORE_INIT.register((client, screen, w, h) -> input.restore());
            ClientLifecycleEvents.CLIENT_STOPPING.register(client -> input.restore());
        } catch (LinkageError | RuntimeException e) {
            LoggerFactory.getLogger("Atelier").warn("Cannot manage Windows input context", e);
        }
    }

    private void update(Minecraft client) {
        if (client.player == null || client.screen != null || !client.mouseHandler.isMouseGrabbed()
                || EditorUI.isActive() || ContextMenuManager.getInstance().isActive()) {
            restore();
        } else
            capture(client);
    }

    void capture(Minecraft client) {
        if (window == null) {
            long handle = GLFWNativeWin32.glfwGetWin32Window(client.getWindow().getWindow());
            if (handle != 0) {
                window = new Pointer(handle);
                previous = ime.ImmAssociateContext(window, null);
            }
        }
    }

    void restore() {
        if (previous != null)
            ime.ImmAssociateContext(window, previous);
        previous = null;
        window = null;
    }
}
