package com.axalotl.fabrolia.common.regions;

import com.mojang.brigadier.StringReader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Conservative command scan determining whether a command can observe a player (read/write state
 * touched by player {@code doTick}), used by {@link PlayerTickOrder}. Unparseable commands,
 * non-{@link #PLAIN_ROOTS} roots, player-matching selectors, wildcard {@code *}, {@code execute on},
 * dynamic text components, and online player names/UUIDs observe. Bare {@code @a} plain-text
 * messages are exempt when {@link #MESSAGE_ALL_EXEMPT} is true.
 * Bare {@code @a} selects all online players (a set no doTick changes); only client packet order can differ.
 */
final class PlayerObservation {
    /** Roots whose player effects come only from selectors, names, and wildcards in arguments. */
    static final Set<String> PLAIN_ROOTS = Set.of(
            "setblock", "fill", "clone", "summon", "kill", "tp", "teleport", "data", "scoreboard", "execute",
            "tellraw", "title", "particle", "playsound", "stopsound", "effect", "give", "clear", "item", "loot",
            "damage", "ride", "tag", "say", "forceload", "random", "locate", "place", "fillbiome", "schedule",
            "bossbar", "spreadplayers", "attribute", "xp", "experience", "enchant", "advancement", "recipe",
            "gamemode", "spawnpoint", "msg", "tell", "w", "spectate", "rotate", "return");

    record Scan(boolean always, String[] names) {
        static final Scan OBSERVES = new Scan(true, new String[0]);
    }

    static final Set<String> MESSAGE_ROOTS = Set.of("tellraw", "title", "msg", "tell", "w");
    /** Text-component keys that resolve no world/player state when sent. */
    static final Set<String> PLAIN_TEXT_KEYS = Set.of("text", "type", "color", "bold", "italic", "underlined",
            "strikethrough", "obfuscated", "font", "insertion", "shadow_color", "extra", "translate", "fallback",
            "with", "keybind", "click_event", "hover_event", "action", "value", "url", "command", "page", "id",
            "uuid", "name", "count", "components", "dialog", "payload", "path");
    static final boolean MESSAGE_ALL_EXEMPT =
            Boolean.parseBoolean(System.getProperty("fabrolia.d12.messageAllExempt", "true"));

    private static final ConcurrentHashMap<String, Scan> CACHE = new ConcurrentHashMap<>();
    private static final int CACHE_MAX = 4096;
    private static volatile Set<String> online = Set.of();

    private PlayerObservation() {}

    /** True for {@code tellraw @a <plain-component>} that writes only to player connections. */
    static boolean plainBroadcast(String command) {
        if (command == null) return false;
        String s = command.startsWith("/") ? command.substring(1) : command;
        List<String> tok = CommandState.tokens(s.trim());
        if (tok == null || tok.size() != 3 || !tok.get(0).equals("tellraw") || !tok.get(1).equals("@a")) {
            return false;
        }
        Scan scan = scan(command, false);
        return !scan.always() && scan.names().length == 0;
    }

    static boolean observes(String command, boolean functionLine) {
        if (command == null) return true;
        Scan scan = scan(command, functionLine);
        if (scan.always()) return true;
        if (scan.names().length == 0) return false;
        Set<String> names = online;
        for (String name : scan.names()) {
            if (names.contains(name.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    static boolean observes(Scan scan) {
        if (scan.always()) return true;
        if (scan.names().length == 0) return false;
        Set<String> names = online;
        for (String name : scan.names()) {
            if (names.contains(name.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /** Roots that can move, kill, or respawn a player. */
    static final Set<String> MOVE_ROOTS = Set.of("tp", "teleport", "kill", "spreadplayers", "ride", "damage",
            "effect", "gamemode", "function", "schedule", "spectate");
    private static final ConcurrentHashMap<String, Boolean> MOVE_CACHE = new ConcurrentHashMap<>();

    static boolean movesPlayer(String command) {
        if (command == null) return true;
        Boolean cached = MOVE_CACHE.get(command);
        if (cached != null) return cached;
        String s = command.startsWith("/") ? command.substring(1) : command;
        List<String> tok = CommandState.tokens(s.trim());
        boolean moves = tok == null || tok.isEmpty();
        for (int i = 0; !moves && i < tok.size(); i++) {
            if (i != 0 && !tok.get(i - 1).equals("run")) continue;
            String root = tok.get(i);
            moves = MOVE_ROOTS.contains(root) || !PLAIN_ROOTS.contains(root);
        }
        if (MOVE_CACHE.size() < CACHE_MAX) MOVE_CACHE.put(command, moves);
        return moves;
    }

    static void publishOnline(MinecraftServer server) {
        PlayerList players = server == null ? null : server.getPlayerList();
        if (players == null) return;
        List<ServerPlayer> list = players.getPlayers();
        if (list.isEmpty()) {
            if (!online.isEmpty()) online = Set.of();
            return;
        }
        Set<String> current = online;
        boolean same = current.size() == 2 * list.size();
        if (same) {
            for (int i = 0; i < list.size(); i++) {
                ServerPlayer player = list.get(i);
                if (!current.contains(player.getGameProfile().name().toLowerCase(Locale.ROOT))
                        || !current.contains(player.getStringUUID())) {
                    same = false;
                    break;
                }
            }
        }
        if (same) return;
        HashSet<String> next = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            next.add(list.get(i).getGameProfile().name().toLowerCase(Locale.ROOT));
            next.add(list.get(i).getStringUUID());
        }
        online = Set.copyOf(next);
    }

    static Scan scan(String command, boolean functionLine) {
        String key = functionLine ? "\u0001" + command : command;
        Scan cached = CACHE.get(key);
        if (cached != null) return cached;
        Scan scan = scanUncached(command, functionLine);
        if (CACHE.size() < CACHE_MAX) CACHE.put(key, scan);
        return scan;
    }

    static Scan scanUncached(String command, boolean functionLine) {
        String s = command.startsWith("/") ? command.substring(1) : command;
        List<String> tok = CommandState.tokens(s.trim());
        if (tok == null || tok.isEmpty()) return Scan.OBSERVES;
        ArrayList<String> names = new ArrayList<>(2);
        boolean executorChanged = false;
        int messageTarget = -1;
        boolean message = false;
        for (int i = 0; i < tok.size(); i++) {
            String t = tok.get(i);
            boolean root = i == 0 || tok.get(i - 1).equals("run");
            if (root && !PLAIN_ROOTS.contains(t)) return Scan.OBSERVES;
            if (root && MESSAGE_ROOTS.contains(t)) {
                message = true;
                if (MESSAGE_ALL_EXEMPT) messageTarget = i + 1;
                continue;
            }
            if (root) continue;
            if (i == messageTarget && t.equals("@a")) continue;
            if (t.equals("*")) return Scan.OBSERVES;
            if (t.equals("on") || t.equals("as")) {
                if (t.equals("on")) return Scan.OBSERVES;
                executorChanged = true;
                continue;
            }
            if (t.startsWith("@")) {
                if (selectorObserves(t, functionLine || executorChanged)) return Scan.OBSERVES;
                continue;
            }
            char c0 = t.charAt(0);
            if (c0 == '{' || c0 == '[' || c0 == '"' || c0 == '\'') {
                if (message ? messageComponentObserves(t) : componentObserves(t)) return Scan.OBSERVES;
                if (message) continue;
                t = FunctionSelectorOptions.unquote(t);
            }
            if (CommandState.looksLikeUuid(t)) names.add(UUID.fromString(t).toString());
            else if (isPlayerName(t)) names.add(t);
        }
        return new Scan(false, names.toArray(new String[0]));
    }

    static boolean selectorObserves(String sel, boolean selfIsAnyEntity) {
        if (sel.length() < 2) return true;
        char k = sel.charAt(1);
        String args = sel.length() > 2 ? sel.substring(2) : "";
        if (!args.isEmpty() && !(args.startsWith("[") && args.endsWith("]"))) return true;
        switch (k) {
            case 'a', 'p', 'r' -> {
                return true;
            }
            case 's' -> {
                return selfIsAnyEntity;
            }
            case 'e', 'n' -> {
                String type = selectorArg(args, "type");
                if (type == null || type.startsWith("!") || type.startsWith("#")) return true;
                String id = type.toLowerCase(Locale.ROOT);
                return id.equals("player") || id.equals("minecraft:player");
            }
            default -> {
                return true;
            }
        }
    }

    /** Value of the sole {@code key=} argument of a selector, or null if absent or repeated. */
    static String selectorArg(String args, String key) {
        if (args.length() < 2) return null;
        String body = args.substring(1, args.length() - 1);
        String found = null;
        int depth = 0;
        int start = 0;
        for (int i = 0; i <= body.length(); i++) {
            char ch = i < body.length() ? body.charAt(i) : ',';
            if (ch == '{' || ch == '[') depth++;
            else if (ch == '}' || ch == ']') depth--;
            else if (ch == ',' && depth == 0) {
                String part = body.substring(start, i).trim();
                start = i + 1;
                int eq = part.indexOf('=');
                if (eq > 0 && part.substring(0, eq).trim().equals(key)) {
                    if (found != null) return null;
                    found = part.substring(eq + 1).trim();
                }
            }
        }
        return found;
    }

    static boolean componentObserves(String t) {
        return t.contains("selector") || t.contains("score") || t.contains("entity") || t.contains("@")
                || t.contains("interpret");
    }

    /**
     * True if a message component contains {@code @}, an unbalanced quote, or a key outside {@link #PLAIN_TEXT_KEYS}.
     */
    static boolean messageComponentObserves(String t) {
        if (t.indexOf('@') >= 0) return true;
        int n = t.length();
        int i = 0;
        while (i < n) {
            char ch = t.charAt(i);
            String key;
            if (ch == '"' || ch == '\'') {
                StringBuilder b = new StringBuilder();
                int j = i + 1;
                while (j < n && t.charAt(j) != ch) {
                    if (t.charAt(j) == '\\' && j + 1 < n) j++;
                    b.append(t.charAt(j));
                    j++;
                }
                if (j >= n) return true;
                key = b.toString();
                i = j + 1;
            } else if (Character.isLetterOrDigit(ch) || ch == '_') {
                int j = i;
                while (j < n && (Character.isLetterOrDigit(t.charAt(j)) || "_-.+".indexOf(t.charAt(j)) >= 0)) j++;
                key = t.substring(i, j);
                i = j;
            } else {
                i++;
                continue;
            }
            int k = i;
            while (k < n && Character.isWhitespace(t.charAt(k))) k++;
            if (k < n && t.charAt(k) == ':' && !PLAIN_TEXT_KEYS.contains(key)) return true;
        }
        return false;
    }

    static boolean isPlayerName(String t) {
        int n = t.length();
        if (n < 1 || n > 16) return false;
        for (int i = 0; i < n; i++) {
            char ch = t.charAt(i);
            if (!StringReader.isAllowedInUnquotedString(ch)) return false;
        }
        return true;
    }

    static void resetForTest() {
        CACHE.clear();
        online = Set.of();
    }

    static void setOnlineForTest(Set<String> lowerCaseNames) {
        online = Set.copyOf(lowerCaseNames);
    }
}
