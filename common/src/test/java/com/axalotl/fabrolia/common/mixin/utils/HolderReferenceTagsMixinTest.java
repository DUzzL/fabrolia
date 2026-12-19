package com.axalotl.fabrolia.common.mixin.utils;

import it.unimi.dsi.fastutil.objects.ReferenceSet;
import it.unimi.dsi.fastutil.objects.ReferenceSets;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.Registry;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotationValue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.method;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HolderReferenceTagsMixinTest {
    private static final String PACKAGE = "com/axalotl/fabrolia/common/mixin/utils/";
    private static final ResourceKey<Registry<Object>> REGISTRY =
            ResourceKey.createRegistryKey(Identifier.fromNamespaceAndPath("fabrolia", "tag_test"));

    @Test
    void tagSetClassesStayOutsideTheBlanketSync() throws Exception {
        Set<String> blanket = new HashSet<>();
        for (String mixin : List.of("FastUtilSynchronizeMixin", "SyncAllMixin")) {
            for (Object target : (List<?>) annotationValue(annotation(readClass(PACKAGE + mixin),
                    "Lorg/spongepowered/asm/mixin/Mixin;"), "value")) {
                blanket.add(((Type) target).getInternalName());
            }
        }
        assertTrue(blanket.contains("it/unimi/dsi/fastutil/objects/ReferenceOpenHashSet"),
                "vanilla's tag set class is no longer synchronized; HolderReferenceTagsMixin can go");

        Set<String> created = new HashSet<>();
        for (MethodNode method : readClass(PACKAGE + "HolderReferenceTagsMixin").methods) {
            for (AbstractInsnNode insn : method.instructions) {
                if (insn.getOpcode() == Opcodes.NEW) created.add(((TypeInsnNode) insn).desc);
            }
        }
        created.add(Type.getInternalName(ReferenceSets.unmodifiable(ReferenceSets.emptySet()).getClass()));
        for (String name : created) {
            Class<?> start = Class.forName(name.replace('/', '.'), false, getClass().getClassLoader());
            for (Class<?> type = start; type != null; type = type.getSuperclass()) {
                assertFalse(blanket.contains(Type.getInternalName(type)), type.getName());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4, 32})
    void boundTagsKeepVanillaIdentityMembershipOrderAndHash(int count) throws Exception {
        var holder = holder();
        List<TagKey<Object>> tags = new ArrayList<>(count + 1);
        TagKey<Object> first = tag("same");
        tags.add(first);
        if (count > 1) tags.add(tag("same"));
        while (tags.size() < count) tags.add(tag("tag_" + tags.size()));
        tags.add(first);

        bind(holder, tags);
        List<TagKey<Object>> expected = holder.tags().toList();
        Field targetTags = field(Holder.Reference.class, "tags");
        int hash = targetTags.get(holder).hashCode();

        applyMixin(holder, tags);
        List<TagKey<Object>> actual = holder.tags().toList();
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertSame(expected.get(i), actual.get(i));
            assertTrue(holder.is(expected.get(i)));
        }
        assertFalse(holder.is(tag("same")), "an equal but distinct tag is not a member");

        ReferenceSet<?> snapshot = (ReferenceSet<?>) targetTags.get(holder);
        assertEquals(hash, snapshot.hashCode());
        assertThrows(UnsupportedOperationException.class, snapshot::clear);
    }

    @Test
    void bindingAnEmptySetAndReloadingPreserveHolderSemantics() throws Exception {
        var holder = holder();
        var first = tag("first");
        var second = tag("second");
        assertThrows(IllegalStateException.class, () -> holder.is(first));
        assertThrows(IllegalStateException.class, holder::tags);

        rebind(holder, List.of());
        assertFalse(holder.is(first));
        assertTrue(holder.tags().findAny().isEmpty());

        rebind(holder, List.of(first));
        var previousTags = holder.tags();
        assertTrue(holder.is(first));

        rebind(holder, List.of(second));
        assertFalse(holder.is(first));
        assertTrue(holder.is(second));
        assertSame(first, previousTags.findFirst().orElseThrow());

        rebind(holder, List.of());
        assertFalse(holder.is(second));
        assertTrue(holder.tags().findAny().isEmpty());
    }

    private static Holder.Reference<Object> holder() {
        return Holder.Reference.createStandAlone(new HolderOwner<>() {},
                ResourceKey.create(REGISTRY, Identifier.fromNamespaceAndPath("fabrolia", "subject")));
    }

    private static TagKey<Object> tag(String name) {
        return new TagKey<>(REGISTRY, Identifier.fromNamespaceAndPath("fabrolia", name));
    }

    private static void rebind(Holder.Reference<Object> holder, List<TagKey<Object>> tags) throws Exception {
        bind(holder, tags);
        applyMixin(holder, tags);
    }

    private static void bind(Holder.Reference<Object> holder, List<TagKey<Object>> tags) throws Exception {
        method(Holder.Reference.class, "bindTags", Collection.class).invoke(holder, tags);
    }

    // The test JVM runs vanilla methods without applying mixins.
    private static void applyMixin(Holder.Reference<Object> holder, List<TagKey<Object>> tags) throws Exception {
        var mixin = new HolderReferenceTagsMixin<Object>() {};
        Field target = field(Holder.Reference.class, "tags");
        Field shadow = field(HolderReferenceTagsMixin.class, "tags");
        shadow.set(mixin, target.get(holder));
        method(HolderReferenceTagsMixin.class, "fabrolia$unsynchronizedTags", Collection.class, CallbackInfo.class)
                .invoke(mixin, tags, null);
        target.set(holder, shadow.get(mixin));
    }
}
