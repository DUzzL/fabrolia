package com.axalotl.fabrolia.common.regions.crowd;

import java.util.Arrays;

/** Owner-confined builder for a contact DAG. Do not reset a sealed plan while a window is using it. */
public final class ContactPlan {
    public static final int CELL_BLOCKS = 2;
    // Pad the broad phase by more than a double ULP across the whole int block domain.
    // E.g. 6 - nextDown(2) rounds to 4, but floor(x/2) would put the two writers
    // three cells apart. The exact contact test still uses the unpadded reach.
    private static final double CELLS_PER_BLOCK = (1.0 - 0x1.0p-20) / CELL_BLOCKS;
    static final int PRIORITY_MIN_NODES = 64;
    static final int RETAINED_NODES = 4096;
    private static final int MAX_CONTACT_PROBES = 16;
    static final double MAX_RADIUS = 16.0;

    private final int radius;
    private final int reach;
    private final int maxNeighbours;
    private final int retention;
    private Storage retained;
    private Storage data;
    private int size;
    private int written;
    private int edges;
    private int criticalPath;
    private int minCellX, maxCellX, minCellZ, maxCellZ;
    private int stride;
    private boolean hasPositions;
    private boolean cellOnlyNodes;
    private int partners;
    private int resources;
    private int hubs;
    private boolean linked;
    private boolean sealed;

    /** Cells half the reach wide: every pair in one cell is in contact, so a cell is a chain. */
    public ContactPlan() {
        this(2);
    }

    public ContactPlan(int radius) {
        this(radius, RETAINED_NODES);
    }

    ContactPlan(int radius, int retention) {
        if (radius != 1 && radius != 2) throw new IllegalArgumentException("Expected contact radius 1 or 2");
        this.retention = retention;
        this.radius = radius;
        reach = radius * CELL_BLOCKS;
        int diameter = 2 * radius + 1;
        maxNeighbours = diameter * diameter;
        retained = new Storage(0, maxNeighbours);
        data = retained;
    }

    /** Begins building a new plan; reset(0) drops any oversized buffers once the plan is idle. */
    public void reset(int nodes) {
        if (nodes < 0) throw new IllegalArgumentException("Negative node count: " + nodes);
        if (nodes == 0) {
            data = retained;
        } else if (data.cells.length < nodes) {
            if (nodes <= retention) {
                retained = new Storage(Math.max(nodes, Integer.highestOneBit(nodes - 1) * 2), maxNeighbours);
                data = retained;
            } else {
                data = new Storage(nodes, maxNeighbours);
            }
        }
        size = nodes;
        written = 0;
        edges = 0;
        criticalPath = 0;
        minCellX = minCellZ = Integer.MAX_VALUE;
        maxCellX = maxCellZ = Integer.MIN_VALUE;
        hasPositions = false;
        cellOnlyNodes = false;
        partners = 0;
        resources = 0;
        hubs = 0;
        linked = false;
        sealed = false;
    }

    /** Supplies one node in list order, with coordinates already divided into contact cells. */
    public void node(int node, int cellX, int cellZ) {
        addNode(node, cellX, cellZ);
        data.x[node] = Double.NaN;
        cellOnlyNodes = true;
    }

    /** Supplies raw block coordinates. Pairs beyond {@code radius * CELL_BLOCKS} on either axis may be skipped. */
    public void nodeAt(int node, double x, double z) {
        addNode(node, cell(x), cell(z));
        data.x[node] = x;
        data.z[node] = z;
        hasPositions = true;
    }

    boolean hasPositions() {
        return hasPositions && !cellOnlyNodes;
    }

    /** One live target per body, captured before any helper starts. All bodies with one target follow list order. */
    void partner(int node, int target) {
        if (sealed || written != size || !hasPositions() || radius != 2 || size < PRIORITY_MIN_NODES
                || node < 0 || node >= size || target < 0 || target >= size || node == target) {
            throw new IllegalArgumentException("Invalid partner declaration");
        }
        if (partners == 0) data.preparePartners(size);
        if (data.partner[node] != 0) throw new IllegalStateException("Partner already declared for node " + node);
        data.partner[node] = target + 1;
        partners++;
    }

