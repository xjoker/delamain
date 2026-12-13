package com.zin.delamain.server.routes;

import com.zin.delamain.utils.JadxApiAdapter;
import jadx.api.JadxArgs;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.core.dex.instructions.args.ArgType;
import jadx.core.dex.nodes.ProcessState;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Item 4 ("get_native_surface"): the Ghidra/unidbg handoff worklist — real {@code native}
 * methods (with JNI mangled-name candidates) plus {@code System.loadLibrary}/{@code load}
 * targets — built purely from real UnCrackable-Level2.apk data (which genuinely declares a
 * native method and calls {@code System.loadLibrary("foo")}), no synthetic fixtures.
 */
class GeneralRoutesNativeSurfaceTest {

    private static JadxDecompiler jadx;

    @BeforeAll
    static void setUp() {
        File apk = new File("test-harness/real/UnCrackable-Level2.apk");
        assertTrue(apk.exists(), "test APK must exist: " + apk.getAbsolutePath());
        JadxArgs args = new JadxArgs();
        args.setInputFile(apk);
        args.setSkipResources(true);
        jadx = new JadxDecompiler(args);
        jadx.load();
    }

    @AfterAll
    static void tearDown() {
        if (jadx != null) jadx.close();
    }

    @Test
    void collectsRealNativeMethodWithJniNameCandidate() {
        List<Map<String, Object>> natives = GeneralRoutes.collectNativeMethods(jadx.getClasses());
        assertFalse(natives.isEmpty(), "expected at least one native method in UnCrackable-Level2.apk");

        Map<String, Object> initMethod = natives.stream()
                .filter(m -> "sg.vantagepoint.uncrackable2.MainActivity".equals(m.get("class_name"))
                        && "init".equals(m.get("method_name")))
                .findFirst()
                .orElse(null);
        assertTrue(initMethod != null, "expected native method 'init' in MainActivity: " + natives);
        assertEquals("Java_sg_vantagepoint_uncrackable2_MainActivity_init", initMethod.get("jni_name_candidate"));
        assertEquals("Java_sg_vantagepoint_uncrackable2_MainActivity_init", initMethod.get("jni_short_name"));
        assertEquals("Java_sg_vantagepoint_uncrackable2_MainActivity_init__", initMethod.get("jni_long_name"));
        assertEquals("()V", initMethod.get("jvm_descriptor"));
        assertEquals("void", initMethod.get("return_type"));
        assertEquals(Boolean.FALSE, initMethod.get("is_static"));

        // Also check CodeCheck.bar([B)Z in UnCrackable-Level2.apk
        Map<String, Object> barMethod = natives.stream()
                .filter(m -> "sg.vantagepoint.uncrackable2.CodeCheck".equals(m.get("class_name"))
                        && "bar".equals(m.get("method_name")))
                .findFirst()
                .orElse(null);
        assertTrue(barMethod != null, "expected native method 'bar' in CodeCheck: " + natives);
        assertEquals("([B)Z", barMethod.get("jvm_descriptor"));
        assertEquals("boolean", barMethod.get("return_type"));
        assertEquals("Java_sg_vantagepoint_uncrackable2_CodeCheck_bar___3B", barMethod.get("jni_long_name"));
    }

    @Test
    void jniLongNameAndDescriptorsFollowJniSpec() {
        assertEquals("I", GeneralRoutes.argTypeToJvmDescriptor(ArgType.INT));
        assertEquals("Ljava/lang/String;", GeneralRoutes.argTypeToJvmDescriptor(ArgType.STRING));
        assertEquals("[B", GeneralRoutes.argTypeToJvmDescriptor(ArgType.array(ArgType.BYTE)));
        assertEquals("[[Ljava/lang/String;",
                GeneralRoutes.argTypeToJvmDescriptor(ArgType.array(ArgType.array(ArgType.STRING))));

        String longName = GeneralRoutes.jniLongName(
                "com.example.Outer$Inner_1", "check_sig", "Ljava/lang/String;[B");
        assertEquals("Java_com_example_Outer_00024Inner_11_check_1sig__Ljava_lang_String_2_3B", longName);
    }

    @Test
    void collectsRealLoadLibraryCall() {
        List<Map<String, Object>> libs = GeneralRoutes.collectLoadedLibraries(jadx.getClasses());
        assertTrue(libs.stream().anyMatch(l -> "foo".equals(l.get("name"))),
                "expected System.loadLibrary(\"foo\") to be found: " + libs);
    }

    @Test
    void jniNameEscapesUnderscoresBeforeDots() {
        // Escaping order matters: an original '_' becomes '_1' BEFORE '.' becomes '_', otherwise
        // a freshly-created '_' (from a dot) would be indistinguishable from an original one.
        String candidate = GeneralRoutes.jniNameCandidate("com.example.my_pkg.My_Class", "do_thing");
        assertEquals("Java_com_example_my_1pkg_My_1Class_do_1thing", candidate);
    }

