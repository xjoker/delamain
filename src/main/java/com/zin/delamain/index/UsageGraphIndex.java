package com.zin.delamain.index;

import jadx.api.JavaClass;
import jadx.api.JavaField;
import jadx.api.JavaMethod;
import jadx.api.JavaNode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Precomputed, immutable class-level usage (reverse-reference) graph.
 *
 * <p><b>Why this exists.</b> An APK is immutable once loaded, so "who references class X"
 * never changes. The legacy path computed it per query via {@code JavaClass.getUseIn()} plus
 * decompiling every referencing class to resolve precise lines — O(callers) work that took
 * &gt;60s for heavily-referenced classes. A warmup probe proved that after Phase-1 decompile,
 * raw {@code getUseIn()} costs ~2µs/class, so the entire reverse graph (~2.1M edges for a
 * 237k-class APK) can be harvested in ~0.5s and persisted in ~25MB. Runtime xref then becomes
 * a pure array lookup.</p>
 *
 * <h2>ID model</h2>
 * This index owns its own deterministic {@code class → int id} mapping derived from a
 * caller-supplied list sorted by full name (id = index in that list). The same sort order is
 * used at build time and at persistent-restore time, so stored edge ids always map back to the
 * same classes for a given APK (keyed by input hash in {@link UsageGraphStore}).
 *
 * <h2>Thread safety</h2>
 * Built once during warmup Phase 3 (or restored from disk), then read-only. {@code volatile}
 * publication makes the fully-built arrays visible to reader threads. Lookups are lock-free.
 */
public final class UsageGraphIndex {

    private static final Logger logger = LoggerFactory.getLogger(UsageGraphIndex.class);

    /** Immutable ID mapping built before edge harvesting or restore; never read directly by queries. */
    private static final class IdMapping {
        final JavaClass[] idToClass;
        final IdentityHashMap<JavaClass, Integer> classToId;

        IdMapping(JavaClass[] idToClass, IdentityHashMap<JavaClass, Integer> classToId) {
            this.idToClass = idToClass;
            this.classToId = classToId;
        }
    }

    /**
     * Immutable, self-consistent graph snapshot published atomically via a single volatile
     * reference. Concurrent readers grab {@code snapshot} once and therefore can never observe
     * newly assigned class IDs mixed with stale adjacency lists from a previous APK/build.
     */
    private static final class Snapshot {
        final JavaClass[] idToClass;
        final IdentityHashMap<JavaClass, Integer> classToId;
        final int[][] classToReferrers;
        final int[][] classToCallees;
        final long edgeCount;

        Snapshot(JavaClass[] idToClass,
                 IdentityHashMap<JavaClass, Integer> classToId,
                 int[][] classToReferrers,
                 int[][] classToCallees,
                 long edgeCount) {
            this.idToClass = idToClass;
            this.classToId = classToId;
            this.classToReferrers = classToReferrers;
            this.classToCallees = classToCallees;
            this.edgeCount = edgeCount;
        }
    }

    private static volatile Snapshot snapshot = null;
    private static volatile IdMapping pendingIds = null;

    private UsageGraphIndex() {}

    public static boolean isReady() {
        return snapshot != null;
    }

    public static int classCount() {
        Snapshot s = snapshot;
        if (s != null) {
            return s.idToClass.length;
        }
        IdMapping p = pendingIds;
        return p == null ? 0 : p.idToClass.length;
    }

    public static long edgeCount() {
        Snapshot s = snapshot;
        return s == null ? 0 : s.edgeCount;
    }

    private static IdMapping buildIdMapping(List<JavaClass> sortedClasses) {
        int n = sortedClasses.size();
        JavaClass[] id2c = new JavaClass[n];
        IdentityHashMap<JavaClass, Integer> c2id = new IdentityHashMap<>(n * 2);
        for (int i = 0; i < n; i++) {
            JavaClass c = sortedClasses.get(i);
            id2c[i] = c;
            c2id.put(c, i);
        }
        return new IdMapping(id2c, c2id);
    }

