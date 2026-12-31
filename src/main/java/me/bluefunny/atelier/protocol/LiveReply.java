package me.bluefunny.atelier.protocol;

/** Transient display only. Never release reasoning text or unfinished tool arguments into chat. */
public final class LiveReply {
    private static final int TAIL = 512;
    private final StringBuilder text = new StringBuilder();
    private volatile String visible = "";
    private volatile int thinking;

    public void thinking(int characters) {
        thinking += characters;
    }

    public void append(String delta) {
        if (!delta.isEmpty()) {
            int start = Math.max(0, delta.length() - TAIL);
            int discard = Math.max(0, text.length() + (delta.length() - start) - TAIL);
            text.delete(0, discard);
            text.append(delta, start, delta.length());
            if (Character.isLowSurrogate(text.charAt(0))) {
                text.deleteCharAt(0);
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
