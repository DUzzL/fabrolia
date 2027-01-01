package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.platform.PlatformUtils;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.transformer.ClassInfo;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** The merged method marks code that survived mixin selection and cancellation. */
final class AppliedMixinHooks {
    // Mixin does not export the annotation type to other modules.
    private static final Pattern MERGED = Pattern.compile("MixinMerged\\(.*?mixin=\"([^\"]+)\"");

    private AppliedMixinHooks() {}

    static String mixin(Method method) {
        for (var annotation : method.getDeclaredAnnotations()) {
            var match = MERGED.matcher(annotation.toString());
            if (match.find()) return match.group(1);
        }
        return null;
    }

    /** The finished class names applied handlers, but only their original declarations name the targets. */
    static ClassNode readMixin(String name) {
        ClassNode node = new ClassNode();
        node.name = name.replace('.', '/');
        try (var in = AppliedMixinHooks.class.getClassLoader().getResourceAsStream(node.name + ".class")) {
            if (in == null) return null;
            new ClassReader(in).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
            return node;
        } catch (IOException | IllegalArgumentException unreadable) {
            return null;
        }
    }

    static List<AnnotationNode> annotations(MethodNode method) {
        List<AnnotationNode> all = new ArrayList<>();
        if (method.visibleAnnotations != null) all.addAll(method.visibleAnnotations);
        if (method.invisibleAnnotations != null) all.addAll(method.invisibleAnnotations);
        return all;
    }

    static Object value(AnnotationNode annotation, String name) {
        List<Object> values = annotation.values;
        for (int i = 0; values != null && i + 1 < values.size(); i += 2) {
            if (values.get(i).equals(name)) return values.get(i + 1);
        }
        return null;
    }

    /** {@code name}, {@code name(desc)}, {@code Lowner;name(desc)} or a pattern that may mean it. */
    static boolean targets(Object selectors, String name) {
        for (Object selector : selectors instanceof List<?> list ? list : List.of(selectors)) {
            String text = selector.toString();
            if (text.contains("*") || text.startsWith("/")) return true;
            int arguments = text.indexOf('(');
            String member = arguments < 0 ? text : text.substring(0, arguments);
            if (member.substring(member.lastIndexOf(';') + 1).equals(name)) return true;
        }
        return false;
    }

    static String owner(String mixinClass) {
        // Mixin records the successful application on the mixin's ClassInfo, not the target's.
        var info = ClassInfo.fromCache(mixinClass);
        if (info != null) {
            for (var mixin : info.getAppliedMixins()) {
                if (mixin.getClassName().equals(mixinClass)) return PlatformUtils.describeMixinOwner(mixin.getConfig());
            }
        }
        return mixinClass;
    }
}
