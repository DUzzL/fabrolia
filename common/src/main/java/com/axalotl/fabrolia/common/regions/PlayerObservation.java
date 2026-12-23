package com.axalotl.fabrolia.common.regions;

import com.mojang.brigadier.StringReader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.PlayerList;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * FIX11 c4 (C): can a command observe a player, that is read or write state that a player's tick
 * reads or writes?
 *
 * <p>Vanilla runs every command of tick T after every player's {@code doTick} of T-1 and before the
 * player's {@code doTick} of T. Fabrolia keeps that order only for the commands that can observe a
 * player ({@link PlayerTickOrder}); a command that cannot observe one pays nothing for it.
 *
 * <p>The test is a conservative text scan of the command (the same tokens as {@link CommandState}),
 * cached per command string. A command observes a player when
 * <ul>
 *   <li>a selector can match a player: {@code @a}, {@code @p}, {@code @r}; {@code @e} or {@code @n}
 *   without a {@code type=} of one non-player type; {@code @s} after {@code execute as/on}, or in a
 *   function line (its executor can be a player);</li>
 *   <li>a score holder is the wildcard {@code *};</li>
 *   <li>it uses {@code execute on} (a relation can reach a player);</li>
 *   <li>a text component names a selector, a score or an entity;</li>
 *   <li>a command root is not one whose player effects all come from its selectors and names
 *   ({@link #PLAIN_ROOTS}): for example {@code gamerule}, {@code difficulty}, {@code weather},
 *   {@code worldborder}, {@code team}, {@code function} (its body is not scanned) observe;</li>
 *   <li>or, at run time, a bare word of it is the name or the UUID of a player who is online (it can be an
 *   entity or score holder argument). The online names are a snapshot Main publishes with each
 *   tick ({@link #publishOnline}), so a worker can read them.</li>
 * </ul>
 * A command the scan cannot read (unbalanced quotes or brackets) observes.
 *
 * <p>Exception: the target of a message command ({@code tellraw}, {@code title}, {@code msg},
 * {@code tell}, {@code w}) given as a bare {@code @a} does not observe. It selects every online
 * player, a set no {@code doTick} changes, and the command writes only to their connections.
 * FIX11 c5: the exception holds only for plain text. A message's components are read with an
 * allow-list of the keys of plain text ({@link #PLAIN_TEXT_KEYS}: text, formatting, translation,
 * key binds, click and hover events); any other key (a {@code selector}, {@code score} or
 * {@code nbt} component, {@code interpret}) or an {@code @} anywhere in a component resolves
 * against the world and observes. Inference: the client may receive a plain message before
 * instead of after the packets of the player's {@code doTick} of the previous tick; no game state
 * depends on that order.
 */
final class PlayerObservation {
    /** Roots whose player effects all come from selectors, names and wildcards in their arguments. */
    static final Set<String> PLAIN_ROOTS = Set.of(
            "setblock", "fill", "clone", "summon", "kill", "tp", "teleport", "data", "scoreboard", "execute",
            "tellraw", "title", "particle", "playsound", "stopsound", "effect", "give", "clear", "item", "loot",
            "damage", "ride", "tag", "say", "forceload", "random", "locate", "place", "fillbiome", "schedule",
            "bossbar", "spreadplayers", "attribute", "xp", "experience", "enchant", "advancement", "recipe",
            "gamemode", "spawnpoint", "msg", "tell", "w", "spectate", "rotate", "return");

    /** Static part of the scan: always observes, or observes when one of {@code names} is online. */
    record Scan(boolean always, String[] names) {
        static final Scan OBSERVES = new Scan(true, new String[0]);
    }

    /** Message commands whose bare {@code @a} target selects only the set of online players. */
    static final Set<String> MESSAGE_ROOTS = Set.of("tellraw", "title", "msg", "tell", "w");
    /**
     * FIX11 c5: the keys of a text component that resolve nothing when the message is sent (plain
     * text, formatting, translation with plain arguments, key binds, click and hover events with
     * plain contents). Vanilla resolves {@code selector}, {@code score} and {@code nbt} components
     * (and their {@code interpret}ed contents) against the world as the message is sent.
     */
    static final Set<String> PLAIN_TEXT_KEYS = Set.of("text", "type", "color", "bold", "italic", "underlined",
            "strikethrough", "obfuscated", "font", "insertion", "shadow_color", "extra", "translate", "fallback",
            "with", "keybind", "click_event", "hover_event", "action", "value", "url", "command", "page", "id",
            "uuid", "name", "count", "components", "dialog", "payload", "path");
    /**
     * The bare-{@code @a} message exception (on by default). {@code -Dfabrolia.d12.messageAllExempt=false}
     * makes such messages observe players, as every player selector does (a diagnostic control).
     */
    static final boolean MESSAGE_ALL_EXEMPT =
            Boolean.parseBoolean(System.getProperty("fabrolia.d12.messageAllExempt", "true"));

    private static final ConcurrentHashMap<String, Scan> CACHE = new ConcurrentHashMap<>();
    private static final int CACHE_MAX = 4096;
    /** Lower-case names and UUIDs of the online players, published by Main with each tick. */
    private static volatile Set<String> online = Set.of();

    private PlayerObservation() {}

    /**
     * Fence B1, pure, any thread: {@code tellraw @a <component>} whose component has plain-text keys
     * only and names no player ({@link #scan}: no selector, score or nbt component, no bare word
     * that could be a player's name). It reads the player list and writes only the players'
     * connections, so Main may run such a command-block body under its island's lent claim
     * ({@code IslandCommands.routeCommandBlock}). With {@code messageAllExempt=false} it observes
     * and is not a plain broadcast.
     */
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

    /** Run time, any thread: true when {@code command} can observe a player now. A null command observes. */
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

    /** Run time, any thread: true when a scanned command (or set of lines) can observe a player now. */
    static boolean observes(Scan scan) {
        if (scan.always()) return true;
        if (scan.names().length == 0) return false;
        Set<String> names = online;
        for (String name : scan.names()) {
            if (names.contains(name.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /**
     * Roots that can move a player to another place, level or life (a teleport, a death, a
     * respawn): the A5 handoff of such a move owes the player's tick ({@code AsyncIslandPlayerTicks}).
     * {@code effect} (instant damage), {@code function} and {@code schedule} (their bodies are not
     * scanned) count.
     */
    static final Set<String> MOVE_ROOTS = Set.of("tp", "teleport", "kill", "spreadplayers", "ride", "damage",
            "effect", "gamemode", "function", "schedule", "spectate");
    private static final ConcurrentHashMap<String, Boolean> MOVE_CACHE = new ConcurrentHashMap<>();

    /**
     * Pure, any thread: can {@code command} move or kill a player (a root of {@link #MOVE_ROOTS}, a
     * root no scan knows, or an unreadable command)? Only asked for commands that can observe a
     * player ({@link #observes}).
     */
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

    /** Physical Main, at the publish of each tick: snapshots the online player names. */
    static void publishOnline(MinecraftServer server) {
        PlayerList players = server == null ? null : server.getPlayerList();
        if (players == null) return;
        List<net.minecraft.server.level.ServerPlayer> list = players.getPlayers();
        if (list.isEmpty()) {
            if (!online.isEmpty()) online = Set.of();
            return;
        }
        Set<String> current = online;
        boolean same = current.size() == 2 * list.size();
        if (same) {
            for (int i = 0; i < list.size(); i++) {
                if (!current.contains(list.get(i).getGameProfile().name().toLowerCase(Locale.ROOT))) {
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

    /** Pure: the static part of the test. */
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
            if (root) continue; // a command literal, not an argument that can name a player
            if (i == messageTarget && t.equals("@a")) continue;
            if (t.equals("*")) return Scan.OBSERVES;
            if (t.equals("on") || t.equals("as")) {
                // execute on <relation> reaches players; execute as changes @s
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
                t = FunctionSelectorOptions.unquote(t); // a name may stand in quotes
            }
            if (CommandState.looksLikeUuid(t)) names.add(UUID.fromString(t).toString());
            else if (isPlayerName(t)) names.add(t);
        }
        return new Scan(false, names.toArray(new String[0]));
    }

    /** A selector token, with {@code selfIsAnyEntity} when {@code @s} can be a player. */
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

    /** The value of the only {@code key=} argument of a selector, or null (absent or repeated). */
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

    /**
     * A text component or SNBT value outside a message that can resolve a selector, a score or an
     * entity (FIX11 c5: also an {@code interpret}ed {@code nbt} component, whose contents can).
     */
    static boolean componentObserves(String t) {
        return t.contains("selector") || t.contains("score") || t.contains("entity") || t.contains("@")
                || t.contains("interpret");
    }

    /**
     * FIX11 c5: a component of a message command observes unless it is plain text: an {@code @}
     * anywhere, or a key outside {@link #PLAIN_TEXT_KEYS} (JSON or SNBT, quoted or bare), observes;
     * so does an unbalanced quote.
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

    /**
     * A word that can be a player name: 1 to 16 of letters, digits and underscores, or of the other characters
     * vanilla reads in a word without quotes (servers that let in Bedrock players put a dot before their names).
     */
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