    /** Orders two nodes in list order wherever they stand. Both may already be related. */
    void link(int a, int b) {
        requireExtras();
        if (a < 0 || a >= size || b < 0 || b >= size || a == b) throw new IllegalArgumentException("Invalid link");
        prepareLinks();
        data.addLink(Math.min(a, b), Math.max(a, b));
    }

    /**
     * Keeps list order between all nodes that start within {@code radius} plan blocks of something
     * they can compete for, such as an item on the ground.
     */
    void resource(double x, double z, double radius) {
        requireExtras();
        if (!(radius >= 0 && radius <= MAX_RADIUS)) throw new IllegalArgumentException("Invalid radius: " + radius);
        data.addResource(resources++, x, z, radius);
    }

    /** Orders one node against everything that starts within {@code radius} plan blocks of it. */
    void hub(int node, double radius) {
        requireExtras();
        if (node < 0 || node >= size || !(radius >= 0 && radius <= MAX_RADIUS)) {
            throw new IllegalArgumentException("Invalid hub: " + node + ", " + radius);
        }
        data.addHub(hubs++, node, radius);
    }

    private void requireExtras() {
        if (sealed || written != size || !hasPositions() || size < PRIORITY_MIN_NODES) {
            throw new IllegalStateException("Extra orderings need a complete, positioned plan of at least "
                    + PRIORITY_MIN_NODES + " nodes");
        }
    }

    private void prepareLinks() {
        if (linked) return;
        linked = true;
        data.clearLinks(size);
    }

    private void addNode(int node, int cellX, int cellZ) {
        if (sealed || node != written || node >= size) {
            throw new IllegalStateException("Expected next contact node " + written + " of " + size + ", got " + node);
        }
        minCellX = Math.min(minCellX, cellX);
        maxCellX = Math.max(maxCellX, cellX);
        minCellZ = Math.min(minCellZ, cellZ);
        maxCellZ = Math.max(maxCellZ, cellZ);
        data.cells[written++] = key(cellX, cellZ);
    }

    public void seal() {
        if (sealed || written != size) throw new IllegalStateException("Contact plan is not ready to seal");
        // The retained table may be bigger than this window. Probe only the prefix needed here.
        int tableSize = size == 0 ? 0 : Math.max(2, Integer.highestOneBit(size - 1) * 4);
        // Contiguous crowds can index cells directly in the same storage.
        // Include the whole probe halo and bound each factor before multiplying:
        // the span between extreme signed coordinates can be 2^32.
        stride = 0;
        if (size >= PRIORITY_MIN_NODES) {
            long width = (long) maxCellZ - minCellZ + 1 + 2 * radius;
            long height = (long) maxCellX - minCellX + 1 + 2 * radius;
            if (width <= tableSize && height <= tableSize / width) {
                stride = (int) width;
                tableSize = (int) (height * width);
            }
        }
        Arrays.fill(data.occupied, 0, tableSize, false);
        Arrays.fill(data.nearest, 0, tableSize, 0);
        int mask = tableSize - 1;
        for (int node = 0; node < size; node++) {
            long cell = data.cells[node];
            int slot = slot(cell, mask);
            data.occupied[slot] = true;
            data.keys[slot] = cell;
            data.nodeSlot[node] = slot;
        }
        if (size < PRIORITY_MIN_NODES) buildForward(mask);
        else buildReverse(mask);
        data.head[size] = 0;
        sealed = true;
    }

    // Keep the previous release order for the small FIFO windows.
    private void buildForward(int mask) {
        Arrays.fill(data.head, 0, size, 0);
        int neighbours = 0;
        for (int node = 0; node < size; node++) {
            int own = data.nodeSlot[node];
            if (data.nearest[own] == 0) neighbours = cacheNeighbours(own, mask, neighbours);
            int pending = 0;
            int depth = 1;
            for (int at = data.neighbourStart[own], end = data.neighbourEnd[own]; at < end; at++) {
                int from = firstContact(node, data.neighbours[at]);
                if (from < 0) continue;
                // Both ordinals fit in one byte on the small-window path.
                data.to[edges++] = (from << 8) | node;
                data.head[from]++;
                pending++;
                depth = Math.max(depth, data.depth[from] + 1);
            }
            data.nextInCell[node] = data.nearest[own] - 1;
            data.nearest[own] = node + 1;
            data.pending[node] = pending;
            data.depth[node] = depth;
            criticalPath = Math.max(criticalPath, depth);
        }
        // The neighbour cache is dead now. Group the arcs by source into
        // that scratch, with the most recently added successor visited first.
        int cursor = edges;
        for (int i = 0; i < size; i++) {
            cursor -= data.head[i];
            data.head[i] = cursor;
        }
        for (int i = 0; i < edges; i++) {
            int pair = data.to[i];
            data.neighbours[data.head[pair >>> 8]++] = pair & 0xff;
        }
        data.successors = data.neighbours;
    }

