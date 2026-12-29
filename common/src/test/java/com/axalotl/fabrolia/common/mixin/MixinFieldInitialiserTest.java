package com.axalotl.fabrolia.common.mixin;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.google.gson.JsonParser;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Mixin copies field initialisers out of a mixin's constructor by line number and skips everything between the
 * lines of {@code super()} and {@code return}. An initialiser that javac spreads over two lines, or a computed
 * static, can move the return behind a field, which then silently stays null or keeps vanilla's value.
 */
class MixinFieldInitialiserTest {

    @ParameterizedTest
    @ValueSource(strings = {"fabrolia.common.mixins.json", "fabrolia.fastutil.mixins.json"})
    void everyFieldInitialiserReachesItsTarget(String config) throws Exception {
        var json = JsonParser.parseString(TestSources.repoSource("common/src/main/resources/" + config)).getAsJsonObject();
        String directory = '/' + json.get("package").getAsString().replace('.', '/') + '/';
        List<String> skipped = new ArrayList<>();
        for (var name : json.getAsJsonArray("mixins")) {
            try (var in = getClass().getResourceAsStream(directory + name.getAsString().replace('.', '/') + ".class")) {
                var mixin = new ClassNode();
                new ClassReader(in).accept(mixin, 0);
                for (MethodNode method : mixin.methods) {
                    if (method.name.equals("<init>")) skippedLines(method, name.getAsString(), skipped);
                }
            }
        }
        assertEquals(List.of(), skipped, "write the initialiser on one line, and keep computed statics elsewhere");
    }

    private static void skippedLines(MethodNode constructor, String mixin, List<String> skipped) {
        AbstractInsnNode superCall = null;
        int line = 0, start = 0, end = 0;
        boolean fresh = false;
        for (AbstractInsnNode insn : constructor.instructions) {
            if (insn instanceof LineNumberNode number) {
                line = number.line;
                fresh = true;
            } else if (superCall == null && insn instanceof MethodInsnNode call && call.name.equals("<init>")) {
                superCall = insn;
                start = line;
            } else if (insn.getOpcode() == Opcodes.PUTFIELD) {
                fresh = false;
            } else if (insn.getOpcode() == Opcodes.RETURN) {
                end = fresh ? line : start;
            }
        }
        boolean copied = false;
        int last = 0;
        for (AbstractInsnNode insn = superCall.getNext(); insn != null; insn = insn.getNext()) {
            if (insn instanceof LineNumberNode number) {
                line = number.line;
                boolean outside = end >= start && (line < start || line > end);
                copied = outside || line == end && insn.getNext().getOpcode() != Opcodes.RETURN;
            } else if (insn.getOpcode() >= 0 && insn.getOpcode() != Opcodes.RETURN && !copied && line != last) {
                skipped.add(mixin + ':' + line);
                last = line;
            }
        }
    }
}
