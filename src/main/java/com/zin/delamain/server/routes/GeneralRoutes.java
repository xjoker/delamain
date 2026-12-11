package com.zin.delamain.server.routes;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;
import com.zin.delamain.core.ApkIdentity;
import com.zin.delamain.core.HeadlessJadxWrapper;
import com.zin.delamain.index.CodeContentIndex;
import com.zin.delamain.index.CodeStore;
import com.zin.delamain.index.UsageGraphIndex;
import com.zin.delamain.index.UsePlacesIndex;
import com.zin.delamain.index.WarmupManager;
import com.zin.delamain.index.shard.ContentShardIndex;
import com.zin.delamain.index.shard.TermLookupResult;
import com.zin.delamain.server.AuthConfig;
import com.zin.delamain.utils.ClassCacheManager;
import com.zin.delamain.utils.FridaTypeConverter;
import com.zin.delamain.utils.JadxApiAdapter;
import com.zin.delamain.utils.JadxSearchLock;

import io.javalin.Javalin;
import io.javalin.http.Context;

import jadx.api.JavaClass;
import jadx.api.JavaMethod;
import jadx.core.dex.instructions.args.ArgType;
import jadx.core.dex.instructions.args.PrimitiveType;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * General utility routes.
 *
 * Endpoints:
 *   GET /index-stats — unified snapshot of all internal indices
 *
 * Note: /health, /apk-info, /decompile-status are registered directly in DelamainServer.
 * GUI-only endpoints (handleHealth with plugin-specific info, handleGetCurrentClass,
 * handleGetSelectedText) are intentionally omitted in the headless version.
 */
public class GeneralRoutes {
    private static final Logger logger = LoggerFactory.getLogger(GeneralRoutes.class);
    private static final Gson GSON = new Gson();
    private final HeadlessJadxWrapper wrapper;

    public GeneralRoutes(HeadlessJadxWrapper wrapper) {
        this.wrapper = wrapper;
    }

    public void register(Javalin app, AuthConfig auth) {
        app.get("/index-stats", this::handleIndexStats);
        app.get("/native-surface", this::handleNativeSurface);
    }

    /**
     * GET /index-stats
     *
     * Returns a unified health snapshot of all internal plugin indices:
     * name indices (class/method/field), trigram content index, snapshot cache,
     * and a summary of the upstream code cache delegation.
     *
     * Useful for AI clients to decide whether trigram-based code search is warm
     * enough to use efficiently, or whether to fall back to metadata searches.
     */
    public void handleIndexStats(Context ctx) {
        try {
            Map<String, Object> response = new HashMap<>();

            // --- APK identity echo — states which APK the index numbers below actually belong to,
            // so one /index-stats call confirms identity (package/version/input_hash) and index
            // health together. Null-safe via ApkIdentity ({loaded:false} when nothing is loaded). ---
            response.put("apk_identity", ApkIdentity.build(wrapper));

            // --- Name indices (ClassCacheManager) ---
            response.put("name_indices", ClassCacheManager.getNameIndexStats());

            // --- Trigram content index (CodeContentIndex) ---
            response.put("trigram_index", CodeContentIndex.getStats());

            // --- Mmap shard content index (ContentShardIndex) — dual-build coverage, not yet
            // consulted by queries (Wave B). Exposed for real-machine coverage verification. ---
            response.put("shard_index", ContentShardIndex.getStats());

            // --- Prebaked-index manifest (see docs/prebaked-index.md) — tells the AI/operator
            // whether this index volume was fully built (shard index complete + manifest matches
            // the currently loaded APK's input hash), so a copied volume can be trusted for
            // FAST_RESTORE without re-running warmup. Read-only: never written from here. ---
            response.put("index_prebaked", readPrebakedManifest());

            // --- Xref readiness (class-level graph + precise use-places snippets) — tells the AI
            // whether to prefer class-level xref or wait rather than requesting expensive
            // snippet-level xref on a high-fanin class while the harvest is still warming. ---
            response.put("xref_readiness", buildXrefReadiness());

            // --- Snapshot cache (JadxApiAdapter) ---
            response.put("snapshot_cache", JadxApiAdapter.getSnapshotCacheStats());

            // --- Code cache (ClassCacheManager facade over JADX ICodeCache) ---
            Map<String, Object> codeCacheRaw = ClassCacheManager.getCodeCacheStats();
            Map<String, Object> codeCache = new HashMap<>();
            codeCache.put("class_index_size", codeCacheRaw.getOrDefault("class_index_size", 0));
            codeCache.put("delegates_to_jadx_icodecache",
                    codeCacheRaw.getOrDefault("delegates_to_jadx_icodecache", true));
            response.put("code_cache", codeCache);

            ctx.json(response);
        } catch (Exception e) {
            logger.error("Error: {}", e.getMessage(), e);
            ctx.status(500).json(Map.of("error", "Internal Error while handling index-stats request: " + e.getMessage()));
        }
    }

