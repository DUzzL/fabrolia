package com.axalotl.fabrolia.common.regions.crowd;

import com.axalotl.fabrolia.api.utils.ConcurrentList;
import com.axalotl.fabrolia.api.utils.ConcurrentList.SnapshotIterator;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;

/** Ordered rejection masks for one open crowd window, never a replacement for the live box test. */
public final class CrowdSpatial {
    private static final int MIN_SECTION = 64;
    /** Linear walks a page without usable masks must have cost before one reader pays to build them. */
    static final int BUILD_AFTER = 8;
    private static final int SLABS = 8;
    private static final int STRIDE = 2 * SLABS + 1;
    private static final double REACH = 1.0 + 1.5 / 2;
    private static final Object MEMBERSHIP = new Object();

    /** Mixin access to a volatile, nullable registration on a real entity. */
    public interface Member {
        Footprint fabrolia$crowdFootprint();
        void fabrolia$crowdFootprint(Footprint footprint);
    }

    public interface Storage {
        ConcurrentList<?> fabrolia$crowdSnapshotSource();
        /** The already materialized class bucket, or null. Never creates one. */
        ConcurrentList<?> fabrolia$crowdSnapshotSource(Class<?> type);
    }

    /** Keyed by a bucket's canonical read-only view: unlike the list, it compares by identity. */
    private final ConcurrentHashMap<Object, Page> pages = new ConcurrentHashMap<>();
    private Entity[] cut;
    private int base, end;

    /** Island ownership excludes concurrent position writes until registration
     * finishes and the window publishes its nodes to helpers. */
    void open(Entity[] entities, int base, int count) {
        if (CrowdSpatialTransform.supported() && count >= MIN_SECTION) openIndexed(entities, base, count);
    }

    void openIndexed(Entity[] entities, int base, int count) {
        this.cut = entities;
        this.base = base;
        this.end = base + count;
        synchronized (MEMBERSHIP) {
            for (int i = base; i < end; i++) {
                Entity entity = entities[i];
                if (!(entity instanceof Member member)) continue;
                Footprint previous = member.fabrolia$crowdFootprint();
                if (previous != null) {
                    // An ambiguous registration can't justify rejecting this actor in either window.
                    previous.invalidate();
                    continue;
                }
                double x = entity.getX(), z = entity.getZ();
                if (!Double.isFinite(x) || !Double.isFinite(z)) continue;
                var footprint = new Footprint(this, x, z);
                if (footprint.contains(entity.getBoundingBox())) member.fabrolia$crowdFootprint(footprint);
            }
        }
    }

    int maskedSections() {
        int count = 0;
        for (Page page : pages.values()) if (page.source == page && page.masks != null) count++;
        return count;
    }

    /** No node can still be using this window after its close has joined the helpers. */
    void close() {
        Entity[] entities = cut;
        if (entities == null) return;
        for (Page page : pages.values()) page.invalidated = true;
        pages.clear();
        synchronized (MEMBERSHIP) {
            for (int i = base; i < end; i++) {
                if (!(entities[i] instanceof Member member)) continue;
                Footprint footprint = member.fabrolia$crowdFootprint();
                if (footprint != null && footprint.owner == this) member.fabrolia$crowdFootprint(null);
            }
        }
        cut = null;
    }

    /** Invoked immediately before the actual store, including writes by non-crowd callers. */
    public static void beforeBoundsWrite(Entity entity, AABB next) {
        if (!(entity instanceof Member member)) return;
        Footprint footprint = member.fabrolia$crowdFootprint();
        if (footprint != null) footprint.observe(next);
    }

