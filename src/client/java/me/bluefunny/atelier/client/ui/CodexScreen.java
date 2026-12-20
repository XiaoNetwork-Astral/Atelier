package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.CodexSocket;

/** Managed connection settings and model-usage hints shared by both selectors. */
final class CodexScreen {
    private CodexScreen() {
    }
    static CompletableFuture<String> connect(AtelierSession session, String thread, Path path) throws IOException {
        return session.connectCodex(CodexSocket.LOCAL, thread, path);
    }
}