    /**
     * Reads the {@code <inputHash>.manifest.json} written by
     * {@code WarmupManager#writePrebakedManifest} for the currently loaded APK, if present.
     * Returns {@code complete=false} when no warmup has run yet, the manifest file is missing
     * (e.g. shard build still in progress or an older index volume without this feature), or its
     * {@code input_hash} does not match the currently loaded APK — any of which mean the caller
     * should not assume this index volume is a trustworthy prebaked copy.
     */
    // Public (not private) so WarmupManagerColdShardBuildTest can exercise it directly without
    // standing up a Javalin HTTP context.
    public Map<String, Object> readPrebakedManifest() {
        String currentHash = WarmupManager.getCurrentInputHash();
        if (currentHash == null) {
            return Map.of("complete", false, "reason", "no warmup has run yet for this APK");
        }
        Path manifestPath = WarmupManager.getIndexDir().resolve(currentHash + ".manifest.json");
        if (!Files.isRegularFile(manifestPath)) {
            return Map.of("complete", false, "reason", "manifest not found (shard build not finished yet, or older index volume)");
        }
        try {
            String json = Files.readString(manifestPath);
            Type mapType = new TypeToken<Map<String, Object>>() {}.getType();
            Map<String, Object> manifest = GSON.fromJson(json, mapType);
            if (manifest == null || !currentHash.equals(manifest.get("input_hash"))) {
                return Map.of("complete", false, "reason", "manifest input_hash does not match currently loaded APK");
            }
            Map<String, Object> result = new HashMap<>(manifest);
            result.put("complete", true);
            return result;
        } catch (JsonSyntaxException | java.io.IOException e) {
            logger.warn("Failed to read prebaked-index manifest {}: {}", manifestPath, e.getMessage());
            return Map.of("complete", false, "reason", "manifest unreadable: " + e.getMessage());
        }
    }

    /**
     * Xref readiness snapshot: whether class-level xref (the usage graph) and precise
     * snippet-level xref (the use-places harvest) are ready, built purely from existing static
     * readiness signals — no new state is introduced.
     *
     * <p>{@code class_level} tracks {@link UsageGraphIndex#isReady()}.
     * {@code precise_snippets} tracks {@link UsePlacesIndex#isReady()},
     * distinguishing "building" (the background harvest is running) from "skipped" (not ready
     * and not currently harvesting — e.g. degraded due to low heap, or not started yet). When
     * precise snippets are not ready, {@code live_fallback_cost} warns that a request for
     * {@code include_snippet=true} against a high-fanin class falls through to the live
     * (re-decompile) path and may be slow.
     */
    // Public (not private) so tests can exercise it directly without standing up a Javalin
    // HTTP context — mirrors readPrebakedManifest() above.
    public Map<String, Object> buildXrefReadiness() {
        Map<String, Object> xref = new HashMap<>();
        xref.put("class_level", UsageGraphIndex.isReady() ? "ready" : "building");

        boolean preciseReady = UsePlacesIndex.isReady();
        String preciseStatus = preciseReady ? "ready"
                : (UsePlacesIndex.isHarvesting() ? "building" : "skipped");
        xref.put("precise_snippets", preciseStatus);

        if (!preciseReady) {
            xref.put("live_fallback_cost",
                    "high-fanin xref may be slow; prefer class-level or wait for harvest");
        }
        return xref;
    }

