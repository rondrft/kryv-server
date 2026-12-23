package kryv.server.web;

import java.util.regex.Pattern;
import kryv.server.security.Secrets;

/** Checks of what the clients send. */
public final class Input {
    private static final int NAME_LENGTH = 64;
    private static final Pattern STATE = Pattern.compile("[A-Za-z0-9_-]{16,128}");

    private Input() {}

    public static void require(boolean condition) {
        if (!condition) {
            throw ApiException.invalid();
        }
    }

    /** Base64url of exactly this many bytes. */
    public static byte[] bytes(String text, int size) {
        byte[] bytes = bytes(text, size, size);
        return bytes;
    }

    public static byte[] bytes(String text, int least, int most) {
        // Before decoding, so that a huge text costs nothing.
        require(text != null && text.length() <= (most * 4L + 2) / 3);
        byte[] bytes = Secrets.decode(text).orElseThrow(ApiException::invalid);
        require(bytes.length >= least && bytes.length <= most);
        return bytes;
    }

    /** A name to show to people: one line, with nothing invisible. */
    public static String name(String text) {
        require(text != null);
        String name = text.strip();
        require(!name.isEmpty() && name.length() <= NAME_LENGTH);
        require(name.codePoints().noneMatch(Input::isDeceptive));
        require(name.codePoints().anyMatch(Input::isVisible));
        return name;
    }

    private static boolean isVisible(int c) {
        // These are letters or symbols for Unicode, and look like a space.
        boolean isBlank = c == 0x115F || c == 0x1160 || c == 0x2800 || c == 0x3164 || c == 0xFFA0;
        return !isBlank && !Character.isSpaceChar(c);
    }

    private static boolean isDeceptive(int c) {
        return switch (Character.getType(c)) {
            case Character.CONTROL,
                    Character.FORMAT,
                    Character.SURROGATE,
                    Character.PRIVATE_USE,
                    Character.UNASSIGNED,
                    Character.LINE_SEPARATOR,
                    Character.PARAGRAPH_SEPARATOR -> true;
            default -> false;
        };
    }

    /** The random text that a client uses to recognize its own sign-in. */
    public static String state(String text) {
        require(text != null && STATE.matcher(text).matches());
        return text;
    }
}
