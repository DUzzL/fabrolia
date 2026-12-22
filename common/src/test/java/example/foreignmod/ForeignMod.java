package example.foreignmod;

import java.util.function.Supplier;

/** Code of another mod for a stack trace: its package is neither vanilla's nor Fabrolia's. */
public final class ForeignMod {

    private ForeignMod() {}

    public static <T> T call(Supplier<T> body) {
        return body.get();
    }

    public static IllegalArgumentException exception(String message) {
        return new IllegalArgumentException(message);
    }
}