    // ------------------------------- Native surface -----------------------------

    private static final Pattern LOAD_LIBRARY_LITERAL = Pattern.compile(
        "System\\.(?:loadLibrary|load)\\(\\s*\"([^\"]*)\"\\s*\\)");

    /**
     * Immutable readiness snapshot for a single {@code /native-surface} request. Captured once
     * before deciding whether to acquire {@link JadxSearchLock} and passed through to
     * {@link #collectLoadedLibraries(Iterable, NativeSurfaceReadiness)} so a concurrent reload
     * reset cannot send the lock-free path into unlocked {@code cls.getCode()} calls.
     */
    record NativeSurfaceReadiness(
            boolean warmupReady,
            CodeStore codeStore,
            boolean codeStoreReady,
            boolean shardReady,
            boolean allowLiveDecompile) {

        static NativeSurfaceReadiness capture() {
            Object phaseObj = WarmupManager.getStatus().get("phase");
            String phase = phaseObj != null ? phaseObj.toString() : "";
            CodeStore cs = WarmupManager.codeStore();
            boolean codeStoreReady = cs != null && cs.isComplete();
            boolean shardReady = ContentShardIndex.isBuilt();
            boolean warmupReady = "DONE".equals(phase)
                    || "FAST_RESTORE".equals(phase)
                    || codeStoreReady
                    || shardReady;
            // Lock-free path requires a complete CodeStore so cls.getCode() is never called
            // without JadxSearchLock.
            boolean allowLiveDecompile = warmupReady && !codeStoreReady;
            return new NativeSurfaceReadiness(
                    warmupReady, cs, codeStoreReady, shardReady, allowLiveDecompile);
        }

        static NativeSurfaceReadiness forWarmupReady(boolean warmupReady) {
            CodeStore cs = WarmupManager.codeStore();
            boolean codeStoreReady = cs != null && cs.isComplete();
            boolean shardReady = ContentShardIndex.isBuilt();
            boolean allowLiveDecompile = warmupReady && !codeStoreReady;
            return new NativeSurfaceReadiness(
                    warmupReady, cs, codeStoreReady, shardReady, allowLiveDecompile);
        }

        boolean needsSearchLock() {
            return allowLiveDecompile;
        }
    }

    /**
     * GET /native-surface
     *
     * <p>Aggregates a clean, self-contained worklist for handing native-code reverse engineering
     * off to Ghidra/unidbg: every declared {@code native} method (with a JNI mangled-name
     * candidate) plus every {@code System.loadLibrary}/{@code System.load} target found anywhere
     * in the APK. No per-class manual triage needed to find "where do I even start in the .so".</p>
     */
    public void handleNativeSurface(Context ctx) {
        try {
            if (wrapper == null || !wrapper.isLoaded()) {
                ctx.status(500).json(Map.of("error", "Wrapper not initialized"));
                return;
            }

            NativeSurfaceReadiness readiness = NativeSurfaceReadiness.capture();

            // Lock-free fast path: native method enumeration is pure metadata, and when
            // CodeStore is complete (including during FAST_RESTORE), collectLoadedLibraries
            // reads disk/mmap/in-memory cache without touching cls.getCode() or holding
            // JadxSearchLock.
            boolean needsSearchLock = readiness.needsSearchLock();
            if (needsSearchLock && !JadxSearchLock.tryAcquire(5)) {
                ctx.status(503).json(Map.of(
                    "error", "Decompilation operation in progress",
                    "retry_after", JadxSearchLock.RETRY_AFTER_SECONDS
                ));
                return;
            }
            Map<String, Object> response;
            try {
                List<JavaClass> allClasses = wrapper.getClassesWithInners();
                response = buildNativeSurface(allClasses, readiness);
            } finally {
                if (needsSearchLock) {
                    JadxSearchLock.release();
                }
            }
            ctx.json(response);
        } catch (Exception e) {
            logger.error("Error in native-surface: {}", e.getMessage(), e);
            ctx.status(500).json(Map.of("error", "Internal error in native-surface: " + e.getMessage()));
        }
    }