    /** Called only at the verified untyped native iterator call site. */
    public static <T> Iterator<T> filter(Iterator<T> original, EntitySection<?> section,
                                         ClassInstanceMultiMap<?> storage, AABB query) {
        // A crossing made during this walk: read the members it started with, unmasked.
        Iterator<T> seen = CrowdSectionMoves.seen(original, storage, null);
        if (seen != original) return seen;
        CrowdSpatial spatial = CrowdPhase.spatialForQueries();
        if (spatial == null || !spatial.canMask(original, section, query) || !(storage instanceof Storage access)) return original;
        return spatial.candidates((SnapshotIterator<T>) original, access.fabrolia$crowdSnapshotSource(), null, query);
    }

    /** Called only at the verified class-bucket iterator call site. The masks also omit tryCast,
     * so any test other than vanilla's own instanceof check still sees every element. */
    public static <T> Iterator<T> filter(Iterator<T> original, EntitySection<?> section, ClassInstanceMultiMap<?> storage,
                                         EntityTypeTest<?, ?> test, AABB query) {
        Iterator<T> seen = CrowdSectionMoves.seen(original, storage, test);
        if (seen != original) return seen;
        CrowdSpatial spatial = CrowdPhase.spatialForQueries();
        if (spatial == null || !spatial.canMask(original, section, query)
                || !CrowdSpatialTransform.pureClassTest(test.getClass())
                || test.getClass().getClassLoader() != EntityTypeTest.class.getClassLoader()
                || !(storage instanceof Storage access)) return original;
        return spatial.candidates((SnapshotIterator<T>) original, access.fabrolia$crowdSnapshotSource(test.getBaseClass()),
                access.fabrolia$crowdSnapshotSource(), query);
    }

    private boolean canMask(Iterator<?> original, EntitySection<?> section, AABB query) {
        return cut != null && original instanceof SnapshotIterator<?> pin && pin.atReadOnlyStart()
                && pin.snapshotSize() >= MIN_SECTION && knownBox(query) && section.getClass() == EntitySection.class;
    }

    /** For a class bucket, {@code all} is the whole section's list; otherwise null. */
    <T> Iterator<T> candidates(SnapshotIterator<T> pin, ConcurrentList<?> list, ConcurrentList<?> all, AABB query) {
        if (list == null || !list.isCurrentSnapshot(pin)) return pin;
        Page page = page(pin, list, all == list ? null : all);
        if (page == null || page.masks == null || page.covers(query)) return pin;
        return new Cursor<>(list, page.source, pin, query);
    }

    /** Masks for exactly this pin, or null while a linear walk is cheaper than building them. */
    private Page page(SnapshotIterator<?> pin, ConcurrentList<?> list, ConcurrentList<?> all) {
        Object bucket = list.readOnlyView();
        Page page = pages.get(bucket);
        // A newer membership must never reuse the masks of the original snapshot.
        if (page != null && page.describes(pin)) return page;
        if (all != null && all.readOnlyIterator() instanceof SnapshotIterator<?> every && sameElements(pin, every)) {
            // Usually everything in a crowded section is living: the same ordinals, so the same masks.
            Page section = page(every, all, null);
            if (section == null) return null;
            pages.put(bucket, page = new Page(pin, section));
            return page;
        }
        if (page == null) {
            page = pages.computeIfAbsent(bucket, ignored -> all == null
                    ? Page.build(pin, this::footprint) : Page.unbuilt(pin));
            if (page.describes(pin)) return page;
        }
        // If this pin is still current, a different one in the page is an older membership.
        if (!list.isCurrentSnapshot(pin) || !page.buildDue()) return null;
        page.invalidated = true;
        pages.put(bucket, page = Page.build(pin, this::footprint));
        return page;
    }

    private static boolean sameElements(SnapshotIterator<?> a, SnapshotIterator<?> b) {
        int size = a.snapshotSize();
        if (size != b.snapshotSize()) return false;
        for (int i = 0; i < size; i++) if (a.at(i) != b.at(i)) return false;
        return true;
    }

    private Footprint footprint(Object element) {
        if (!(element instanceof Entity && element instanceof Member member)) return null;
        Footprint footprint = member.fabrolia$crowdFootprint();
        return footprint != null && footprint.owner == this ? footprint : null;
    }

