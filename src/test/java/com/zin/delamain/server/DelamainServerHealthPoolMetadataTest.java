package com.zin.delamain.server;

import com.google.gson.Gson;
import com.zin.delamain.core.HeadlessJadxWrapper;
import com.zin.delamain.index.WarmupManager;
import com.zin.delamain.utils.FilePathSandbox;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the lightweight pool-status metadata contract on {@code GET /health}
 * ({@code status}, {@code loaded}, {@code apk_hash}, {@code package_name},
 * {@code warmup_status}, {@code busy}) and read-only sandbox resolution for
 * multi-instance sidecar pool routers.
 */
class DelamainServerHealthPoolMetadataTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Gson GSON = new Gson();

    private DelamainServer server;

    @AfterEach
    void tearDown() {
        DelamainServer.setOomDetectedForTest(false);
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void health_exposes_pool_metadata_unauthenticated_and_with_bearer(@TempDir Path outputDir) throws Exception {
        WarmupManager.resetIdentityForReload();
        HeadlessJadxWrapper wrapper = new HeadlessJadxWrapper(Collections.emptyList(), outputDir.toFile(), 1);
        int port = findFreePort();
        server = new DelamainServer(wrapper, port, "127.0.0.1", new AuthConfig("secret-pool-token"));
        server.start();

        // Unauthenticated GET /health
        HttpRequest reqNoAuth = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health"))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        HttpResponse<String> respNoAuth = HTTP.send(reqNoAuth, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, respNoAuth.statusCode());

        // Bearer-authenticated GET /health
        HttpRequest reqBearer = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer secret-pool-token")
                .GET()
                .build();
        HttpResponse<String> respBearer = HTTP.send(reqBearer, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, respBearer.statusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> body = GSON.fromJson(respBearer.body(), Map.class);
        assertEquals("healthy", body.get("status"));
        assertEquals(Boolean.FALSE, body.get("loaded"));
        assertEquals(Boolean.FALSE, body.get("apk_loaded"));
        assertTrue(body.containsKey("apk_hash"), "/health must include apk_hash key");
        assertNull(body.get("apk_hash"));
        assertTrue(body.containsKey("package_name"), "/health must include package_name key");
        assertNull(body.get("package_name"));
        assertEquals(List.of(), body.get("input_paths"));
        assertTrue(body.get("warmup_status") instanceof String, "/health must include warmup_status string");
        assertEquals(Boolean.FALSE, body.get("busy"));
    }

    @Test
    void health_returns_503_when_oom_detected(@TempDir Path outputDir) throws Exception {
        HeadlessJadxWrapper wrapper = new HeadlessJadxWrapper(Collections.emptyList(), outputDir.toFile(), 1);
        int port = findFreePort();
        server = new DelamainServer(wrapper, port, "127.0.0.1", new AuthConfig(null, false));
        server.start();

        DelamainServer.setOomDetectedForTest(true);
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health"))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(503, resp.statusCode(), "/health must return HTTP 503 when OOM is detected");

            @SuppressWarnings("unchecked")
            Map<String, Object> body = GSON.fromJson(resp.body(), Map.class);
            assertEquals("oom_detected", body.get("status"));
            assertEquals(Boolean.TRUE, body.get("oom_detected"));
            assertEquals(Boolean.TRUE, body.get("restart_required"));
        } finally {
            DelamainServer.setOomDetectedForTest(false);
        }
    }

    @Test
    void health_exposes_canonical_input_paths_when_loaded(@TempDir Path outputDir) throws Exception {
        File apk = new File("test-harness/real/UnCrackable-Level1.apk");
        assertTrue(apk.exists(), "fixture missing: " + apk.getAbsolutePath());
        HeadlessJadxWrapper wrapper = new HeadlessJadxWrapper(List.of(apk), outputDir.toFile(), 1);
        wrapper.load();
        int port = findFreePort();
        server = new DelamainServer(wrapper, port, "127.0.0.1", new AuthConfig(null, false));
        server.start();
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health"))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());

            @SuppressWarnings("unchecked")
            Map<String, Object> body = GSON.fromJson(resp.body(), Map.class);
            assertEquals(List.of(apk.getCanonicalPath()), body.get("input_paths"));
        } finally {
            wrapper.close();
        }
    }

    @Test
    void health_reports_busy_true_while_reload_is_reserved(@TempDir Path outputDir) throws Exception {
        HeadlessJadxWrapper wrapper = new HeadlessJadxWrapper(Collections.emptyList(), outputDir.toFile(), 1);
        int port = findFreePort();
        server = new DelamainServer(wrapper, port, "127.0.0.1", new AuthConfig(null, false));
        server.start();

        assertTrue(wrapper.beginReload(), "beginReload should succeed on idle wrapper");

        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health"))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> body = GSON.fromJson(resp.body(), Map.class);
        assertEquals(Boolean.TRUE, body.get("busy"));
        assertEquals("loading", body.get("load_state"));
    }

    @Test
    void sandbox_resolves_relative_path_inside_read_only_root_without_writes(@TempDir Path tempRoot) throws Exception {
        Path fixture = Paths.get("test-harness", "real", "UnCrackable-Level1.apk");
        Path roRoot = tempRoot.resolve("files");
        Path subDir = roRoot.resolve("apks");
        Files.createDirectories(subDir);
        Path targetApk = subDir.resolve("sample.apk");
        if (Files.isRegularFile(fixture)) {
            Files.copy(fixture, targetApk);
        } else {
            Files.write(targetApk, new byte[]{0x50, 0x4b, 0x03, 0x04});
        }

        // Make root and subdir read-only to simulate :ro Docker volume mount
        subDir.toFile().setWritable(false);
        roRoot.toFile().setWritable(false);
        try {
            FilePathSandbox sandbox = new FilePathSandbox(roRoot.toRealPath());
            Path resolved = sandbox.resolveWithinRoot("apks/sample.apk");
            assertEquals(targetApk.toRealPath(), resolved);
            assertTrue(Files.isReadable(resolved));
            assertFalse(Files.exists(roRoot.resolve("deobf-renames.jobf")));
        } finally {
            roRoot.toFile().setWritable(true);
            subDir.toFile().setWritable(true);
        }
    }
}
