package dk.itu.datasys;

import java.util.Locale;

public enum JoinMode {
    OPTIMIZED, SYNTAX;

    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static JoinMode parse(String text) {
        for (JoinMode mode : values()) {
            if (mode.label().equals(text)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("unknown join mode: " + text + "; expected optimized or syntax");
    }
}
