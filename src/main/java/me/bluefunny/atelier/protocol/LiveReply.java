package me.bluefunny.atelier.protocol;

/** Transient display only. Never release reasoning text or unfinished tool arguments into chat. */
public final class LiveReply {
    private final StringBuilder text = new StringBuilder();
    private volatile String visible = "";
    private volatile int thinking;

    public void thinking(int characters) {
        thinking += characters;
    }

    public void append(String delta) {
        if (!delta.isEmpty()) {
            text.append(delta);
            if (text.length() > 512) {
                text.delete(0, text.length() - 512);
            }

            visible = text.toString();
        }
    }

    public int thinking() {
        return thinking;
    }

    public String text() {
        return visible;
    }
}