    /**
     * Builds the {@code /native-surface} response body. Public (not private) and takes
     * {@code warmupReady} as an explicit parameter — rather than reading {@link WarmupManager}
     * internally — so tests can exercise both the ready and not-ready paths deterministically
     * without needing to drive real warmup state (mirrors {@link #buildXrefReadiness()} above).
     *
     * <p>When {@code warmupReady} is {@code false}, the (potentially expensive) loadLibrary scan
     * is skipped entirely and {@code libraries_status="requires_warmup"} is returned instead —
     * never an unbounded cold {@code getCode()} scan over the whole APK.</p>
     */
    public Map<String, Object> buildNativeSurface(List<JavaClass> allClasses, boolean warmupReady) {
        return buildNativeSurface(allClasses, NativeSurfaceReadiness.forWarmupReady(warmupReady));
    }

    Map<String, Object> buildNativeSurface(List<JavaClass> allClasses, NativeSurfaceReadiness readiness) {
        List<Map<String, Object>> nativeMethods = collectNativeMethods(allClasses);
        List<Map<String, Object>> loadedLibraries;
        String librariesStatus;
        if (readiness.warmupReady()) {
            loadedLibraries = collectLoadedLibraries(allClasses, readiness);
            librariesStatus = "ready";
        } else {
            loadedLibraries = List.of();
            librariesStatus = "requires_warmup";
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("native_methods", nativeMethods);
        response.put("native_method_count", nativeMethods.size());
        response.put("loaded_libraries", loadedLibraries);
        response.put("loaded_library_count", loadedLibraries.size());
        response.put("libraries_status", librariesStatus);
        if (!readiness.warmupReady()) {
            response.put("libraries_hint", "Warmup has not completed yet, so the loadLibrary/.so scan "
                + "was skipped to avoid an unbounded cold decompile of every class. native_methods "
                + "above is unaffected (metadata-only, always fast). Call warm_cache (or wait for "
                + "warmup to finish) and retry to get loaded_libraries.");
        }
        response.put("note", "Worklist for native/JNI reverse-engineering handoff (Ghidra/unidbg). "
            + "jni_name_candidate is the short-form JNI symbol (Java_<class>_<method>); an "
            + "overloaded native may actually be exported under the long-form "
            + "(argument-signature-suffixed) symbol instead if the short form is ambiguous in "
            + "the native library's export table.");
        return response;
    }

    /**
     * Enumerates every declared {@code native} method across {@code classes}, with Frida-style
     * parameter types, full JVM descriptor, return type, static flag, and both short-form and
     * long-form JNI mangled-name candidates ({@link #jniNameCandidate}, {@link #jniLongName}).
     */
    static List<Map<String, Object>> collectNativeMethods(Iterable<JavaClass> classes) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (JavaClass cls : classes) {
            List<JavaMethod> methods;
            try {
                methods = cls.getMethods();
            } catch (Exception e) {
                continue;
            }
            for (JavaMethod method : methods) {
                if (method.getAccessFlags() == null || !method.getAccessFlags().isNative()) {
                    continue;
                }
                String rawClassName = JadxApiAdapter.getClassRawName(cls);
                String rawMethodName = JadxApiAdapter.getMethodRawName(method);
                boolean isStatic = method.getAccessFlags().isStatic();

                List<String> paramTypesFrida = new ArrayList<>();
                StringBuilder paramDescriptors = new StringBuilder();
                try {
                    for (ArgType argType : method.getArguments()) {
                        paramTypesFrida.add(FridaTypeConverter.toFridaType(argType));
                        paramDescriptors.append(argTypeToJvmDescriptor(argType));
                    }
                } catch (Exception e) {
                    logger.debug("Failed to resolve native method args for {}.{}: {}",
                        cls.getFullName(), method.getName(), e.getMessage());
                }

                ArgType retArgType = null;
                try {
                    retArgType = method.getReturnType();
                } catch (Exception e) {
                    logger.debug("Failed to resolve native return type for {}.{}: {}",
                        cls.getFullName(), method.getName(), e.getMessage());
                }
                String returnType = FridaTypeConverter.toFridaType(retArgType);
                String jvmDescriptor = "(" + paramDescriptors + ")" + argTypeToJvmDescriptor(retArgType);
                String jniShort = jniNameCandidate(rawClassName, rawMethodName);
                String jniLong = jniLongName(rawClassName, rawMethodName, paramDescriptors.toString());

                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("class_name", cls.getFullName());
                entry.put("raw_class_name", rawClassName);
                entry.put("method_name", method.getName());
                entry.put("raw_method_name", rawMethodName);
                entry.put("is_static", isStatic);
                entry.put("jvm_descriptor", jvmDescriptor);
                entry.put("return_type", returnType);
                entry.put("param_types_frida", paramTypesFrida);
                entry.put("jni_name_candidate", jniShort);
                entry.put("jni_short_name", jniShort);
                entry.put("jni_long_name", jniLong);
                result.add(entry);
            }
        }
        return result;
    }