    private static boolean knownBox(AABB box) {
        return box != null && box.getClass() == AABB.class && Double.isFinite(box.minX)
                && Double.isFinite(box.minZ) && Double.isFinite(box.maxX) && Double.isFinite(box.maxZ)
                && box.minX <= box.maxX && box.minZ <= box.maxZ;
    }

    public static final class Footprint {
        private final CrowdSpatial owner;
        private final double minX, minZ, maxX, maxZ;
        private volatile boolean escaped;
        // The usual case is one section. Old pins or transfers can leave more than one.
        private Page page;
        private PageLink morePages;

        private record PageLink(Page page, PageLink next) {}

        Footprint(CrowdSpatial owner, double x, double z) {
            this.owner = owner;
            minX = Math.nextDown(x - REACH);
            minZ = Math.nextDown(z - REACH);
            maxX = Math.nextUp(x + REACH);
            maxZ = Math.nextUp(z + REACH);
        }

        boolean contains(AABB box) {
            return box != null && box.getClass() == AABB.class
                    && box.minX >= minX && box.minZ >= minZ && box.maxX <= maxX && box.maxZ <= maxZ;
        }

        void observe(AABB next) {
            if (!escaped && !contains(next)) invalidate();
        }

        private synchronized boolean watch(Page candidate) {
            if (escaped) return false;
            if (page != candidate) {
                // Invalidation is permanent, so a replaced page needs no further notice.
                if (page != null && !page.invalidated) morePages = new PageLink(page, morePages);
                page = candidate;
            }
            return true;
        }

        private synchronized void invalidate() {
            if (escaped) return;
            if (page != null) page.invalidated = true;
            for (PageLink link = morePages; link != null; link = link.next) link.page.invalidated = true;
            page = null;
            morePages = null;
            // Do not let a concurrent write bypass invalidate() until every dependent page is dirty.
            escaped = true;
        }
    }

    /** Masks are immutable after publication in pages. The two edge slabs extend to infinity. */
    static final class Page {
        /** Owner of the masks and of their invalidation; a class bucket can borrow its section's page. */
        private final Page source;
        private final SnapshotIterator<?> pin;
        private final double x0, z0;
        private final long[] masks;
        private final AtomicInteger linearWalks = new AtomicInteger();
        private volatile boolean invalidated;

        private Page(SnapshotIterator<?> pin, Page source) {
            this.source = source;
            this.pin = pin;
            x0 = source.x0;
            z0 = source.z0;
            masks = source.masks;
        }

        private Page(SnapshotIterator<?> pin, double x0, double z0, long[] masks) {
            source = this;
            this.pin = pin;
            this.x0 = x0;
            this.z0 = z0;
            this.masks = masks;
        }

        /** Counts linear walks until masks for a separately ordered class bucket are worth building. */
        static Page unbuilt(SnapshotIterator<?> pin) {
            var page = new Page(pin, 0, 0, null);
            page.invalidated = true;
            return page;
        }

        static Page build(SnapshotIterator<?> pin, Function<Object, Footprint> footprint) {
            int size = pin.snapshotSize(), first = 0;
            Footprint anchor;
            for (;;) {
                if (first == size) return new Page(pin, 0, 0, null);
                anchor = footprint.apply(pin.at(first));
                if (anchor != null && !anchor.escaped) break;
                first++;
            }
            double x0 = origin(anchor.minX * 0.5 + anchor.maxX * 0.5);
            double z0 = origin(anchor.minZ * 0.5 + anchor.maxZ * 0.5);
            var masks = new long[((size - 1) / Long.SIZE + 1) * STRIDE];
            var page = new Page(pin, x0, z0, masks);
            for (int ordinal = 0; ordinal < size; ordinal++) {
                Footprint bounds = ordinal < first ? null : ordinal == first ? anchor : footprint.apply(pin.at(ordinal));
                int word = (ordinal >>> 6) * STRIDE;
                long bit = 1L << ordinal;
                // Subscribe before setting any rejection bits. A racing escape either sees
                // this page (even before cache publication) or makes this ordinal live.
                if (bounds == null || !bounds.watch(page)) {
                    // Special actors, outliers, and anything not registered to this window stay live.
                    masks[word + 2 * SLABS] |= bit;
                } else {
                    for (int x = slab(bounds.minX, x0), last = slab(bounds.maxX, x0); x <= last; x++) {
                        masks[word + x] |= bit;
                    }
                    for (int z = slab(bounds.minZ, z0), last = slab(bounds.maxZ, z0); z <= last; z++) {
                        masks[word + SLABS + z] |= bit;
                    }
                }
            }
            return page;
        }