    /** Chains each target with all bodies that declared it, in list order. */
    private void linkPartners() {
        // depth is scratch until the reverse pass: the last writer seen so far, plus one.
        Arrays.fill(data.depth, 0, size, 0);
        for (int writer = 0; writer < size; writer++) {
            int target = data.partner[writer] - 1;
            if (target < 0) continue;
            int previous = data.depth[target] - 1;
            data.depth[target] = writer + 1;
            if (previous < target && target < writer) {
                if (previous >= 0) data.addLink(previous, target);
                data.addLink(target, writer);
            } else if (previous >= 0) {
                data.addLink(previous, writer);
            }
        }
        for (int target = 0; target < size; target++) {
            int last = data.depth[target] - 1;
            if (last >= 0 && last < target) data.addLink(last, target);
        }
    }

    /** A cell is a chain, so its nearest earlier and later members order a hub against all of it. */
    private void indexHubs(int mask) {
        for (int h = 0; h < hubs; h++) {
            int hub = data.hubNode[h];
            double x = data.x[hub], z = data.z[hub], radius = data.hubRadius[h];
            int x0 = Math.max(minCellX, cell(x - radius)), x1 = Math.min(maxCellX, cell(x + radius));
            int z0 = Math.max(minCellZ, cell(z - radius)), z1 = Math.min(maxCellZ, cell(z + radius));
            for (int cx = x0; cx <= x1; cx++) {
                for (int cz = z0; cz <= z1; cz++) {
                    int after = -1;
                    int i = data.nearest[slot(key(cx, cz), mask)] - 1;
                    for (; i > hub; i = data.nextInCell[i]) after = i;
                    if (i == hub) i = data.nextInCell[i];
                    if (after >= 0) data.addLink(hub, after);
                    if (i >= 0) data.addLink(i, hub);
                }
            }
        }
    }

    /** Chains the nodes around each declared resource. Nodes in other cells cannot reach it. */
    private void indexResources(int mask) {
        for (int r = 0; r < resources; r++) {
            double x = data.resourceX[r], z = data.resourceZ[r], radius = data.resourceRadius[r];
            // Clamping keeps a coordinate outside the crowd from walking an empty grid.
            int x0 = Math.max(minCellX, cell(x - radius)), x1 = Math.min(maxCellX, cell(x + radius));
            int z0 = Math.max(minCellZ, cell(z - radius)), z1 = Math.min(maxCellZ, cell(z + radius));
            int found = 0;
            for (int cx = x0; cx <= x1; cx++) {
                for (int cz = z0; cz <= z1; cz++) {
                    for (int i = data.nearest[slot(key(cx, cz), mask)] - 1; i >= 0; i = data.nextInCell[i]) {
                        if (Math.abs(data.x[i] - x) <= radius && Math.abs(data.z[i] - z) <= radius) {
                            data.neighbours[found++] = i; // Scratch until the first neighbourhood is cached.
                        }
                    }
                }
            }
            if (found < 2) continue;
            Arrays.sort(data.neighbours, 0, found);
            for (int i = 1; i < found; i++) data.addLink(data.neighbours[i - 1], data.neighbours[i]);
        }
    }

    private static int cell(double coordinate) {
        return (int) Math.floor(coordinate * CELLS_PER_BLOCK);
    }