    @Test
    void nativeSurfaceDoesNotTriggerClassDecompilationOrSnapshotCacheGrowth() {
        File apk = new File("test-harness/real/UnCrackable-Level2.apk");
        JadxArgs args = new JadxArgs();
        args.setInputFile(apk);
        args.setSkipResources(true);
        try (JadxDecompiler freshJadx = new JadxDecompiler(args)) {
            freshJadx.load();
            List<JavaClass> freshClasses = freshJadx.getClassesWithInners();
            assertFalse(freshClasses.isEmpty());
            java.util.IdentityHashMap<JavaClass, ProcessState> statesBefore = new java.util.IdentityHashMap<>();
            int notLoadedBefore = 0;
            for (JavaClass cls : freshClasses) {
                ProcessState st = cls.getClassNode().getState();
                statesBefore.put(cls, st);
                if (st == ProcessState.NOT_LOADED) {
                    notLoadedBefore++;
                }
            }
            assertTrue(notLoadedBefore > 500,
                    "expected real DEX classes to start NOT_LOADED before scan, got " + notLoadedBefore);

            JadxApiAdapter.clearAllSnapshotCaches();
            GeneralRoutes routes = new GeneralRoutes(null);
            Map<String, Object> response = routes.buildNativeSurface(freshClasses, true);

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> natives = (List<Map<String, Object>>) response.get("native_methods");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> libs = (List<Map<String, Object>>) response.get("loaded_libraries");
            assertTrue(natives.size() >= 2, "expected native methods without decompiling: " + natives);
            assertTrue(libs.stream().anyMatch(l -> "foo".equals(l.get("name"))),
                    "expected System.loadLibrary(\"foo\") via DEX scan without decompiling: " + libs);

            for (JavaClass cls : freshClasses) {
                assertEquals(statesBefore.get(cls), cls.getClassNode().getState(),
                        "native-surface must never trigger ClassNode.decompile(): " + cls.getFullName());
            }
            assertEquals(0, JadxApiAdapter.getSnapshotCacheStats().get("method_snapshot_classes"),
                    "native-surface must not populate JadxApiAdapter methodSnapshotCache across all classes");
        }
    }

    @Test
    void supportsPackagePrefixFilteringAndTrailingDotNormalization() {
        GeneralRoutes routes = new GeneralRoutes(null);
        List<JavaClass> allClasses = jadx.getClassesWithInners();

        // Scoped package query runs lightweight DEX loadLibrary scan even when warmupReady=false.
        Map<String, Object> scoped = routes.buildNativeSurface(
                allClasses, false, "sg.vantagepoint.uncrackable2.", 0, 100);
        assertEquals("sg.vantagepoint.uncrackable2", scoped.get("package_filter"));
        assertEquals("ready", scoped.get("libraries_status"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> natives = (List<Map<String, Object>>) scoped.get("native_methods");
        assertTrue(natives.size() >= 2, "expected native methods in sg.vantagepoint.uncrackable2: " + natives);
        assertTrue(natives.stream().allMatch(
                m -> String.valueOf(m.get("class_name")).startsWith("sg.vantagepoint.uncrackable2.")));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> libs = (List<Map<String, Object>>) scoped.get("loaded_libraries");
        assertTrue(libs.stream().anyMatch(l -> "foo".equals(l.get("name"))),
                "expected scoped DEX loadLibrary scan to find 'foo': " + libs);

        // Partial segment prefix ("sg.vantage") must NOT match "sg.vantagepoint.*".
        Map<String, Object> partial = routes.buildNativeSurface(allClasses, true, "sg.vantage", 0, 100);
        assertEquals(0, partial.get("native_method_count"));
        assertEquals(0, partial.get("loaded_library_count"));
    }

    @Test
    void supportsOffsetAndLimitPagination() {
        GeneralRoutes routes = new GeneralRoutes(null);
        List<JavaClass> allClasses = jadx.getClassesWithInners();

        Map<String, Object> page1 = routes.buildNativeSurface(
                allClasses, false, "sg.vantagepoint.uncrackable2", 0, 1);
        int total = (Integer) page1.get("total_native_methods");
        assertTrue(total >= 2, "expected at least 2 native methods in test APK, got " + total);
        assertEquals(1, page1.get("native_method_count"));
        assertEquals(0, page1.get("offset"));
        assertEquals(1, page1.get("limit"));
        assertEquals(Boolean.TRUE, page1.get("has_more"));
        assertEquals(Boolean.TRUE, page1.get("truncated"));
        assertEquals(1, page1.get("next_offset"));

        Map<String, Object> page2 = routes.buildNativeSurface(
                allClasses, false, "sg.vantagepoint.uncrackable2", 1, 1);
        assertEquals(1, page2.get("native_method_count"));
        assertEquals(1, page2.get("offset"));
        assertEquals(total, page2.get("total_native_methods"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> p1List = (List<Map<String, Object>>) page1.get("native_methods");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> p2List = (List<Map<String, Object>>) page2.get("native_methods");
        assertFalse(p1List.get(0).get("jni_name_candidate").equals(p2List.get(0).get("jni_name_candidate")),
                "page 1 and page 2 should return distinct native methods");

        Map<String, Object> pastEnd = routes.buildNativeSurface(
                allClasses, false, "sg.vantagepoint.uncrackable2", 999, 10);
        assertEquals(0, pastEnd.get("native_method_count"));
        assertEquals(Boolean.FALSE, pastEnd.get("has_more"));
        assertEquals(total, pastEnd.get("total_native_methods"));
    }
}
