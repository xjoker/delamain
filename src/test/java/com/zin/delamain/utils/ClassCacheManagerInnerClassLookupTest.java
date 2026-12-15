package com.zin.delamain.utils;

import com.zin.delamain.core.HeadlessJadxWrapper;

import jadx.api.JavaClass;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for P0-2 / P1-2: {@link ClassCacheManager#findClass} must resolve inner classes
 * named with a deobfuscated/renamed outer class plus JVM {@code '$'} inner syntax (e.g.
 * {@code pkg.C72421d$b}), as well as alias-inner and dot-separated hybrid forms.
 */
class ClassCacheManagerInnerClassLookupTest {

    @AfterEach
    void cleanup() {
        ClassCacheManager.resetForTests();
    }

    @Test
    @SuppressWarnings("JadxInternalApiUsage")
    void findClassResolvesDeobfuscatedOuterWithDollarInnerClass(@TempDir Path workDir) throws Exception {
        File apk = new File("test-harness/real/UnCrackable-Level1.apk");
        assertTrue(apk.exists(), "test APK must exist: " + apk.getAbsolutePath());

        HeadlessJadxWrapper wrapper = new HeadlessJadxWrapper(List.of(apk), workDir.resolve("out").toFile(), 2);
        wrapper.load();
        try {
            ClassCacheManager.resetForTests();
            ClassCacheManager.initCache(wrapper);
            Map<String, JavaClass> cache = ClassCacheManager.getCache();

            JavaClass targetInner = null;
            JavaClass targetOuter = null;
            for (JavaClass cls : wrapper.getClassesWithInners()) {
                if (cls.isInner() && cls.getTopParentClass() != null && cls.getTopParentClass() != cls) {
                    String raw = cls.getRawName();
                    if (raw != null && raw.indexOf('$') > 0 && raw.indexOf('$') == raw.lastIndexOf('$')) {
                        targetInner = cls;
                        targetOuter = cls.getTopParentClass();
                        break;
                    }
                }
            }
            assertNotNull(targetInner, "fixture APK must have at least one direct inner class");
            assertNotNull(targetOuter, "inner class must have an enclosing top-level outer class");

            String rawOuter = targetOuter.getRawName();
            String rawInner = targetInner.getRawName();
            String rawInnerSuffix = rawInner.substring(rawInner.indexOf('$') + 1);

            // Simulate deobfuscation / rename of the outer class (e.g. pkg.d -> pkg.C72421d).
            String prevOuterFull = targetOuter.getFullName();
            targetOuter.getClassNode().rename("C72421d");
            ClassCacheManager.reindexRenamedClass(targetOuter, prevOuterFull);
            Map<String, JavaClass> updatedCache = ClassCacheManager.getCache();

            String renamedOuterFull = targetOuter.getFullName();
            assertTrue(renamedOuterFull.endsWith(".C72421d") || renamedOuterFull.equals("C72421d"),
                "outer class must carry renamed alias: " + renamedOuterFull);

            // 1. Deobfuscated outer + '$' + raw inner name (the exact production 404 pattern: ged.C72421d$b).
            String hybridDollar = renamedOuterFull + "$" + rawInnerSuffix;
            assertSame(targetInner, ClassCacheManager.findClass(updatedCache, hybridDollar),
                "must resolve deobfuscated outer + '$' + raw inner: " + hybridDollar);

            // 2. Deobfuscated outer + '$' + alias inner name.
            String aliasDollar = renamedOuterFull + "$" + targetInner.getName();
            assertSame(targetInner, ClassCacheManager.findClass(updatedCache, aliasDollar),
                "must resolve deobfuscated outer + '$' + alias inner: " + aliasDollar);

            // 3. Raw outer + '$' + raw inner name continues to work.
            assertSame(targetInner, ClassCacheManager.findClass(updatedCache, rawOuter + "$" + rawInnerSuffix),
                "raw outer + '$' + raw inner must resolve");

            // 4. Deobfuscated outer + '.' + raw inner name.
            String hybridDot = renamedOuterFull + "." + rawInnerSuffix;
            assertSame(targetInner, ClassCacheManager.findClass(updatedCache, hybridDot),
                "must resolve deobfuscated outer + '.' + raw inner: " + hybridDot);
        } finally {
            wrapper.close();
        }
    }
}