    /**
     * Builds the deterministic id mapping from the given classes (must be sorted by full name)
     * into a staging slot WITHOUT modifying any currently-published {@link Snapshot}. Used on
     * the persistent-restore path so that loaded edge ids resolve against the current session's
     * classes while concurrent readers continue seeing a consistent snapshot until atomic swap.
     */
    public static void assignIds(List<JavaClass> sortedClasses) {
        pendingIds = buildIdMapping(sortedClasses);
    }

    /**
     * Harvests the full class-level reverse graph from {@code getUseIn()} into a fresh
     * {@link Snapshot} and publishes it atomically.
     *
     * @param sortedClasses classes sorted by full name (stable id order)
     */
    public static void build(List<JavaClass> sortedClasses) {
        long t0 = System.nanoTime();
        IdMapping ids = buildIdMapping(sortedClasses);
        IdentityHashMap<JavaClass, Integer> c2id = ids.classToId;
        int n = sortedClasses.size();
        int[][] adj = new int[n][];
        long edges = 0;

        // Reusable buffer for distinct source ids per target.
        for (int t = 0; t < n; t++) {
            JavaClass target = sortedClasses.get(t);
            List<JavaNode> uses;
            try {
                uses = target.getUseIn();
            } catch (Exception e) {
                adj[t] = EMPTY;
                continue;
            }
            if (uses == null || uses.isEmpty()) {
                adj[t] = EMPTY;
                continue;
            }
            // Collect distinct declaring-class ids of referencing nodes.
            int[] tmp = new int[uses.size()];
            int k = 0;
            for (JavaNode u : uses) {
                JavaClass src = declaringClassOf(u);
                if (src == null) continue;
                Integer sid = c2id.get(src);
                if (sid == null) continue;       // referrer outside the indexed set
                if (sid == t) continue;          // ignore self-reference
                tmp[k++] = sid;
            }
            adj[t] = dedupSorted(tmp, k);
            edges += adj[t].length;
        }

        int[][] callees = transpose(adj, n);
        Snapshot next = new Snapshot(ids.idToClass, ids.classToId, adj, callees, edges);
        pendingIds = ids;
        snapshot = next;
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        logger.info("[JAI] UsageGraphIndex built: {} classes, {} edges (+ transpose) in {} ms", n, edges, ms);
    }

    /** Returns the classes that reference {@code target}, or null if the index is not ready. */
    public static List<JavaClass> referrersOf(JavaClass target) {
        Snapshot s = snapshot;
        if (s == null) return null;
        Integer tid = s.classToId.get(target);
        if (tid == null) return null;
        int[] refs = s.classToReferrers[tid];
        List<JavaClass> out = new ArrayList<>(refs.length);
        for (int sid : refs) {
            if (sid >= 0 && sid < s.idToClass.length && s.idToClass[sid] != null) out.add(s.idToClass[sid]);
        }
        return out;
    }

    /**
     * Multi-hop reverse-reachability ("who can reach this class") via BFS over the precomputed
     * graph — instant, no decompile. Answers the core RE question "what call paths lead to X".
     *
     * @param target    the class to trace callers of
     * @param maxDepth  hop limit (1 = direct callers)
     * @param maxNodes  safety cap on total discovered classes
     * @return layered result with per-depth class lists, or null if index not ready / unknown class
     */
    public static Map<String, Object> callersChain(JavaClass target, int maxDepth, int maxNodes) {
        Snapshot s = snapshot;
        if (s == null) return null;
        return chain(s, target, s.classToReferrers, maxDepth, maxNodes, "callers");
    }

