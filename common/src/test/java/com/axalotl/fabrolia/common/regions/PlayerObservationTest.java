package com.axalotl.fabrolia.common.regions;

import com.mojang.authlib.GameProfile;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FIX11 c4 (C): the static scan that decides whether a command can observe a player. */
class PlayerObservationTest {

    private static boolean always(String command) {
        return PlayerObservation.scanUncached(command, false).always();
    }

    @Test
    void playerSelectorsObserve() {
        assertTrue(always("tellraw @a[distance=..3] {\"text\":\"q1 0\"}"));
        assertTrue(always("tellraw @p {\"text\":\"q1 0\"}"));
        assertTrue(always("execute if entity @p[distance=..5] run setblock 0 64 0 stone"));
        assertTrue(always("data get entity @r Air"));
        assertTrue(always("kill @e"));
        assertTrue(always("kill @e[type=minecraft:player]"));
        assertTrue(always("kill @e[type=!minecraft:pig]"));
        assertTrue(always("kill @e[type=#minecraft:skeletons]"));
        assertTrue(always("scoreboard players operation * obj = #x obj"));
        assertTrue(always("execute on attacker run kill @s"));
        assertTrue(always("execute as @e[type=minecraft:pig] run tp @s ~ ~1 ~"), "@s after as of pigs is pigs, "
                + "but the scan treats @s after 'as' as any entity");
    }

    /** Fence B1: only a bare {@code tellraw @a} of plain text that names no player is a plain broadcast. */
    @Test
    void plainBroadcastsAreBareTellrawAtAOfPlainText() {
        assertTrue(PlayerObservation.plainBroadcast("tellraw @a {\"text\":\"q1 0\"}"));
        assertTrue(PlayerObservation.plainBroadcast("/tellraw @a {\"text\":\"q1 0\",\"color\":\"gold\"}"));
        assertTrue(PlayerObservation.plainBroadcast("tellraw @a \"hello world\""));
        assertTrue(PlayerObservation.plainBroadcast("tellraw @a [{\"text\":\"a\"},{\"translate\":\"chat.type.text\"}]"));
        assertFalse(PlayerObservation.plainBroadcast("tellraw @a[distance=..3] {\"text\":\"q1 0\"}"));
        assertFalse(PlayerObservation.plainBroadcast("tellraw @p {\"text\":\"q1 0\"}"));
        assertFalse(PlayerObservation.plainBroadcast("tellraw Steve {\"text\":\"q1 0\"}"));
        assertFalse(PlayerObservation.plainBroadcast("tellraw @a {\"selector\":\"@p\"}"));
        assertFalse(PlayerObservation.plainBroadcast("tellraw @a {\"score\":{\"name\":\"#x\",\"objective\":\"o\"}}"));
        assertFalse(PlayerObservation.plainBroadcast("tellraw @a {\"nbt\":\"x\",\"storage\":\"a:b\"}"));
        assertFalse(PlayerObservation.plainBroadcast("tellraw @a {\"text\":\"@p\"}"));
        assertFalse(PlayerObservation.plainBroadcast("execute run tellraw @a {\"text\":\"q1 0\"}"));
        assertFalse(PlayerObservation.plainBroadcast("title @a title {\"text\":\"q1 0\"}"));
        assertFalse(PlayerObservation.plainBroadcast("say hello"));
        assertFalse(PlayerObservation.plainBroadcast("tellraw @a"));
        assertFalse(PlayerObservation.plainBroadcast(null));
    }

    @Test
    void nonPlayerSelectorsDoNotObserve() {
        String sel = "@e[type=minecraft:marker,tag=q1m,x=24,y=65,z=12,distance=..3,limit=1]";
        assertFalse(always("kill " + sel));
        assertFalse(always("execute if block 24 64 12 minecraft:stone run tp " + sel + " 24 66 12"));
        assertFalse(always("summon minecraft:marker 24 65 12 {Tags:[\"q1m\"]}"));
        assertFalse(always("setblock 24 64 12 minecraft:stone"));
        assertFalse(always("scoreboard players add #t obj 1"));
        assertFalse(always("execute if score #run obj matches 1 run data modify storage parity:x t set value 1"));
    }

    @Test
    void selfObservesOnlyInFunctionLinesOrAfterAs() {
        assertFalse(PlayerObservation.scanUncached("tp @s ~ ~1 ~", false).always());
        assertTrue(PlayerObservation.scanUncached("tp @s ~ ~1 ~", true).always());
    }

