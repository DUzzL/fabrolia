package example.foreignmod;

import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.function.Supplier;

/** Code of another mod: its package is neither vanilla's nor Fabrolia's. */
public final class ForeignMod {

    private ForeignMod() {}

    public static <T> T call(Supplier<T> body) {
        return body.get();
    }

    public static IllegalArgumentException exception(String message) {
        return new IllegalArgumentException(message);
    }

    public record Task(Runnable body) implements Runnable {
        @Override
        public void run() {
            body.run();
        }
    }

    public record Packet(Type<Packet> type) implements CustomPacketPayload {
        public Packet(String id) {
            this(new Type<>(Identifier.parse(id)));
        }
    }
}