    // Link to the first later contact in each cell. The same-cell chain reaches all later
    // contacts in that cell, so even with pruning no contact pair loses its ordering.
    private void buildReverse(int mask) {
        if (partners != 0) {
            prepareLinks();
            linkPartners();
        }
        if (resources != 0 || hubs != 0) {
            prepareLinks();
            // nearest and nextInCell are scratch until the reverse pass.
            for (int i = 0; i < size; i++) {
                int slot = data.nodeSlot[i];
                data.nextInCell[i] = data.nearest[slot] - 1;
                data.nearest[slot] = i + 1;
            }
            indexResources(mask);
            indexHubs(mask);
            for (int i = 0; i < size; i++) data.nearest[data.nodeSlot[i]] = 0;
        }
        Arrays.fill(data.pending, 0, size, 0);
        int neighbours = 0;
        for (int node = size - 1; node >= 0; node--) {
            int own = data.nodeSlot[node];
            if (data.nearest[own] == 0) neighbours = cacheNeighbours(own, mask, neighbours);
            int first = edges;
            int depth = 1;
            for (int at = data.neighbourStart[own], end = data.neighbourEnd[own]; at < end; at++) {
                int to = firstContact(node, data.neighbours[at]);
                if (to < 0) continue;
                data.to[edges++] = to;
                data.pending[to]++;
                depth = Math.max(depth, data.depth[to] + 1);
            }
            data.depth[node] = depth;
            if (linked) {
                for (int link = data.linkHead[node]; link != 0; link = data.links[link]) {
                    addSuccessor(node, first, data.links[link - 1]);
                }
            }
            data.head[node] = edges;
            data.nextInCell[node] = data.nearest[own] - 1;
            data.nearest[own] = node + 1;
            criticalPath = Math.max(criticalPath, data.depth[node]);
        }
        data.successors = data.to;
    }

    private void addSuccessor(int node, int first, int encoded) {
        int target = encoded - 1;
        for (int e = first; e < edges; e++) {
            if (data.to[e] == target) return;
        }
        // Leave enough space for the standard fanout of all remaining nodes.
        int needed = edges + 1 + node * maxNeighbours;
        if (needed > data.to.length) {
            int length = Math.max(needed, data.to.length + data.to.length / 2);
            data.to = Arrays.copyOf(data.to, length);
        }
        data.to[edges++] = target;
        data.pending[target]++;
        data.depth[node] = Math.max(data.depth[node], data.depth[target] + 1);
    }

    public int size() {
        return size;
    }

    /** Number of edges in the sealed plan. */
    public int edgeCount() {
        return edges;
    }

    /** Maximum number of bodies on one dependency chain in the sealed plan, or zero if empty. */
    public int criticalPathLength() {
        return criticalPath;
    }

    void requireSealed() {
        if (!sealed) throw new IllegalStateException("Contact plan has not been sealed");
    }

    int pending(int node) {
        return data.pending[node];
    }

    // Only the reverse build supplies ready priority.
    int reverseDepth(int node) {
        return data.depth[node];
    }

    // Walk [edgeStart, edgeEnd) backwards: the reverse build emits a
    // contiguous run per source. No pointer chase in the completion gate.
    int edgeStart(int node) {
        return data.head[node + 1];
    }

    int edgeEnd(int node) {
        return data.head[node];
    }

    int successor(int edge) {
        return data.successors[edge];
    }

    private int firstContact(int node, int neighbour) {
        int other = data.nearest[neighbour & Integer.MAX_VALUE] - 1;
        if (neighbour >= 0 || other < 0) return other;

        double x = data.x[node];
        double z = data.z[node];
        if (Double.isNaN(x)) return other; // Cell-only nodes conservatively touch all neighbours.
        for (int probes = 0; probes < MAX_CONTACT_PROBES && other >= 0; probes++) {
            double otherX = data.x[other];
            if (Double.isNaN(otherX) || !(Math.abs(x - otherX) > reach || Math.abs(z - data.z[other]) > reach)) {
                return other;
            }
            other = data.nextInCell[other];
        }
        // Keep the next untested node: its same-cell chain covers every remaining candidate.
        return other;
    }

    private int cacheNeighbours(int own, int mask, int end) {
        long cell = data.keys[own];
        int x = (int) (cell >> 32);
        int z = (int) cell;
        int minX = (int) Math.max(-radius, (long) Integer.MIN_VALUE - x);
        int maxX = (int) Math.min(radius, (long) Integer.MAX_VALUE - x);
        int minZ = (int) Math.max(-radius, (long) Integer.MIN_VALUE - z);
        int maxZ = (int) Math.min(radius, (long) Integer.MAX_VALUE - z);
        data.neighbourStart[own] = end;
        // Every offset names a distinct cell and a node belongs to only one cell: no duplicate edges.
        for (int dx = minX; dx <= maxX; dx++) {
            for (int dz = minZ; dz <= maxZ; dz++) {
                int neighbour = slot(key(x + dx, z + dz), mask);
                if (data.occupied[neighbour]) {
                    // Inner cells are wholly within reach. Only the outer ring can miss.
                    if (hasPositions && (Math.abs(dx) == radius || Math.abs(dz) == radius)) {
                        neighbour |= Integer.MIN_VALUE;
                    }
                    data.neighbours[end++] = neighbour;
                }
            }
        }
        data.neighbourEnd[own] = end;
        return end;
    }