    /**
     * Forward multi-hop reachability ("what this class transitively calls/references") via BFS
     * over the transposed graph — the data-flow-direction counterpart of {@link #callersChain}.
     */
    public static Map<String, Object> calleesChain(JavaClass target, int maxDepth, int maxNodes) {
        Snapshot s = snapshot;
        if (s == null) return null;
        return chain(s, target, s.classToCallees, maxDepth, maxNodes, "callees");
    }

    private static Map<String, Object> chain(Snapshot snap, JavaClass target, int[][] adj, int maxDepth, int maxNodes, String direction) {
        IdentityHashMap<JavaClass, Integer> c2id = snap.classToId;
        JavaClass[] id2c = snap.idToClass;
        if (c2id == null || adj == null || id2c == null) return null;
        Integer start = c2id.get(target);
        if (start == null) return null;

        java.util.BitSet visited = new java.util.BitSet(id2c.length);
        visited.set(start);
        List<Map<String, Object>> layers = new ArrayList<>();
        int[] frontier = {start};
        int discovered = 0;
        boolean truncated = false;

        for (int depth = 1; depth <= maxDepth && frontier.length > 0; depth++) {
            // Collect distinct unvisited referrers of the whole frontier.
            java.util.BitSet nextBits = new java.util.BitSet(id2c.length);
            for (int f : frontier) {
                int[] refs = adj[f];
                if (refs == null) continue;
                for (int s : refs) {
                    if (!visited.get(s)) nextBits.set(s);
                }
            }
            if (nextBits.isEmpty()) break;

            List<String> names = new ArrayList<>();
            int[] nextFrontier = new int[nextBits.cardinality()];
            int fi = 0;
            for (int s = nextBits.nextSetBit(0); s >= 0; s = nextBits.nextSetBit(s + 1)) {
                visited.set(s);
                nextFrontier[fi++] = s;
                discovered++;
                if (discovered <= maxNodes && id2c[s] != null) {
                    names.add(id2c[s].getFullName());
                }
                if (discovered >= maxNodes) { truncated = true; break; }
            }
            Map<String, Object> layer = new java.util.HashMap<>();
            layer.put("depth", depth);
            layer.put("count", names.size());
            layer.put("classes", names);
            layers.add(layer);
            if (truncated) break;
            frontier = (fi == nextFrontier.length) ? nextFrontier : Arrays.copyOf(nextFrontier, fi);
        }

        Map<String, Object> out = new java.util.HashMap<>();
        out.put("target", target.getFullName());
        out.put("direction", direction);
        out.put("max_depth", maxDepth);
        out.put("callers".equals(direction) ? "total_callers" : "total_callees", discovered);
        out.put("truncated", truncated);
        out.put("layers", layers);
        out.put("via", "usage-graph");
        out.put("resolution", "class-level");
        return out;
    }

    /** Returns the classes that {@code target} references ("what X calls"), or null if not ready. */
    public static List<JavaClass> calleesOf(JavaClass target) {
        Snapshot s = snapshot;
        if (s == null) return null;
        Integer tid = s.classToId.get(target);
        if (tid == null) return null;
        int[] callees = s.classToCallees[tid];
        List<JavaClass> out = new ArrayList<>(callees.length);
        for (int sid : callees) {
            if (sid >= 0 && sid < s.idToClass.length && s.idToClass[sid] != null) out.add(s.idToClass[sid]);
        }
        return out;
    }

    /** Transpose an adjacency array: given target→referrers, produce src→callees. */
    private static int[][] transpose(int[][] adj, int n) {
        int[] outDeg = new int[n];
        for (int[] row : adj) {
            if (row == null) continue;
            for (int v : row) if (v >= 0 && v < n) outDeg[v]++;
        }
        int[][] inv = new int[n][];
        for (int i = 0; i < n; i++) inv[i] = new int[outDeg[i]];
        int[] pos = new int[n];
        for (int s = 0; s < n; s++) {
            int[] row = adj[s];
            if (row == null) continue;
            for (int t : row) if (t >= 0 && t < n) inv[t][pos[t]++] = s;
        }
        return inv;
    }

