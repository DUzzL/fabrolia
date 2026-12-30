package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.platform.PlatformUtils;
import org.spongepowered.asm.mixin.transformer.ClassInfo;

import java.lang.reflect.Method;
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