    private int slot(long key, int mask) {
        if (stride != 0) {
            int row = (int) (key >> 32) - minCellX + radius;
            int col = (int) key - minCellZ + radius;
            return row * stride + col;
        }
        long mixed = (key ^ (key >>> 33)) * 0xff51afd7ed558ccdL;
        int slot = (int) (mixed ^ (mixed >>> 33)) & mask;
        while (data.occupied[slot] && data.keys[slot] != key) {
            slot = (slot + 1) & mask;
        }
        return slot;
    }

    private static long key(int x, int z) {
        return ((long) x << 32) | Integer.toUnsignedLong(z);
    }

    private static final class Storage {
        final long[] cells;
        final double[] x;
        final double[] z;
        final long[] keys;
        final boolean[] occupied;
        final int[] nearest;
        final int[] nodeSlot;
        final int[] nextInCell;
        final int[] neighbourStart;
        final int[] neighbourEnd;
        final int[] neighbours;
        final int[] head;
        final int[] pending;
        final int[] depth;
        int[] successors;
        int[] to;
        int[] partner;
        // Extra successors per node: (successor + 1, index of the previous entry's link).
        int[] linkHead;
        int[] links;
        int linksUsed;
        double[] resourceX, resourceZ, resourceRadius;
        int[] hubNode;
        double[] hubRadius;

        void clearLinks(int size) {
            if (linkHead == null) {
                linkHead = new int[cells.length];
                links = new int[64];
            } else {
                Arrays.fill(linkHead, 0, size, 0);
            }
            linksUsed = 0;
        }

        void addLink(int from, int to) {
            if (linksUsed == links.length) links = Arrays.copyOf(links, links.length * 2);
            links[linksUsed] = to + 1;
            links[linksUsed + 1] = linkHead[from];
            linkHead[from] = linksUsed + 1;
            linksUsed += 2;
        }

        void addResource(int index, double x, double z, double radius) {
            if (resourceX == null || index == resourceX.length) {
                int length = Math.max(16, 2 * index);
                resourceX = index == 0 ? new double[length] : Arrays.copyOf(resourceX, length);
                resourceZ = index == 0 ? new double[length] : Arrays.copyOf(resourceZ, length);
                resourceRadius = index == 0 ? new double[length] : Arrays.copyOf(resourceRadius, length);
            }
            resourceX[index] = x;
            resourceZ[index] = z;
            resourceRadius[index] = radius;
        }

        void addHub(int index, int node, double radius) {
            if (hubNode == null || index == hubNode.length) {
                int length = Math.max(16, 2 * index);
                hubNode = index == 0 ? new int[length] : Arrays.copyOf(hubNode, length);
                hubRadius = index == 0 ? new double[length] : Arrays.copyOf(hubRadius, length);
            }
            hubNode[index] = node;
            hubRadius[index] = radius;
        }

        void preparePartners(int size) {
            if (partner == null) {
                partner = new int[cells.length];
            } else {
                Arrays.fill(partner, 0, size, 0);
            }
        }

        Storage(int capacity, int maxNeighbours) {
            int maxEdges = Math.multiplyExact(capacity, maxNeighbours);
            int tableSize = capacity == 0 ? 0 : Math.max(2, Integer.highestOneBit(capacity - 1) * 4);
            cells = new long[capacity];
            x = new double[capacity];
            z = new double[capacity];
            keys = new long[tableSize];
            occupied = new boolean[tableSize];
            nearest = new int[tableSize];
            nodeSlot = new int[capacity];
            nextInCell = new int[capacity];
            neighbourStart = new int[tableSize];
            neighbourEnd = new int[tableSize];
            neighbours = new int[maxEdges];
            head = new int[capacity + 1];
            pending = new int[capacity];
            depth = new int[capacity];
            to = new int[maxEdges];
        }
    }
}