    // ----- persistence bridge -----

    /** Snapshot the raw adjacency for {@link UsageGraphStore#save}. */
    public static int[][] snapshotAdjacency() {
        Snapshot s = snapshot;
        return s == null ? null : s.classToReferrers;
    }

    /**
     * Restores edges from a persisted adjacency array using the given sorted class list, building
     * a fresh {@link Snapshot} and publishing it atomically.
     */
    public static boolean bulkRestore(List<JavaClass> sortedClasses, int[][] adj) {
        if (sortedClasses == null || adj == null || adj.length != sortedClasses.size()) {
            logger.warn("[JAI] UsageGraphIndex restore rejected: size mismatch (adj={}, classes={})",
                    adj == null ? -1 : adj.length, sortedClasses == null ? -1 : sortedClasses.size());
            return false;
        }
        IdMapping ids = buildIdMapping(sortedClasses);
        return publishRestoredSnapshot(ids, adj);
    }

    /**
     * Restores edges from a persisted adjacency array. {@link #assignIds} MUST have been called
     * with the same sorted class list first, and {@code adj.length} must equal the class count.
     */
    public static boolean bulkRestore(int[][] adj) {
        IdMapping ids = pendingIds;
        if (ids == null) {
            Snapshot existing = snapshot;
            if (existing != null) {
                ids = new IdMapping(existing.idToClass, existing.classToId);
            }
        }
        if (ids == null || adj == null || adj.length != ids.idToClass.length) {
            logger.warn("[JAI] UsageGraphIndex restore rejected: id mapping not ready or size mismatch "
                + "(adj={}, classes={})", adj == null ? -1 : adj.length, ids == null ? -1 : ids.idToClass.length);
            return false;
        }
        return publishRestoredSnapshot(ids, adj);
    }

    private static boolean publishRestoredSnapshot(IdMapping ids, int[][] adj) {
        long edges = 0;
        for (int[] row : adj) edges += (row == null ? 0 : row.length);
        int[][] callees = transpose(adj, ids.idToClass.length);
        Snapshot next = new Snapshot(ids.idToClass, ids.classToId, adj, callees, edges);
        pendingIds = ids;
        snapshot = next;
        logger.info("[JAI] UsageGraphIndex restored: {} classes, {} edges (+ transpose, fast-path)",
                ids.idToClass.length, edges);
        return true;
    }

    public static void clear() {
        snapshot = null;
        pendingIds = null;
    }

    /** Sort by RAW name — the basis used for stable, deobf-independent class ids. */
    public static List<JavaClass> sortByFullName(List<JavaClass> classes) {
        List<JavaClass> sorted = new ArrayList<>(classes);
        sorted.sort(Comparator.comparing(JavaClass::getRawName));
        return sorted;
    }

    public static Map<String, Object> getStats() {
        Snapshot s = snapshot;
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("ready", s != null);
        m.put("classes", s != null ? s.idToClass.length : classCount());
        m.put("edges", s != null ? s.edgeCount : 0L);
        return m;
    }

    // ----- helpers -----

    private static final int[] EMPTY = new int[0];

    private static JavaClass declaringClassOf(JavaNode node) {
        if (node instanceof JavaClass) return (JavaClass) node;
        if (node instanceof JavaMethod) return ((JavaMethod) node).getDeclaringClass();
        if (node instanceof JavaField) return ((JavaField) node).getDeclaringClass();
        return null;
    }

    /** Sorts the first {@code len} entries of {@code buf} and removes duplicates. */
    private static int[] dedupSorted(int[] buf, int len) {
        if (len == 0) return EMPTY;
        Arrays.sort(buf, 0, len);
        int w = 1;
        for (int i = 1; i < len; i++) {
            if (buf[i] != buf[w - 1]) buf[w++] = buf[i];
        }
        return Arrays.copyOf(buf, w);
    }
}
