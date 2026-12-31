package me.bluefunny.atelier.protocol;

/** A shared catalog key, never a local filename. */
public final class BlueprintPath {
    static final int MAX_LENGTH = 160;

    private BlueprintPath() {
    }

    public static String check(String value, boolean directory) {
        if (value == null || value.length() > MAX_LENGTH || !directory && value.isEmpty()) {
            throw invalid(directory);
        }
        if (value.isEmpty()) {
            return value;
        }

        int start = 0;
        for (int i = 0; i < value.length();) {
            int cp = value.codePointAt(i);
            if (cp == '/') {
                checkSegment(value, start, i, directory);
                start = i + 1;
            } else if (forbidden(cp)) {
                throw invalid(directory);
            }
            i += Character.charCount(cp);
        }
        checkSegment(value, start, value.length(), directory);
        return value;
    }

    private static void checkSegment(String value, int start, int end, boolean directory) {
        int length = end - start;
        if (length == 0 || value.charAt(start) == ' ' || value.charAt(end - 1) == ' '
                || length <= 2 && dot(value.charAt(start)) && dot(value.charAt(end - 1))) {
            throw invalid(directory);
        }
    }

    private static boolean dot(char c) {
        return c == '.' || c == '\u2024' || c == '\u3002' || c == '\uFE52' || c == '\uFF0E' || c == '\uFF61';
    }

    private static boolean forbidden(int cp) {
        if (Character.isISOControl(cp) || cp != ' ' && Character.isSpaceChar(cp)) {
            return true;
        }
        int type = Character.getType(cp);
        if (type == Character.FORMAT || type == Character.SURROGATE) {
            return true;
        }
        // Include invisible marks and fillers that are not classified as format characters.
        if (cp == 0x034F || cp >= 0x115F && cp <= 0x1160 || cp >= 0x17B4 && cp <= 0x17B5
                || cp >= 0x180B && cp <= 0x180F || cp == 0x3164 || cp == 0xFFA0
                || cp >= 0xFE00 && cp <= 0xFE0F || cp >= 0xE0000 && cp <= 0xE0FFF) {
            return true;
        }
        return switch (cp) {
            case '\\', ':', 0x2044, 0x2215, 0x2216, 0x29F5, 0x29F8, 0xFF0F, 0xFF3C -> true;
            default -> false;
        };
    }

    private static IllegalArgumentException invalid(boolean directory) {
        return new IllegalArgumentException("Invalid " + (directory ? "directory" : "shared")
                + " path. Use names separated by /, at most " + MAX_LENGTH + " UTF-16 units.");
    }
}