    @Test
    void rootsWithImplicitPlayerEffectsObserve() {
        assertTrue(always("gamerule natural_health_regeneration false"));
        assertTrue(always("weather rain"));
        assertTrue(always("difficulty hard"));
        assertTrue(always("function ns:body"));
        assertTrue(always("execute if score #t obj matches 1 run function ns:body"));
        assertTrue(always("team modify red collisionRule never"));
    }

    @Test
    void componentsThatResolveEntitiesObserve() {
        assertTrue(always("tellraw 0 {\"selector\":\"@p\"}"));
        assertTrue(always("title 0 title {score:{name:\"#x\",objective:\"o\"}}"));
    }

    @Test
    void bareWordsAreCheckedAgainstOnlinePlayersAtRunTime() {
        PlayerObservation.Scan scan = PlayerObservation.scanUncached("scoreboard players get Bot1 f11pt", false);
        assertFalse(scan.always());
        assertArrayEquals(new String[]{"players", "get", "Bot1", "f11pt"}, scan.names(), "the root is no name");
        assertTrue(PlayerObservation.scanUncached("tp Bot1 1 64 1", false).names().length > 0);
    }

    @Test
    void aPlayerNamedInAnyWayVanillaReadsIsFound() {
        PlayerObservation.resetForTest();
        PlayerObservation.setOnlineForTest(Set.of("bot1", ".bedrock", "0000002a-0000-0000-0000-000000000001"));
        try {
            for (String name : new String[]{"Bot1", "\"bot1\"", ".Bedrock", "2a-0-0-0-1", "0000002A-0000-0000-0000-000000000001"}) {
                assertTrue(PlayerObservation.observes("tp " + name + " 1 64 1", false), name);
                assertTrue(PlayerObservation.observes("data get entity " + name, false), name);
            }
            assertFalse(PlayerObservation.observes("tp 2b-0-0-0-1 1 64 1", false), "a marker's UUID");
            assertFalse(PlayerObservation.observes("tellraw @a \"Bot1\"", false), "a plain text");
        } finally {
            PlayerObservation.resetForTest();
        }
    }

    @Test
    void aReplacementWithTheSameLowercaseNameIsObservedByItsOwnUuid() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var server = allocate(DedicatedServer.class);
        var players = allocate(DedicatedPlayerList.class);
        var first = UUID.fromString("0000002a-0000-0000-0000-000000000001");
        var second = UUID.fromString("0000002b-0000-0000-0000-000000000001");
        var roster = new ArrayList<>(List.of(player("Alice", first)));
        set(MinecraftServer.class, server, "playerList", players);
        set(PlayerList.class, players, "players", roster);

