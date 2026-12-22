package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Target;

import java.util.Set;

/** Scratch for one large multi-target search. The frontier and every Target stay on the owner. */
public final class PathTargetDistances {
    // A fork and a physical join per scored node are inappropriate for normal 1–5 goal searches.
    public static final int MIN_TARGETS = 4096;
    private final Set<Target> source;
    private final Target[] targets;
    private final Distances distances;

    private PathTargetDistances(Set<Target> source, Target[] targets) {
        this.source = source;
        this.targets = targets;
        this.distances = new Distances(targets);
    }

    public static PathTargetDistances capture(Set<Target> source) {
        if (source.size() < MIN_TARGETS || !PathSearchCompatibility.nativeDistance()) return null;
        Target[] targets = source.toArray(Target[]::new);
        for (Target target : targets) {
            if (target.getClass() != Target.class) return null;
        }
        return new PathTargetDistances(source, targets);
    }

    /** A negative answer means the original method still owns the entire operation. */
    public float score(RegionWorkerThread owner, Node node, Set<Target> current) {
        if (node.getClass() != Node.class || current != source || current.size() != targets.length) return -1;
        distances.x = node.x;
        distances.y = node.y;
        distances.z = node.z;
        if (!owner.tryCalculatePath(targets.length, 2048, distances)) return -1;
        float best = Float.MAX_VALUE;
        for (int i = 0; i < targets.length; i++) {
            float distance = distances.values[i];
            targets[i].updateBest(distance, node);
            best = Math.min(distance, best);
        }
        return best;
    }

    /** No Node, mob, level or evaluator reference escapes into a helper. */
    private static final class Distances implements RegionScheduler.IntRangeTask {
        private final int[] xs, ys, zs;
        private final float[] values;
        private int x, y, z;

        private Distances(Target[] targets) {
            int n = targets.length;
            xs = new int[n];
            ys = new int[n];
            zs = new int[n];
            values = new float[n];
            for (int i = 0; i < n; i++) {
                xs[i] = targets[i].x;
                ys[i] = targets[i].y;
                zs[i] = targets[i].z;
            }
        }

        @Override public void run(int from, int to) {
            for (int i = from; i < to; i++) {
                // Node.distanceTo subtracts as int, then squares and adds as float.
                float dx = xs[i] - x;
                float dy = ys[i] - y;
                float dz = zs[i] - z;
                values[i] = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            }
        }
    }
}
