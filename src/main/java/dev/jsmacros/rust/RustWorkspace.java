// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class RustWorkspace {
    static final List<String> SDK_RESOURCES = List.of(
            "Cargo.toml",
            "src/lib.rs",
            "src/java.rs",
            "src/macros.rs",
            "src/callbacks.rs",
            "src/api.rs"
    );

    private static final Object SYNC_LOCK = new Object();
    private static volatile String cachedSdkDigest;
    private static volatile String cachedSysroot;
    private static volatile boolean sysrootChecked;

    private RustWorkspace() {
    }

    static Path defaultRoot() {
        String user = System.getProperty("user.name", "default").replaceAll("[^A-Za-z0-9._-]", "_");
        return Path.of(System.getProperty("java.io.tmpdir"), "jsmacros-rust-cache-" + user);
    }

    static Path syncSdk(Path rustRoot) throws IOException {
        synchronized (SYNC_LOCK) {
            Path target = rustRoot.toAbsolutePath().normalize().resolve("jsmacros");
            for (String rel : SDK_RESOURCES) {
                byte[] bytes = readResource("/sdk/" + rel);
                Path dest = target.resolve(rel);
                writeIfChanged(dest, bytes);
            }
            return target;
        }
    }

    static String sdkDigest() throws IOException {
        String digest = cachedSdkDigest;
        if (digest != null) {
            return digest;
        }
        MessageDigest md = sha256();
        for (String rel : SDK_RESOURCES) {
            byte[] bytes = readResource("/sdk/" + rel);
            md.update(rel.getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(sha256().digest(bytes));
            md.update((byte) '\n');
        }
        digest = HexFormat.of().formatHex(md.digest());
        cachedSdkDigest = digest;
        return digest;
    }

    static Path findCargoManifest(Path script, Path stopAtParent) {
        if (script == null) {
            return null;
        }
        Path cur = script.toAbsolutePath().normalize().getParent();
        Path boundary = stopAtParent == null ? null : stopAtParent.toAbsolutePath().normalize();
        boolean insideBoundary = boundary != null && cur != null && cur.startsWith(boundary);
        int depth = 0;
        while (cur != null) {
            Path manifest = cur.resolve("Cargo.toml");
            if (Files.isRegularFile(manifest)) {
                return manifest;
            }
            if (insideBoundary) {
                if (cur.equals(boundary)) {
                    break;
                }
            } else if (++depth >= 5) {
                break;
            }
            cur = cur.getParent();
        }
        return null;
    }

    static void syncRustProject(Path sdkDir, Path macroFolder) throws IOException {
        synchronized (SYNC_LOCK) {
            if (macroFolder == null || !Files.isDirectory(macroFolder)) {
                return;
            }
            Path root = macroFolder.toAbsolutePath().normalize();
            if (Files.isRegularFile(root.resolve("Cargo.toml"))) {
                return;
            }
            List<Path> scripts = collectStandaloneScripts(root);
            if (scripts.isEmpty()) {
                return;
            }
            Path normalizedSdk = sdkDir.toAbsolutePath().normalize();
            String json = buildRustProjectJson(normalizedSdk, root, scripts);
            writeIfChanged(root.resolve("rust-project.json"), json.getBytes(StandardCharsets.UTF_8));
        }
    }

    static String sha256Hex(byte[] bytes) {
        return HexFormat.of().formatHex(sha256().digest(bytes));
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static void writeIfChanged(Path dest, byte[] bytes) throws IOException {
        Files.createDirectories(dest.getParent());
        if (Files.isRegularFile(dest) && Arrays.equals(Files.readAllBytes(dest), bytes)) {
            return;
        }
        Path tmp = Files.createTempFile(dest.getParent(), ".tmp-", ".part");
        try {
            Files.write(tmp, bytes);
            moveReplacing(tmp, dest);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static byte[] readResource(String path) throws IOException {
        try (InputStream in = RustWorkspace.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IOException("Missing bundled resource " + path);
            }
            return in.readAllBytes();
        }
    }

    private static List<Path> collectStandaloneScripts(Path root) throws IOException {
        List<Path> scripts = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(root)) {
                    String name = dir.getFileName().toString();
                    if (name.startsWith(".") || name.equals("target") || Files.isRegularFile(dir.resolve("Cargo.toml"))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile() && file.getFileName().toString().endsWith(".rs")) {
                    scripts.add(file.toAbsolutePath().normalize());
                }
                return FileVisitResult.CONTINUE;
            }
        });
        scripts.sort(Comparator.comparing(Path::toString));
        return scripts;
    }

    private static String buildRustProjectJson(Path sdkDir, Path root, List<Path> scripts) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        String sysroot = detectSysroot();
        if (sysroot != null) {
            sb.append("  \"sysroot\": ").append(jsonString(sysroot)).append(",\n");
            Path sysrootSrc = Path.of(sysroot, "lib", "rustlib", "src", "rust", "library");
            if (Files.isDirectory(sysrootSrc)) {
                sb.append("  \"sysroot_src\": ").append(jsonString(sysrootSrc.toString())).append(",\n");
            }
        }
        sb.append("  \"crates\": [\n");
        sb.append("    {\n");
        sb.append("      \"display_name\": \"jsmacros\",\n");
        sb.append("      \"root_module\": ").append(jsonString(sdkDir.resolve("src/lib.rs").toString())).append(",\n");
        sb.append("      \"edition\": \"2021\",\n");
        sb.append("      \"deps\": [],\n");
        sb.append("      \"is_workspace_member\": false\n");
        sb.append("    }");
        for (Path script : scripts) {
            String rel = root.relativize(script).toString().replace('\\', '/');
            if (rel.endsWith(".rs")) {
                rel = rel.substring(0, rel.length() - 3);
            }
            sb.append(",\n    {\n");
            sb.append("      \"display_name\": ").append(jsonString(rel)).append(",\n");
            sb.append("      \"root_module\": ").append(jsonString(script.toString())).append(",\n");
            sb.append("      \"edition\": \"2021\",\n");
            sb.append("      \"deps\": [{ \"crate\": 0, \"name\": \"jsmacros\" }],\n");
            sb.append("      \"is_workspace_member\": true\n");
            sb.append("    }");
        }
        sb.append("\n  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String detectSysroot() {
        if (sysrootChecked) {
            return cachedSysroot;
        }
        String result = null;
        Process process = null;
        try {
            process = new ProcessBuilder("rustc", "--print", "sysroot")
                    .redirectErrorStream(true)
                    .start();
            byte[] out = process.getInputStream().readAllBytes();
            if (process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0) {
                String text = new String(out, StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) {
                    result = text;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception ignored) {
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
        cachedSysroot = result;
        sysrootChecked = true;
        return result;
    }

    private static String jsonString(String value) {
        StringBuilder out = new StringBuilder(value.length() + 4);
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
        return out.toString();
    }
}
