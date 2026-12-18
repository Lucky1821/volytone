package dev.volytone;

import java.util.regex.Pattern;

/** censor-coordinates: takes the coordinates out of a message. */
public final class Censor {
    private Censor() {
    }

    /** Two or three whole numbers in a row (x z, x y z, also with commas), not part of a word or a decimal number. */
    private static final Pattern COORDS = Pattern.compile("(?<![\\w.])(?<!\\d\\.)-?\\d+(?:,? +-?\\d+){1,2}(?!\\w|\\.\\d)");

    public static String coordinates(String text) {
        return COORDS.matcher(text).replaceAll("<censored>");
    }
}