    /**
     * Finds every {@code System.loadLibrary(String)}/{@code System.load(String)} call anywhere
     * in {@code classes} and returns the loaded library-name literal(s) plus the class each was
     * found in.
     *
     * <p>When {@link ContentShardIndex} is built and/or {@link WarmupManager#codeStore()} is
     * complete (including during {@code FAST_RESTORE}), scans candidates lock-free via the shard
     * trigram index and disk-backed {@link CodeStore} instead of calling {@code cls.getCode()}
     * across 200k+ classes.</p>
     */
    static List<Map<String, Object>> collectLoadedLibraries(Iterable<JavaClass> classes) {
        return collectLoadedLibraries(classes, NativeSurfaceReadiness.forWarmupReady(true));
    }

    static List<Map<String, Object>> collectLoadedLibraries(
            Iterable<JavaClass> classes, NativeSurfaceReadiness readiness) {
        List<Map<String, Object>> result = new ArrayList<>();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        CodeStore cs = readiness.codeStore();
        boolean allowLiveDecompile = readiness.allowLiveDecompile();

        if (readiness.shardReady()) {
            TermLookupResult lookup = ContentShardIndex.candidatesForTerm("System.load");
            // 1. Scan trigram-matched candidate classes from shards.
            lookup.candidates.forEach((org.roaringbitmap.IntConsumer) id -> {
                JavaClass cls = CodeContentIndex.resolveClass(id);
                if (cls == null) return;
                String code = readCodeForLibraryScan(cls, cs, allowLiveDecompile);
                extractLoadedLibrariesFromCode(cls, code, seen, result);
            });
            // 2. Scan only classes not covered/excluded by shards (soundness guard, usually 0).
            for (JavaClass cls : classes) {
                int id = CodeContentIndex.idOf(cls);
                if (id >= 0 && (lookup.isCovered(id) || ContentShardIndex.isExcluded(id))) {
                    continue;
                }
                String code = readCodeForLibraryScan(cls, cs, allowLiveDecompile);
                extractLoadedLibrariesFromCode(cls, code, seen, result);
            }
            return result;
        }

        if (readiness.codeStoreReady()) {
            // Lock-free scan from in-memory cache + disk-backed CodeStore (no cls.getCode()).
            for (JavaClass cls : classes) {
                String code = readCodeForLibraryScan(cls, cs, false);
                extractLoadedLibrariesFromCode(cls, code, seen, result);
            }
            return result;
        }

        // Legacy / test fallback when neither ContentShardIndex nor CodeStore is populated.
        if (allowLiveDecompile) {
            for (JavaClass cls : classes) {
                String code = readCodeForLibraryScan(cls, cs, true);
                extractLoadedLibrariesFromCode(cls, code, seen, result);
            }
        }
        return result;
    }

