package com.axalotl.fabrolia.fabric.gametest;

import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.Identifier;

public final class FirstAttachmentGameTest {
    private static final AttachmentType<Integer> SCORE = AttachmentRegistry.create(
            Identifier.parse("fabrolia_spawn_test:first_score"));

    @GameTest
    public void listenerCanReplaceTheFirstValue(GameTestHelper test) {
        var level = test.getLevel();
        level.onAttachedSet(SCORE).register((previous, current) -> {
            if (Integer.valueOf(1).equals(current)) {
                level.removeAttached(SCORE);
                test.assertValueEqual(level.getAttachedOrSet(SCORE, 2), 2, "listener's replacement");
            }
        });
        level.getAttachedOrSet(SCORE, 1);
        test.assertValueEqual(level.getAttached(SCORE), 2, "stored replacement");
        test.succeed();
    }
}
