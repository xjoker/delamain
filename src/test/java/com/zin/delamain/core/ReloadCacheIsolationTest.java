package com.zin.delamain.core;

import com.zin.delamain.index.UsageGraphIndex;
import com.zin.delamain.index.UsePlacesIndex;
import com.zin.delamain.index.WarmupManager;
import com.zin.delamain.index.shard.ContentShardBuilder;
import com.zin.delamain.index.shard.ContentShardIndex;
import com.zin.delamain.index.shard.ShardCatalog;
import com.zin.delamain.server.routes.DecompileRoutes;
import com.zin.delamain.server.routes.ResourceRoutes;
import com.zin.delamain.utils.PaginationUtils;
import com.zin.delamain.utils.TicketRegistry;

import jadx.api.JavaClass;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies P0-3 cross-APK cache and deobfuscation isolation on reload:
 * <ul>
 *   <li>{@code deobf-<hash>.jobf} is namespaced per APK input hash</li>
 *   <li>{@link DecompileRoutes#clearSmaliCache()}, {@link ResourceRoutes#clearCaches()}, and
 *       {@link TicketRegistry#clear()} are invoked on reload via reload-invalidation hooks</li>
 *   <li>{@link RenameStorage} scopes persisted renames by APK hash</li>
 *   <li>{@link UsageGraphIndex} publishes snapshots atomically so {@code assignIds} never
 *       corrupts an active snapshot</li>
 * </ul>
 */
class ReloadCacheIsolationTest {

    private static final File APK_A = new File("test-harness/real/UnCrackable-Level1.apk");
    private static final File APK_B = new File("test-harness/real/UnCrackable-Level2.apk");

    @AfterEach
    void tearDown() {
        DecompileRoutes.clearSmaliCache();
        UsageGraphIndex.clear();
        UsePlacesIndex.clear();
        ContentShardIndex.clear();
    }

    @Test
    void reload_namespaces_deobf_map_per_apk_and_fires_invalidation_hooks(@TempDir Path outputDir) {
        assertTrue(APK_A.exists(), "fixture missing: " + APK_A);
        assertTrue(APK_B.exists(), "fixture missing: " + APK_B);

        HeadlessJadxWrapper wrapper = new HeadlessJadxWrapper(List.of(APK_A), outputDir.toFile(), 1);
        try {
            File mapFileA = wrapper.getArgs().getGeneratedRenamesMappingFile();
            assertNotNull(mapFileA);
            String hashA = HeadlessJadxWrapper.computeFastInputHash(List.of(APK_A));
            String hashB = HeadlessJadxWrapper.computeFastInputHash(List.of(APK_B));
            assertNotNull(hashA);
            assertNotNull(hashB);
            assertNotEquals(hashA, hashB, "distinct APKs must produce distinct fast input hashes");
            assertEquals("deobf-" + hashA + ".jobf", mapFileA.getName());

            wrapper.load();

            // Register hooks mirroring DelamainServer
            ResourceRoutes resourceRoutes = new ResourceRoutes(wrapper, new PaginationUtils());
            TicketRegistry<String> ticketRegistry = new TicketRegistry<>(60);
            CompletableFuture<String> pendingFuture = new CompletableFuture<>();
            String ticket = ticketRegistry.register(pendingFuture);

            wrapper.addReloadInvalidationHook(DecompileRoutes::clearSmaliCache);
            wrapper.addReloadInvalidationHook(resourceRoutes::clearCaches);
            wrapper.addReloadInvalidationHook(ticketRegistry::clear);

            // Seed stale caches from APK A
            DecompileRoutes.clearSmaliCache();
            DecompileRoutesTestBridge.seedSmali("a.a", ".class public La/a; # from APK A");
            ResourceRoutesTestBridge.seedCaches(resourceRoutes);
            assertEquals(".class public La/a; # from APK A", DecompileRoutesTestBridge.getSmali("a.a"));
            assertTrue(ResourceRoutesTestBridge.hasCachedState(resourceRoutes));

            // Reload into APK B
            wrapper.reload(List.of(APK_B), outputDir.toFile(), 1);

            File mapFileB = wrapper.getArgs().getGeneratedRenamesMappingFile();
            assertNotNull(mapFileB);
            assertEquals("deobf-" + hashB + ".jobf", mapFileB.getName());
            assertNotEquals(mapFileA.getName(), mapFileB.getName());

            // All per-APK caches must be cleared by reload invalidation hooks
            assertNull(DecompileRoutesTestBridge.getSmali("a.a"), "smaliCache must be cleared on reload");
            assertFalse(ResourceRoutesTestBridge.hasCachedState(resourceRoutes),
                    "ResourceRoutes caches must be cleared on reload");
            assertTrue(pendingFuture.isCancelled(), "in-flight ticket future must be cancelled on reload");
            assertEquals(TicketRegistry.Status.NOT_FOUND, ticketRegistry.poll(ticket).getStatus());
        } finally {
            wrapper.close();
        }
    }

    @Test
    void rename_storage_scopes_renames_per_apk_hash(@TempDir Path dataDir) throws Exception {
        RenameStorage storage = new RenameStorage(dataDir, "hash_apk_a");
        storage.renameClass("a.a", "LoginActivity");
        assertEquals("LoginActivity", storage.getClassAlias("a.a"));
        assertEquals("renames-hash_apk_a.json", storage.getStoragePath().getFileName().toString());

        // Switching to APK B isolates renames
        storage.switchApkHash("hash_apk_b");
        assertNull(storage.getClassAlias("a.a"), "APK B must not inherit APK A's class renames");
        assertEquals("renames-hash_apk_b.json", storage.getStoragePath().getFileName().toString());

        storage.renameClass("a.a", "CryptoHelper");
        assertEquals("CryptoHelper", storage.getClassAlias("a.a"));

        // Switching back to APK A restores APK A's persisted renames
        storage.switchApkHash("hash_apk_a");
        assertEquals("LoginActivity", storage.getClassAlias("a.a"));
    }

    @Test
    void usage_graph_assignIds_does_not_corrupt_active_snapshot(@TempDir Path outputDir) {
        HeadlessJadxWrapper wrapperA = new HeadlessJadxWrapper(List.of(APK_A), outputDir.toFile(), 1);
        HeadlessJadxWrapper wrapperB = new HeadlessJadxWrapper(List.of(APK_B), outputDir.toFile(), 1);
        try {
            wrapperA.load();
            wrapperB.load();

            List<JavaClass> classesA = UsageGraphIndex.sortByFullName(wrapperA.getClasses());
            List<JavaClass> classesB = UsageGraphIndex.sortByFullName(wrapperB.getClasses());
            assertNotEquals(classesA.size(), classesB.size());

            int[][] adjA = new int[classesA.size()][];
            for (int i = 0; i < adjA.length; i++) adjA[i] = new int[0];
            if (classesA.size() >= 2) {
                adjA[0] = new int[]{1};
            }
            assertTrue(UsageGraphIndex.bulkRestore(classesA, adjA));
            assertTrue(UsageGraphIndex.isReady());
            assertEquals(classesA.size(), UsageGraphIndex.classCount());

            // Staging new IDs for APK B must NOT affect live snapshot readers of APK A
            UsageGraphIndex.assignIds(classesB);
            assertTrue(UsageGraphIndex.isReady());
            assertEquals(classesA.size(), UsageGraphIndex.classCount());
            if (classesA.size() >= 2) {
                List<JavaClass> refs = UsageGraphIndex.referrersOf(classesA.get(0));
                assertNotNull(refs);
                assertEquals(1, refs.size());
                assertEquals(classesA.get(1), refs.get(0));
            }

            // Atomic swap to APK B
            int[][] adjB = new int[classesB.size()][];
            for (int i = 0; i < adjB.length; i++) adjB[i] = new int[0];
            assertTrue(UsageGraphIndex.bulkRestore(adjB));
            assertEquals(classesB.size(), UsageGraphIndex.classCount());
            assertNull(UsageGraphIndex.referrersOf(classesA.get(0)),
                    "old APK A class must not resolve in APK B's snapshot");
        } finally {
            wrapperA.close();
            wrapperB.close();
        }
    }

    @Test
    void reload_clears_use_places_and_content_shards_only_on_successful_switch(
            @TempDir Path outputDir, @TempDir Path indexDir) throws Exception {
        assertTrue(APK_A.exists(), "fixture missing: " + APK_A);
        assertTrue(APK_B.exists(), "fixture missing: " + APK_B);

        HeadlessJadxWrapper wrapper = new HeadlessJadxWrapper(List.of(APK_A), outputDir.toFile(), 1);
        try {
            wrapper.load();
            wrapper.addReloadInvalidationHook(WarmupManager::resetIdentityForReload);

            List<JavaClass> classesA = UsageGraphIndex.sortByFullName(wrapper.getClasses());
            int[][] adjA = new int[classesA.size()][];
            int[][] upA = new int[classesA.size()][];
            for (int i = 0; i < classesA.size(); i++) {
                adjA[i] = new int[0];
                upA[i] = new int[0];
            }
            assertTrue(UsageGraphIndex.bulkRestore(classesA, adjA));
            UsePlacesIndex.assignIds(classesA);
            assertTrue(UsePlacesIndex.bulkRestore(upA));

            // Build & load a ContentShard for APK A
            String hashA = "test-hash-apk-a-00000001";
            List<ShardCatalog.ShardEntry> entries;
            try (ContentShardBuilder builder = new ContentShardBuilder(indexDir, hashA, 1024 * 1024)) {
                builder.addClass(0, "class Alpha { static { System.loadLibrary(\"foo\"); } }");
                builder.close();
                entries = builder.writtenShards();
            }
            ShardCatalog.write(indexDir, hashA, entries);
            ContentShardIndex.loadCatalog(indexDir, hashA);

            assertTrue(UsageGraphIndex.isReady(), "precondition: UsageGraphIndex ready for APK A");
            assertTrue(UsePlacesIndex.isReady(), "precondition: UsePlacesIndex ready for APK A");
            assertTrue(ContentShardIndex.isBuilt(), "precondition: ContentShardIndex built for APK A");

            // 1) A reload that fails to acquire writeLock must NOT wipe APK A's indices
            wrapper.setReloadLockTimeoutMillis(150);
            assertTrue(wrapper.tryAcquireAnalysisAccess());
            try {
                assertTrue(wrapper.beginReload());
                boolean timedOut = false;
                try {
                    wrapper.reloadReserved(List.of(APK_B), outputDir.toFile(), 1);
                } catch (HeadlessJadxWrapper.ReloadLockTimeoutException expected) {
                    timedOut = true;
                }
                assertTrue(timedOut, "reload must time out while analysis read lock is held");
                assertTrue(UsageGraphIndex.isReady(),
                        "timed-out reload must keep APK A's UsageGraphIndex intact");
                assertTrue(UsePlacesIndex.isReady(),
                        "timed-out reload must keep APK A's UsePlacesIndex intact");
                assertTrue(ContentShardIndex.isBuilt(),
                        "timed-out reload must keep APK A's ContentShardIndex intact");
            } finally {
                wrapper.releaseAnalysisAccess();
            }

            // 2) Once the read lock is released, a successful reload to APK B clears all three
            wrapper.setReloadLockTimeoutMillis(30_000);
            wrapper.reload(List.of(APK_B), outputDir.toFile(), 1);

            assertFalse(UsageGraphIndex.isReady(), "UsageGraphIndex must be cleared on reload");
            assertFalse(UsePlacesIndex.isReady(), "UsePlacesIndex must be cleared on reload");
            assertFalse(ContentShardIndex.isBuilt(), "ContentShardIndex must be cleared on reload");
        } finally {
            wrapper.close();
        }
    }

    // Minimal reflective bridges so this test can live in com.zin.delamain.core without widening
    // test-only methods to public.
    private static final class DecompileRoutesTestBridge {
        static void seedSmali(String rawKey, String smali) {
            try {
                var m = DecompileRoutes.class.getDeclaredMethod("putSmaliCacheForTest", String.class, String.class);
                m.setAccessible(true);
                m.invoke(null, rawKey, smali);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        static String getSmali(String rawKey) {
            try {
                var m = DecompileRoutes.class.getDeclaredMethod("getSmaliCacheForTest", String.class);
                m.setAccessible(true);
                return (String) m.invoke(null, rawKey);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static final class ResourceRoutesTestBridge {
        static void seedCaches(ResourceRoutes routes) {
            try {
                var putContent = ResourceRoutes.class.getDeclaredMethod("putResourceContentForTest", String.class, String.class);
                putContent.setAccessible(true);
                putContent.invoke(routes, "res/layout/main.xml", "<LinearLayout/>");

                var putStrings = ResourceRoutes.class.getDeclaredMethod("putParsedStringsForTest", String.class, Map.class);
                putStrings.setAccessible(true);
                putStrings.invoke(routes, "res/values/strings.xml", Map.of("app_name", "ApkA"));

                var setNames = ResourceRoutes.class.getDeclaredMethod("setSubFileNamesCacheForTest", List.class);
                setNames.setAccessible(true);
                setNames.invoke(routes, List.of("res/layout/main.xml"));

                var setAttempted = ResourceRoutes.class.getDeclaredMethod("setResStorageLoadAttemptedForTest", boolean.class);
                setAttempted.setAccessible(true);
                setAttempted.invoke(routes, true);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        static boolean hasCachedState(ResourceRoutes routes) {
            try {
                var getContent = ResourceRoutes.class.getDeclaredMethod("getResourceContentForTest", String.class);
                getContent.setAccessible(true);
                if (getContent.invoke(routes, "res/layout/main.xml") != null) return true;

                var hasStrings = ResourceRoutes.class.getDeclaredMethod("hasParsedStringsForTest", String.class);
                hasStrings.setAccessible(true);
                if (Boolean.TRUE.equals(hasStrings.invoke(routes, "res/values/strings.xml"))) return true;

                var getNames = ResourceRoutes.class.getDeclaredMethod("getSubFileNamesCacheForTest");
                getNames.setAccessible(true);
                if (getNames.invoke(routes) != null) return true;

                var isAttempted = ResourceRoutes.class.getDeclaredMethod("isResStorageLoadAttemptedForTest");
                isAttempted.setAccessible(true);
                return Boolean.TRUE.equals(isAttempted.invoke(routes));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }
}
