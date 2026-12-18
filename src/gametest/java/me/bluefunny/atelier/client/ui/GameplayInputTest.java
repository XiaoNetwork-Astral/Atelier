package me.bluefunny.atelier.client.ui;

import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;

import org.lwjgl.glfw.GLFWNativeWin32;

import net.minecraft.client.Minecraft;

public final class GameplayInputTest {
    private GameplayInputTest() {
    }

    /** Exercise the actual HWND of the isolated client while a screen is open. */
    public static void check(Minecraft client) {
        if (!Platform.isWindows())
            return;
        var ime = Native.load("imm32", GameplayInput.InputMethod.class);
        var handle = new Pointer(GLFWNativeWin32.glfwGetWin32Window(client.getWindow().getWindow()));
        var initial = ime.ImmAssociateContext(handle, null);
        if (initial == null)
            throw new AssertionError("No Windows input context while editing");
        ime.ImmAssociateContext(handle, initial);
        var input = new GameplayInput(ime);
        try {
            input.capture(client);
            input.capture(client);
            if (ime.ImmAssociateContext(handle, null) != null)
                throw new AssertionError("Movement still has an input context");
            input.restore();
            input.restore();
            if (!initial.equals(ime.ImmAssociateContext(handle, null)))
                throw new AssertionError("Input context changed after capture");
        } finally {
            ime.ImmAssociateContext(handle, initial);
        }
    }
}
