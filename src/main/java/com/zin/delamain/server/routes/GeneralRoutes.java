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

import io.javalin.Javalin;
import io.javalin.http.Context;

import jadx.api.JavaClass;
import jadx.api.plugins.input.data.ICodeReader;
import jadx.api.plugins.input.data.IMethodRef;
import jadx.api.plugins.input.insns.Opcode;
import jadx.core.dex.info.AccessInfo;
import jadx.core.dex.info.MethodInfo;
import jadx.core.dex.instructions.args.ArgType;
import jadx.core.dex.instructions.args.PrimitiveType;
import jadx.core.dex.nodes.MethodNode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    static final int DEFAULT_NATIVE_METHODS_LIMIT = 1000;
    static final int MAX_NATIVE_METHODS_LIMIT = 10000;
    static final int MAX_LOADED_LIBRARIES = 2000;

    /**
     * Immutable readiness snapshot for a single {@code /native-surface} request.
     * Both native method enumeration ({@link JadxApiAdapter#getDeclaredMethodNodes}) and
     * {@code System.loadLibrary}/{@code System.load} extraction (shard/CodeStore or lightweight
     * DEX bytecode inspection via {@link ICodeReader}) operate without triggering
     * {@code ClassNode.decompile()} or {@code cls.getCode()}, so {@code /native-surface} never
     * requires {@link JadxSearchLock} and cannot OOM by bulk-decompiling 200k+ classes.
     */
    record NativeSurfaceReadiness(
            boolean warmupReady,
            CodeStore codeStore,
            boolean codeStoreReady,
            boolean shardReady) {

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
            return new NativeSurfaceReadiness(warmupReady, cs, codeStoreReady, shardReady);
        }

        static NativeSurfaceReadiness forWarmupReady(boolean warmupReady) {
            CodeStore cs = WarmupManager.codeStore();
            boolean codeStoreReady = cs != null && cs.isComplete();
            boolean shardReady = ContentShardIndex.isBuilt();
            return new NativeSurfaceReadiness(warmupReady, cs, codeStoreReady, shardReady);
        }

        boolean needsSearchLock() {
            return false;
        }
    }

    /**
     * GET /native-surface
     *
     * <p>Aggregates a clean, self-contained worklist for handing native-code reverse engineering
     * off to Ghidra/unidbg: every declared {@code native} method (with JNI mangled-name
     * candidates) plus {@code System.loadLibrary}/{@code System.load} targets found in the APK.
     * Supports optional query parameters: {@code package} (package/class prefix filter),
     * {@code offset} (default 0), {@code limit} (default 1000, max 10000), and
     * {@code scan_libraries=true} (force lightweight DEX bytecode scan even before warmup).</p>
     */
    public void handleNativeSurface(Context ctx) {
        try {
            if (wrapper == null || !wrapper.isLoaded()) {
                ctx.status(500).json(Map.of("error", "Wrapper not initialized"));
                return;
            }

            String packageFilter = normalizePackageFilter(ctx.queryParam("package"));
            int offset = parseNonNegativeInt(ctx.queryParam("offset"), 0);
            int limit = parsePositiveLimit(
                ctx.queryParam("limit"), DEFAULT_NATIVE_METHODS_LIMIT, MAX_NATIVE_METHODS_LIMIT);
            boolean forceLibraryScan = "true".equalsIgnoreCase(ctx.queryParam("scan_libraries"));

            NativeSurfaceReadiness readiness = NativeSurfaceReadiness.capture();
            List<JavaClass> allClasses = wrapper.getClassesWithInners();
            Map<String, Object> response = buildNativeSurface(
                allClasses, readiness, packageFilter, offset, limit, forceLibraryScan);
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
     * <p>When {@code warmupReady} is {@code false} and no {@code package} filter is specified,
     * the whole-APK loadLibrary scan is skipped and {@code libraries_status="requires_warmup"} is
     * returned. Native method enumeration inspects raw DEX metadata ({@code ClassNode.getMethods()})
     * without triggering {@code ClassNode.decompile()} and is always fast.</p>
     */
    public Map<String, Object> buildNativeSurface(List<JavaClass> allClasses, boolean warmupReady) {
        return buildNativeSurface(
            allClasses,
            NativeSurfaceReadiness.forWarmupReady(warmupReady),
            null,
            0,
            DEFAULT_NATIVE_METHODS_LIMIT,
            false);
    }

    public Map<String, Object> buildNativeSurface(
            List<JavaClass> allClasses,
            boolean warmupReady,
            String packageFilter,
            int offset,
            int limit) {
        return buildNativeSurface(
            allClasses,
            NativeSurfaceReadiness.forWarmupReady(warmupReady),
            normalizePackageFilter(packageFilter),
            Math.max(0, offset),
            clampLimit(limit),
            false);
    }

    Map<String, Object> buildNativeSurface(List<JavaClass> allClasses, NativeSurfaceReadiness readiness) {
        return buildNativeSurface(allClasses, readiness, null, 0, DEFAULT_NATIVE_METHODS_LIMIT, false);
    }

    Map<String, Object> buildNativeSurface(
            List<JavaClass> allClasses,
            NativeSurfaceReadiness readiness,
            String packageFilter,
            int offset,
            int limit,
            boolean forceLibraryScan) {
        String normalizedPackage = normalizePackageFilter(packageFilter);
        int effectiveOffset = Math.max(0, offset);
        int effectiveLimit = clampLimit(limit);

        List<Map<String, Object>> allNativeMethods = collectNativeMethods(allClasses, normalizedPackage);
        int totalNativeMethods = allNativeMethods.size();
        List<Map<String, Object>> pagedNativeMethods;
        if (effectiveOffset >= totalNativeMethods) {
            pagedNativeMethods = List.of();
        } else {
            int end = Math.min(effectiveOffset + effectiveLimit, totalNativeMethods);
            pagedNativeMethods = new ArrayList<>(allNativeMethods.subList(effectiveOffset, end));
        }
        boolean hasMore = effectiveOffset + pagedNativeMethods.size() < totalNativeMethods;

        boolean runLibraryScan = readiness.warmupReady()
            || forceLibraryScan
            || normalizedPackage != null;
        List<Map<String, Object>> loadedLibraries;
        String librariesStatus;
        boolean loadedLibrariesTruncated = false;
        if (runLibraryScan) {
            List<Map<String, Object>> rawLibs = collectLoadedLibraries(
                allClasses, readiness, normalizedPackage, MAX_LOADED_LIBRARIES + 1);
            if (rawLibs.size() > MAX_LOADED_LIBRARIES) {
                loadedLibraries = new ArrayList<>(rawLibs.subList(0, MAX_LOADED_LIBRARIES));
                loadedLibrariesTruncated = true;
            } else {
                loadedLibraries = rawLibs;
            }
            librariesStatus = "ready";
        } else {
            loadedLibraries = List.of();
            librariesStatus = "requires_warmup";
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("native_methods", pagedNativeMethods);
        response.put("native_method_count", pagedNativeMethods.size());
        response.put("total_native_methods", totalNativeMethods);
        response.put("offset", effectiveOffset);
        response.put("limit", effectiveLimit);
        response.put("has_more", hasMore);
        response.put("truncated", hasMore);
        if (hasMore) {
            response.put("next_offset", effectiveOffset + pagedNativeMethods.size());
        }
        if (normalizedPackage != null) {
            response.put("package_filter", normalizedPackage);
        }
        response.put("loaded_libraries", loadedLibraries);
        response.put("loaded_library_count", loadedLibraries.size());
        if (loadedLibrariesTruncated) {
            response.put("loaded_libraries_truncated", true);
        }
        response.put("libraries_status", librariesStatus);
        if (!runLibraryScan) {
            response.put("libraries_hint", "Warmup has not completed yet, so the whole-APK loadLibrary/.so "
                + "scan was skipped. native_methods above is unaffected (metadata-only, always fast). "
                + "Pass ?package=<prefix> for an instant scoped scan, ?scan_libraries=true for a "
                + "lightweight DEX bytecode scan, or wait for warmup to finish.");
        }
        response.put("note", "Worklist for native/JNI reverse-engineering handoff (Ghidra/unidbg). "
            + "jni_name_candidate is the short-form JNI symbol (Java_<class>_<method>); an "
            + "overloaded native may actually be exported under the long-form "
            + "(argument-signature-suffixed) symbol instead if the short form is ambiguous in "
            + "the native library's export table.");
        return response;
    }

    /**
     * Enumerates every declared {@code native} method across {@code classes} using JADX low-level
     * DEX metadata ({@code ClassNode.getMethods()} -> {@code MethodNode}) WITHOUT calling
     * {@code JavaClass.getMethods()} or triggering {@code ClassNode.decompile()}.
     */
    static List<Map<String, Object>> collectNativeMethods(Iterable<JavaClass> classes) {
        return collectNativeMethods(classes, null);
    }

    static List<Map<String, Object>> collectNativeMethods(Iterable<JavaClass> classes, String packageFilter) {
        String normalizedPackage = normalizePackageFilter(packageFilter);
        List<Map<String, Object>> result = new ArrayList<>();
        if (classes == null) {
            return result;
        }
        for (JavaClass cls : classes) {
            if (cls == null) {
                continue;
            }
            if (normalizedPackage != null && !matchesPackageFilter(cls, normalizedPackage)) {
                continue;
            }
            List<MethodNode> methods;
            try {
                methods = JadxApiAdapter.getDeclaredMethodNodes(cls);
            } catch (Exception e) {
                continue;
            }
            if (methods.isEmpty()) {
                continue;
            }
            String classFullName = null;
            String rawClassName = null;
            for (MethodNode method : methods) {
                if (method == null) {
                    continue;
                }
                AccessInfo accessFlags = method.getAccessFlags();
                if (accessFlags == null || !accessFlags.isNative()) {
                    continue;
                }
                if (classFullName == null) {
                    classFullName = cls.getFullName();
                    rawClassName = JadxApiAdapter.getClassRawName(cls);
                }
                MethodInfo methodInfo = method.getMethodInfo();
                String rawMethodName = (methodInfo != null && methodInfo.getName() != null)
                    ? methodInfo.getName()
                    : method.getName();
                String alias = method.getAlias();
                String methodName = (alias != null && !alias.isEmpty()) ? alias : rawMethodName;
                boolean isStatic = accessFlags.isStatic();

                List<String> paramTypesFrida = new ArrayList<>();
                StringBuilder paramDescriptors = new StringBuilder();
                try {
                    List<ArgType> argTypes = methodInfo != null
                        ? methodInfo.getArgumentsTypes()
                        : method.getArgTypes();
                    if (argTypes != null) {
                        for (ArgType argType : argTypes) {
                            paramTypesFrida.add(FridaTypeConverter.toFridaType(argType));
                            paramDescriptors.append(argTypeToJvmDescriptor(argType));
                        }
                    }
                } catch (Exception e) {
                    logger.debug("Failed to resolve native method args for {}.{}: {}",
                        classFullName, methodName, e.getMessage());
                }

                ArgType retArgType = null;
                try {
                    retArgType = methodInfo != null
                        ? methodInfo.getReturnType()
                        : method.getReturnType();
                } catch (Exception e) {
                    logger.debug("Failed to resolve native return type for {}.{}: {}",
                        classFullName, methodName, e.getMessage());
                }
                String returnType = FridaTypeConverter.toFridaType(retArgType);
                String jvmDescriptor = "(" + paramDescriptors + ")" + argTypeToJvmDescriptor(retArgType);
                String jniShort = jniNameCandidate(rawClassName, rawMethodName);
                String jniLong = jniLongName(rawClassName, rawMethodName, paramDescriptors.toString());

                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("class_name", classFullName);
                entry.put("raw_class_name", rawClassName);
                entry.put("method_name", methodName);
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
     * Finds {@code System.loadLibrary(String)}/{@code System.load(String)} calls across
     * {@code classes} and returns the loaded library-name literal(s) plus the declaring class.
     *
     * <p>Never calls {@code cls.getCode()} or triggers {@code ClassNode.decompile()}. Uses
     * {@link ContentShardIndex} + disk-backed {@link CodeStore} / in-memory cache when available,
     * and falls back to lightweight raw DEX bytecode scanning via {@link ICodeReader}.</p>
     */
    static List<Map<String, Object>> collectLoadedLibraries(Iterable<JavaClass> classes) {
        return collectLoadedLibraries(
            classes, NativeSurfaceReadiness.forWarmupReady(true), null, MAX_LOADED_LIBRARIES);
    }

    static List<Map<String, Object>> collectLoadedLibraries(
            Iterable<JavaClass> classes, NativeSurfaceReadiness readiness) {
        return collectLoadedLibraries(classes, readiness, null, MAX_LOADED_LIBRARIES);
    }

    static List<Map<String, Object>> collectLoadedLibraries(
            Iterable<JavaClass> classes,
            NativeSurfaceReadiness readiness,
            String packageFilter,
            int maxResults) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (classes == null || maxResults <= 0) {
            return result;
        }
        String normalizedPackage = normalizePackageFilter(packageFilter);
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        CodeStore cs = readiness != null ? readiness.codeStore() : null;
        Set<Integer> matchedLoadMethodIds = new HashSet<>();
        Set<Integer> rejectedMethodIds = new HashSet<>();

        if (readiness != null && readiness.shardReady()) {
            TermLookupResult lookup = ContentShardIndex.candidatesForTerm("System.load");
            // 1. Scan trigram-matched candidate classes from shards.
            lookup.candidates.forEach((org.roaringbitmap.IntConsumer) id -> {
                if (result.size() >= maxResults) return;
                JavaClass cls = CodeContentIndex.resolveClass(id);
                if (cls == null) return;
                if (normalizedPackage != null && !matchesPackageFilter(cls, normalizedPackage)) return;
                scanClassForLoadedLibraries(cls, cs, matchedLoadMethodIds, rejectedMethodIds, seen, result, maxResults);
            });
            if (result.size() >= maxResults) {
                return result;
            }
            // 2. Scan only classes not covered/excluded by shards (soundness guard, usually 0).
            for (JavaClass cls : classes) {
                if (result.size() >= maxResults) break;
                if (cls == null) continue;
                if (normalizedPackage != null && !matchesPackageFilter(cls, normalizedPackage)) continue;
                int id = CodeContentIndex.idOf(cls);
                if (id >= 0 && (lookup.isCovered(id) || ContentShardIndex.isExcluded(id))) {
                    continue;
                }
                scanClassForLoadedLibraries(cls, cs, matchedLoadMethodIds, rejectedMethodIds, seen, result, maxResults);
            }
            return result;
        }

        // Lock-free, zero-decompile scan: read cached/CodeStore code when available,
        // otherwise inspect raw DEX bytecode instructions via MethodNode.getCodeReader().
        for (JavaClass cls : classes) {
            if (result.size() >= maxResults) break;
            if (cls == null) continue;
            if (normalizedPackage != null && !matchesPackageFilter(cls, normalizedPackage)) continue;
            scanClassForLoadedLibraries(cls, cs, matchedLoadMethodIds, rejectedMethodIds, seen, result, maxResults);
        }
        return result;
    }

    private static void scanClassForLoadedLibraries(
            JavaClass cls,
            CodeStore cs,
            Set<Integer> matchedLoadMethodIds,
            Set<Integer> rejectedMethodIds,
            LinkedHashSet<String> seen,
            List<Map<String, Object>> result,
            int maxResults) {
        String code = readCachedCodeForLibraryScan(cls, cs);
        if (code != null) {
            extractLoadedLibrariesFromCode(cls, code, seen, result, maxResults);
        } else {
            extractLoadedLibrariesFromDex(cls, matchedLoadMethodIds, rejectedMethodIds, seen, result, maxResults);
        }
    }

    private static String readCachedCodeForLibraryScan(JavaClass cls, CodeStore cs) {
        String code = ClassCacheManager.getCachedCode(cls.getFullName());
        if (code != null) {
            return code;
        }
        if (cs != null) {
            return cs.get(JadxApiAdapter.getClassRawName(cls));
        }
        return null;
    }

    /**
     * Lightweight two-pass DEX bytecode scan for {@code System.loadLibrary("...")} and
     * {@code System.load("...")}. Pass 1 checks only {@code INVOKE_STATIC}/{@code INVOKE_STATIC_RANGE}
     * with 1 argument and memoizes method ref IDs, allocating zero strings for non-matching methods.
     * Pass 2 runs only on methods that actually invoke {@code System.loadLibrary}/{@code System.load}
     * to track register string constants and extract the literal argument. Never decompiles.
     */
    private static void extractLoadedLibrariesFromDex(
            JavaClass cls,
            Set<Integer> matchedLoadMethodIds,
            Set<Integer> rejectedMethodIds,
            LinkedHashSet<String> seen,
            List<Map<String, Object>> result,
            int maxResults) {
        List<MethodNode> methods;
        try {
            methods = JadxApiAdapter.getDeclaredMethodNodes(cls);
        } catch (Exception e) {
            return;
        }
        for (MethodNode method : methods) {
            if (result.size() >= maxResults) {
                return;
            }
            if (method == null || method.isNoCode()) {
                continue;
            }
            ICodeReader codeReader = method.getCodeReader();
            if (codeReader == null) {
                continue;
            }
            try {
                boolean[] hasLoadCall = {false};
                codeReader.copy().visitInstructions(insn -> {
                    if (hasLoadCall[0]) {
                        return;
                    }
                    Opcode op = insn.getOpcode();
                    if (op != Opcode.INVOKE_STATIC && op != Opcode.INVOKE_STATIC_RANGE) {
                        return;
                    }
                    insn.decode();
                    if (insn.getRegsCount() != 1) {
                        return;
                    }
                    if (isSystemLoadMethod(insn.getIndexAsMethod(), matchedLoadMethodIds, rejectedMethodIds)) {
                        hasLoadCall[0] = true;
                    }
                });
                if (!hasLoadCall[0]) {
                    continue;
                }

                Map<Integer, String> regStrings = new HashMap<>();
                String classFullName = cls.getFullName();
                codeReader.copy().visitInstructions(insn -> {
                    if (result.size() >= maxResults) {
                        return;
                    }
                    Opcode op = insn.getOpcode();
                    if (op == Opcode.CONST_STRING) {
                        insn.decode();
                        String literal = insn.getIndexAsString();
                        if (literal != null) {
                            regStrings.put(insn.getReg(0), literal);
                        }
                    } else if (op == Opcode.MOVE || op == Opcode.MOVE_OBJECT) {
                        insn.decode();
                        if (insn.getRegsCount() >= 2) {
                            String moved = regStrings.get(insn.getReg(1));
                            if (moved != null) {
                                regStrings.put(insn.getReg(0), moved);
                            } else {
                                regStrings.remove(insn.getReg(0));
                            }
                        }
                    } else if (op == Opcode.CONST || op == Opcode.CONST_WIDE || op == Opcode.CONST_CLASS
                            || op == Opcode.MOVE_RESULT || op == Opcode.MOVE_EXCEPTION
                            || op == Opcode.SGET || op == Opcode.IGET || op == Opcode.AGET_OBJECT
                            || op == Opcode.NEW_INSTANCE) {
                        insn.decode();
                        if (insn.getRegsCount() >= 1) {
                            regStrings.remove(insn.getReg(0));
                        }
                    } else if (op == Opcode.INVOKE_STATIC || op == Opcode.INVOKE_STATIC_RANGE) {
                        insn.decode();
                        if (insn.getRegsCount() != 1) {
                            return;
                        }
                        if (isSystemLoadMethod(insn.getIndexAsMethod(), matchedLoadMethodIds, rejectedMethodIds)) {
                            String libName = regStrings.get(insn.getReg(0));
                            if (libName != null && !libName.isEmpty()) {
                                addLoadedLibraryEntry(classFullName, libName, seen, result, maxResults);
                            }
                        }
                    }
                });
            } catch (Exception e) {
                logger.debug("Failed DEX loadLibrary scan for {}.{}: {}",
                    cls.getFullName(), method.getName(), e.getMessage());
            }
        }
    }

    private static boolean isSystemLoadMethod(
            IMethodRef mref, Set<Integer> matchedLoadMethodIds, Set<Integer> rejectedMethodIds) {
        if (mref == null) {
            return false;
        }
        int uniqId = mref.getUniqId();
        if (uniqId > 0) {
            if (matchedLoadMethodIds.contains(uniqId)) {
                return true;
            }
            if (rejectedMethodIds.contains(uniqId)) {
                return false;
            }
        }
        mref.load();
        String owner = mref.getParentClassType();
        String name = mref.getName();
        boolean matched = ("Ljava/lang/System;".equals(owner) || "java/lang/System".equals(owner))
            && ("loadLibrary".equals(name) || "load".equals(name));
        if (uniqId > 0) {
            if (matched) {
                matchedLoadMethodIds.add(uniqId);
            } else {
                rejectedMethodIds.add(uniqId);
            }
        }
        return matched;
    }

    private static void extractLoadedLibrariesFromCode(
            JavaClass cls,
            String code,
            LinkedHashSet<String> seen,
            List<Map<String, Object>> result,
            int maxResults) {
        if (code == null || !code.contains("System.load")) return;
        Matcher matcher = LOAD_LIBRARY_LITERAL.matcher(code);
        String classFullName = cls.getFullName();
        while (matcher.find() && result.size() < maxResults) {
            String libName = matcher.group(1);
            if (libName.isEmpty()) continue;
            addLoadedLibraryEntry(classFullName, libName, seen, result, maxResults);
        }
    }

    private static void addLoadedLibraryEntry(
            String classFullName,
            String libName,
            LinkedHashSet<String> seen,
            List<Map<String, Object>> result,
            int maxResults) {
        if (result.size() >= maxResults || libName == null || libName.isEmpty()) {
            return;
        }
        String dedupeKey = libName + "@" + classFullName;
        if (!seen.add(dedupeKey)) {
            return;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", libName);
        entry.put("found_in_class", classFullName);
        result.add(entry);
    }

    static String normalizePackageFilter(String packageFilter) {
        if (packageFilter == null) {
            return null;
        }
        String trimmed = packageFilter.trim();
        while (trimmed.endsWith(".")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    static boolean matchesPackageFilter(JavaClass cls, String normalizedPackage) {
        if (normalizedPackage == null || normalizedPackage.isEmpty()) {
            return true;
        }
        if (cls == null) {
            return false;
        }
        String fullName = cls.getFullName();
        if (fullName != null
                && (fullName.equals(normalizedPackage) || fullName.startsWith(normalizedPackage + "."))) {
            return true;
        }
        String rawName = JadxApiAdapter.getClassRawName(cls);
        return rawName != null
            && (rawName.equals(normalizedPackage) || rawName.startsWith(normalizedPackage + "."));
    }

    private static int parseNonNegativeInt(String raw, int defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static int parsePositiveLimit(String raw, int defaultValue, int maxValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed <= 0) {
                return defaultValue;
            }
            return Math.min(parsed, maxValue);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static int clampLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_NATIVE_METHODS_LIMIT;
        }
        return Math.min(limit, MAX_NATIVE_METHODS_LIMIT);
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