        PlayerObservation.resetForTest();
        try {
            PlayerObservation.publishOnline(server);
            PlayerObservation.publishOnline(server);
            assertTrue(PlayerObservation.observes("tp " + first + " 1 64 1", false));
            assertFalse(PlayerObservation.observes("tp " + second + " 1 64 1", false));

            roster.set(0, player("alice", second));
            PlayerObservation.publishOnline(server);
            assertTrue(PlayerObservation.observes("tp " + second + " 1 64 1", false),
                    "the new UUID must replace the old UUID even if the name looks unchanged");
            assertTrue(PlayerObservation.observes("data get entity " + second, false));
            assertFalse(PlayerObservation.observes("tp " + first + " 1 64 1", false));
            assertTrue(PlayerObservation.observes("tp Alice 1 64 1", false));
        } finally {
            PlayerObservation.resetForTest();
        }
    }

    private static ServerPlayer player(String name, UUID uuid) throws Exception {
        var player = allocate(ServerPlayer.class);
        set(Player.class, player, "gameProfile", new GameProfile(uuid, name));
        set(Entity.class, player, "uuid", uuid);
        set(Entity.class, player, "stringUUID", uuid.toString());
        return player;
    }

    @Test
    void messageToAllOnlinePlayersDoesNotObserve() {
        assertFalse(always("tellraw @a {\"text\":\"q1 0\"}"));
        assertFalse(always("title @a actionbar {\"text\":\"x\"}"));
        assertFalse(always("execute if block 0 64 0 minecraft:stone run tellraw @a {\"text\":\"x\"}"));
        assertTrue(always("tellraw @a {\"selector\":\"@p\"}"), "the components are still scanned");
        assertTrue(always("tp @a 0 64 0"), "only message roots");
        assertTrue(always("tellraw Bot1 @a"), "only the target position");
    }

    /** FIX11 c5: the bare-{@code @a} exception holds only for plain text (an allow-list of keys). */
    @Test
    void messageExceptionHoldsOnlyForPlainText() {
        assertFalse(always("tellraw @a \"hello\""));
        assertFalse(always("tellraw @a {\"text\":\"a: b\",\"color\":\"red\",\"bold\":true}"));
        assertFalse(always("tellraw @a [{\"text\":\"x\"},{\"translate\":\"chat.type.text\",\"with\":[\"a\",2]}]"));
        assertFalse(always("tellraw @a {text:'x',extra:[{keybind:'key.jump'}],italic:1b}"));
        assertFalse(always("tellraw @a {\"text\":\"x\",\"hover_event\":{\"action\":\"show_text\",\"value\":\"y\"},"
                + "\"click_event\":{\"action\":\"run_command\",\"command\":\"/say hi\"}}"));
        assertFalse(always("title @a title {\"text\":\"x\",\"shadow_color\":-1}"));
        assertFalse(always("msg @a hello"));
        // Components that resolve against the world as the message is sent observe.
        assertTrue(always("tellraw @a {\"score\":{\"name\":\"Bot1\",\"objective\":\"o\"}}"));
        assertTrue(always("tellraw @a {text:\"\",extra:[{score:{name:\"Bot1\",objective:\"o\"}}]}"));
        assertTrue(always("tellraw @a {\"nbt\":\"Pos\",\"entity\":\"Bot1\"}"));
        assertTrue(always("tellraw @a {\"nbt\":\"m\",\"storage\":\"parity:x\",\"interpret\":true}"));
        assertTrue(always("tellraw @a {nbt:'m',storage:'parity:x',interpret:1b}"));
        assertTrue(always("tellraw @a {\"nbt\":\"m\",\"block\":\"0 64 0\"}"), "every nbt component observes");
        assertTrue(always("tellraw @a {\"translate\":\"%s\",\"with\":[{\"selector\":\"@p\"}]}"));
        assertTrue(always("title @a actionbar {\"text\":\"to @p\"}"), "an @ anywhere observes");
        assertTrue(always("tellraw @a {\"text\":\"unbalanced}"), "unreadable");
        // Outside messages, an interpreted nbt component observes too.
        assertTrue(always("data modify storage parity:x m set value '{\"nbt\":\"q\",\"storage\":\"s\",\"interpret\":true}'"));
    }

    @Test
    void bareWordsObserveOnlyWhileThatPlayerIsOnline() {
        try {
            PlayerObservation.resetForTest();
            String cmd = "scoreboard players get Bot1 f11pt";
            assertFalse(PlayerObservation.observes(cmd, false));
            PlayerObservation.setOnlineForTest(Set.of("bot1"));
            assertTrue(PlayerObservation.observes(cmd, false));
            assertTrue(PlayerObservation.observes(null, false));
            assertFalse(PlayerObservation.observes("setblock 0 64 0 stone", false));
        } finally {
            PlayerObservation.resetForTest();
        }
    }

    @Test
    void movesPlayerOnlyForRootsThatCanMoveOrKill() {
        assertTrue(PlayerObservation.movesPlayer("tp Bot1 0 64 0"));
        assertTrue(PlayerObservation.movesPlayer("execute if score #t o matches 120 run kill Bot1"));
        assertTrue(PlayerObservation.movesPlayer("execute in minecraft:the_nether run tp @p 0 64 0"));
        assertTrue(PlayerObservation.movesPlayer("function ns:body"), "a function body is not scanned");
        assertTrue(PlayerObservation.movesPlayer("worldborder set 10"), "an unknown root counts");
        assertFalse(PlayerObservation.movesPlayer("scoreboard players get Bot1 o"));
        assertFalse(PlayerObservation.movesPlayer("tellraw @p {\"text\":\"x\"}"));
        assertFalse(PlayerObservation.movesPlayer("execute if entity @p run setblock 0 64 0 stone"));
    }

    @Test
    void unreadableCommandsObserve() {
        assertTrue(always("tellraw @a {\"text\":\"unbalanced\""));
        assertTrue(always(""));
    }

    @Test
    void selectorArgumentsAreReadAtTopLevelOnly() {
        assertFalse(PlayerObservation.selectorObserves("@e[type=minecraft:marker,nbt={type:player}]", false));
        assertTrue(PlayerObservation.selectorObserves("@e[type=minecraft:marker,type=minecraft:pig]", false),
                "a repeated type is not one type");
        assertTrue(PlayerObservation.selectorObserves("@a", false));
        assertFalse(PlayerObservation.selectorObserves("@s", false));
    }
}