    private static String readCodeForLibraryScan(JavaClass cls, CodeStore cs, boolean allowLiveDecompile) {
        String code = ClassCacheManager.getCachedCode(cls.getFullName());
        if (code != null) {
            return code;
        }
        if (cs != null) {
            code = cs.get(JadxApiAdapter.getClassRawName(cls));
            if (code != null) {
                return code;
            }
        }
        if (!allowLiveDecompile) {
            return null;
        }
        try {
            return cls.getCode();
        } catch (Exception e) {
            logger.debug("Failed to decompile {} while scanning for loadLibrary: {}", cls.getFullName(), e.getMessage());
            return null;
        }
    }

    private static void extractLoadedLibrariesFromCode(
            JavaClass cls, String code, LinkedHashSet<String> seen, List<Map<String, Object>> result) {
        if (code == null || !code.contains("System.load")) return;
        Matcher matcher = LOAD_LIBRARY_LITERAL.matcher(code);
        while (matcher.find()) {
            String libName = matcher.group(1);
            if (libName.isEmpty()) continue;
            String dedupeKey = libName + "@" + cls.getFullName();
            if (!seen.add(dedupeKey)) continue;

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", libName);
            entry.put("found_in_class", cls.getFullName());
            result.add(entry);
        }
    }

    /**
     * Converts a JADX {@link ArgType} to its standard JVM type descriptor
     * (e.g. {@code int} → {@code "I"}, {@code java.lang.String} → {@code "Ljava/lang/String;"},
     * {@code byte[]} → {@code "[B"}, {@code void}/{@code null} → {@code "V"}).
     */
    static String argTypeToJvmDescriptor(ArgType type) {
        if (type == null) {
            return "V";
        }
        if (type.isArray()) {
            return "[".repeat(type.getArrayDimension()) + argTypeToJvmDescriptor(type.getArrayRootElement());
        }
        if (type.isPrimitive()) {
            PrimitiveType pt = type.getPrimitiveType();
            if (pt == null) return "V";
            switch (pt) {
                case BOOLEAN: return "Z";
                case BYTE:    return "B";
                case CHAR:    return "C";
                case SHORT:   return "S";
                case INT:     return "I";
                case LONG:    return "J";
                case FLOAT:   return "F";
                case DOUBLE:  return "D";
                case VOID:    return "V";
                default:      return "V";
            }
        }
        if (type.isObject()) {
            return "L" + type.getObject().replace('.', '/') + ";";
        }
        return "Ljava/lang/Object;";
    }

    /**
     * Builds a JNI short-form mangled-name candidate: {@code Java_<class>_<method>}, escaping per
     * the JNI spec's rules: {@code '_'} → {@code "_1"}, {@code ';'} → {@code "_2"},
     * {@code '['} → {@code "_3"}, {@code '.'}/{@code '/'} → {@code '_'}, and non-alphanumeric
     * characters (such as {@code '$'} in inner classes) → {@code "_0xxxx"}.
     */
    static String jniNameCandidate(String rawClassName, String rawMethodName) {
        return "Java_" + escapeJni(rawClassName) + "_" + escapeJni(rawMethodName);
    }

    /**
     * Builds the JNI long-form mangled name for overloaded native methods:
     * {@code Java_<escapedClass>_<escapedMethod>__<escapedParamDescriptors>}.
     *
     * @param paramDescriptorsOnly parameter part of the JVM descriptor without parentheses
     *                             (e.g. {@code "Ljava/lang/String;[B"})
     */
    static String jniLongName(String rawClassName, String rawMethodName, String paramDescriptorsOnly) {
        return jniNameCandidate(rawClassName, rawMethodName) + "__" + escapeJni(paramDescriptorsOnly);
    }

    static String escapeJni(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            } else if (c == '.' || c == '/') {
                sb.append('_');
            } else if (c == '_') {
                sb.append("_1");
            } else if (c == ';') {
                sb.append("_2");
            } else if (c == '[') {
                sb.append("_3");
            } else {
                sb.append(String.format("_0%04x", (int) c));
            }
        }
        return sb.toString();
    }
}