        private boolean describes(SnapshotIterator<?> pin) {
            return !source.invalidated && pin.sameSnapshot(this.pin);
        }

        /** Exactly one reader is told to replace an unusable page; the others need not wait. */
        private boolean buildDue() {
            return linearWalks.get() < BUILD_AFTER && linearWalks.incrementAndGet() == BUILD_AFTER;
        }

        /** Every slab is selected, so the masks could not reject anything. */
        private boolean covers(AABB query) {
            return slab(query.minX, x0) == 0 && slab(query.maxX, x0) == SLABS - 1
                    && slab(query.minZ, z0) == 0 && slab(query.maxZ, z0) == SLABS - 1;
        }

        private static double origin(double center) {
            return Math.floor(center / (2 * SLABS)) * (2 * SLABS);
        }

        private static int slab(double coordinate, double origin) {
            return Math.clamp((int) ((coordinate - origin) * 0.5), 0, SLABS - 1);
        }

        private long matches(int word, int xFirst, int xLast, int zFirst, int zLast) {
            int base = word * STRIDE;
            long x = masks[base + xFirst];
            for (int i = xFirst + 1; i <= xLast; i++) x |= masks[base + i];
            long z = masks[base + SLABS + zFirst];
            for (int i = zFirst + 1; i <= zLast; i++) z |= masks[base + SLABS + i];
            return (x & z) | masks[base + 2 * SLABS];
        }
    }

    static final class Cursor<T> implements Iterator<T> {
        private final ConcurrentList<?> list;
        private final Page page;
        private final SnapshotIterator<T> pin;
        private final int xFirst, xLast, zFirst, zLast;
        private int ordinal, word = -1;
        private long matches; // Candidates of the current word that have not been returned yet.
        private boolean linear;

        Cursor(ConcurrentList<?> list, Page page, SnapshotIterator<T> pin, AABB query) {
            this.list = list;
            this.page = page;
            this.pin = pin;
            xFirst = Page.slab(query.minX, page.x0);
            xLast = Page.slab(query.maxX, page.x0);
            zFirst = Page.slab(query.minZ, page.z0);
            zLast = Page.slab(query.maxZ, page.z0);
        }

        @Override
        public boolean hasNext() {
            if (!linear) {
                // Recheck before every candidate and before reporting exhaustion. Skipped
                // ordinals are only committed when next() returns one from the original pin.
                if (!stale()) return matches != 0 || nextWord();
                linear = true;
            }
            return ordinal < pin.snapshotSize();
        }

        private boolean stale() {
            return page.invalidated || !list.isCurrentSnapshot(pin);
        }

        private boolean nextWord() {
            for (int last = (pin.snapshotSize() - 1) >>> 6; word < last; ) {
                matches = page.matches(++word, xFirst, xLast, zFirst, zLast);
                if (matches != 0) return true;
            }
            return false;
        }

        @Override
        public T next() {
            if (matches == 0 || linear || stale()) {
                if (!hasNext()) throw new NoSuchElementException();
                if (linear) return pin.at(ordinal++);
            }
            int found = (word << 6) + Long.numberOfTrailingZeros(matches);
            matches &= matches - 1;
            ordinal = found + 1;
            return pin.at(found);
        }
    }
}
