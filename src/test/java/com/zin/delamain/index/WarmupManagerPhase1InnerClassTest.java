package com.zin.delamain.index;

import com.zin.delamain.core.HeadlessJadxWrapper;

import jadx.api.JavaClass;
import jadx.core.dex.nodes.ClassNode;
import jadx.core.dex.nodes.ProcessState;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for P1-3: Phase-1 warmup must only decompile top-level classes and must reset
 * {@link ProcessState#GENERATED_AND_UNLOADED} recursively across inner classes after
 * {@link JavaClass#unload()}, avoiding {@code Method arg registers not loaded ... PROCESS_COMPLETE}
 * inside {@code ClassGen.addInnerClass}.
 */
class WarmupManagerPhase1InnerClassTest {

    private static HeadlessJadxWrapper loadFixtureApk(Path workDir) throws Exception {
        File apk = new File("test-harness/real/UnCrackable-Level1.apk");
        assertTrue(apk.exists(), "test APK must exist: " + apk.getAbsolutePath());
        HeadlessJadxWrapper wrapper = new HeadlessJadxWrapper(List.of(apk), new File(workDir.toFile(), "out"), 2);
        wrapper.load();
        return wrapper;
    }

    @Test
    void filterTopLevelTargetsExcludesInnerClassesAndKeepsTopLevel(@TempDir Path workDir) throws Exception {
        assertTrue(WarmupManager.filterTopLevelTargets(null).isEmpty());
        assertTrue(WarmupManager.filterTopLevelTargets(List.of()).isEmpty());

        HeadlessJadxWrapper wrapper = loadFixtureApk(workDir);
        try {
            List<JavaClass> allWithInners = wrapper.getClassesWithInners();
            List<JavaClass> topLevelOnly = wrapper.getClasses();
            assertTrue(allWithInners.size() > topLevelOnly.size(),
                    "precondition: fixture APK must contain inner classes");

            List<JavaClass> filtered = WarmupManager.filterTopLevelTargets(allWithInners);
            assertEquals(topLevelOnly.size(), filtered.size(),
                    "Phase-1 target filter must retain every top-level class and drop every inner class");
            for (JavaClass cls : filtered) {
                assertFalse(cls.isInner(), "filtered Phase-1 target must not be an inner class: " + cls.getRawName());
                assertFalse(WarmupManager.isInnerClass(cls),
                        "isInnerClass must be false for filtered target: " + cls.getRawName());
            }
        } finally {
            wrapper.close();
        }
    }

    @Test
    @SuppressWarnings("JadxInternalApiUsage")
    void markUnloadedRecursiveResetsTopAndNestedInnerClasses(@TempDir Path workDir) throws Exception {
        assertDoesNotThrow(() -> WarmupManager.markUnloadedRecursive(null));

        HeadlessJadxWrapper wrapper = loadFixtureApk(workDir);
        try {
            ClassNode outerNode = null;
            ClassNode extraChild = null;
            for (JavaClass cls : wrapper.getClasses()) {
                ClassNode node = cls.getClassNode();
                if (outerNode == null && node != null && !node.getInnerClasses().isEmpty()) {
                    outerNode = node;
                } else if (extraChild == null && node != null && node.getInnerClasses().isEmpty()) {
                    extraChild = node;
                }
            }
            assertNotNull(outerNode, "precondition: fixture APK must have a top-level class with inner classes");
            assertNotNull(extraChild, "precondition: fixture APK must have a second class for 2-level nesting test");

            // Attach a second level of inner nesting so recursion beyond depth 1 is verified.
            ClassNode directInner = outerNode.getInnerClasses().get(0);
            directInner.addInnerClass(extraChild);

            outerNode.setState(ProcessState.PROCESS_COMPLETE);
            for (ClassNode inner : outerNode.getInnerClasses()) {
                inner.setState(ProcessState.PROCESS_COMPLETE);
            }
            extraChild.setState(ProcessState.PROCESS_COMPLETE);

            WarmupManager.markUnloadedRecursive(outerNode);

            assertEquals(ProcessState.GENERATED_AND_UNLOADED, outerNode.getState(),
                    "top-level ClassNode must be reset to GENERATED_AND_UNLOADED");
            for (ClassNode inner : outerNode.getInnerClasses()) {
                assertEquals(ProcessState.GENERATED_AND_UNLOADED, inner.getState(),
                        "direct inner ClassNode must be reset to GENERATED_AND_UNLOADED: " + inner.getRawName());
            }
            assertEquals(ProcessState.GENERATED_AND_UNLOADED, extraChild.getState(),
                    "nested inner ClassNode (depth 2) must be reset to GENERATED_AND_UNLOADED");
        } finally {
            wrapper.close();
        }
    }

    @Test
    @SuppressWarnings("JadxInternalApiUsage")
    void decompileUnloadMarkRecursiveAndRedecodeSucceedsForOuterWithInners(@TempDir Path workDir) throws Exception {
        HeadlessJadxWrapper wrapper = loadFixtureApk(workDir);
        try {
            JavaClass outerWithInners = null;
            for (JavaClass cls : wrapper.getClasses()) {
                ClassNode node = cls.getClassNode();
                if (node != null && !node.getInnerClasses().isEmpty()) {
                    outerWithInners = cls;
                    break;
                }
            }
            assertNotNull(outerWithInners, "precondition: fixture APK must have a top-level class with inner classes");

            String firstCode = outerWithInners.getCode();
            assertNotNull(firstCode);
            assertFalse(firstCode.isEmpty(), "initial top-level decompile must produce Java source");

            outerWithInners.unload();
            WarmupManager.markUnloadedRecursive(outerWithInners.getClassNode());

            assertEquals(ProcessState.GENERATED_AND_UNLOADED, outerWithInners.getClassNode().getState());
            for (ClassNode inner : outerWithInners.getClassNode().getInnerClasses()) {
                assertEquals(ProcessState.GENERATED_AND_UNLOADED, inner.getState(),
                        "inner class must be GENERATED_AND_UNLOADED after unload + markUnloadedRecursive");
            }

            // Re-decompiling after unload + recursive state reset must succeed cleanly without
            // throwing Method-arg-registers-not-loaded inside ClassGen.addInnerClass.
            String secondCode = outerWithInners.getCode();
            assertNotNull(secondCode);
            assertFalse(secondCode.isEmpty(), "re-decompile after recursive unload reset must produce Java source");
        } finally {
            wrapper.close();
        }
    }
}
