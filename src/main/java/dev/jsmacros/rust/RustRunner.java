// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

final class RustRunner {
    private static final ReentrantLock SDK_LOCK = new ReentrantLock();
    private static final ConcurrentHashMap<String, ReentrantLock> BIN_LOCKS = new ConcurrentHashMap<>();
    private static volatile String cachedRustcVersion;

    private Path directory;
    private Process process;
    private volatile boolean stopped;

    private RustRunner() {
    }

    static void run(Path file, String source, String eventName, Consumer<String> log) throws Exception {
        run(file, source, eventName, log, null, null, null);
    }

    static void run(Path file, String source, String eventName, Consumer<String> log, RustBridge.Api api) throws Exception {
        run(file, source, eventName, log, api, null, null);
    }

    static void run(
            Path file,
            String source,
            String eventName,
            Consumer<String> log,
            RustBridge.Api api,
            Path rustRoot,
            Path macroFolder
    ) throws Exception {
        Objects.requireNonNull(log, "log");
        if (source == null && file == null) {
            throw new IllegalArgumentException("A Rust file or source is required");
        }
        Path script = file == null ? null : file.toAbsolutePath().normalize();
        Path workspaceRoot = (rustRoot == null ? RustWorkspace.defaultRoot() : rustRoot).toAbsolutePath().normalize();
        RustRunner runner = new RustRunner();
        Thread shutdown = new Thread(() -> {
            try {
                runner.close();
            } catch (IOException ignored) {
            }
        }, "jsmacros-rust-shutdown");
        try {
            Runtime.getRuntime().addShutdownHook(shutdown);
            Path directory;
            synchronized (runner) {
                if (runner.stopped) {
                    throw new InterruptedException("Rust runner stopped");
                }
                directory = Files.createTempDirectory("jsmacros-rust-");
                runner.directory = directory;
            }
            Path executable;
            Path workingDir = script == null ? null : script.getParent();
            Path manifest = source == null ? RustWorkspace.findCargoManifest(script, macroFolder) : null;
            if (manifest != null) {
                RustWorkspace.syncSdk(workspaceRoot);
                executable = runner.buildCargo(manifest, script);
                workingDir = manifest.getParent();
            } else if (source == null) {
                executable = runner.buildCachedStandalone(script, api != null, workspaceRoot, directory);
            } else {
                Path input = directory.resolve("main.rs");
                Files.writeString(input, source, StandardCharsets.UTF_8);
                executable = directory.resolve(executableName());
                ProcessBuilder compiler = new ProcessBuilder(
                        "rustc", "--edition=2021", "--crate-name", "jsmacros_script",
                        input.toString(), "-o", executable.toString());
                if (api != null) {
                    Path rlib = ensureCachedSdkRlib(workspaceRoot, runner);
                    compiler.command().add("--extern");
                    compiler.command().add("jsmacros=" + rlib);
                }
                runner.compile(compiler);
            }
            Path errors = directory.resolve("stderr.txt");
            ProcessBuilder runtime = new ProcessBuilder(executable.toString()).redirectError(errors.toFile());
            if (workingDir != null && Files.isDirectory(workingDir)) {
                runtime.directory(workingDir.toFile());
            }
            runtime.environment().put("JSMACROS_EVENT", eventName == null ? "" : eventName);
            int runtimeExit = runner.execute(runtime, log, api == null ? null : new RustBridge(runtime, api));
            if (runtimeExit != 0) {
                String stderr = Files.exists(errors)
                        ? new String(Files.readAllBytes(errors), StandardCharsets.UTF_8) : "";
                throw new IOException("Rust script failed (exit " + runtimeExit + "):\n" + stderr);
            }
        } finally {
            try {
                runner.close();
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown);
                } catch (IllegalStateException ignored) {
                }
            }
        }
    }

    static Path ensureCachedSdkRlib(Path rustRoot) throws Exception {
        return ensureCachedSdkRlib(rustRoot.toAbsolutePath().normalize(), new RustRunner());
    }

    private static Path ensureCachedSdkRlib(Path rustRoot, RustRunner runner) throws Exception {
        String sdkKey = RustWorkspace.sha256Hex(
                (rustcFingerprint() + "\0" + RustWorkspace.sdkDigest()).getBytes(StandardCharsets.UTF_8));
        Path rlib = rustRoot.resolve("cache/sdk").resolve(sdkKey).resolve("libjsmacros.rlib");
        if (Files.isRegularFile(rlib)) {
            return rlib;
        }
        SDK_LOCK.lockInterruptibly();
        try {
            if (Files.isRegularFile(rlib)) {
                return rlib;
            }
            Path sdkDir = RustWorkspace.syncSdk(rustRoot);
            Files.createDirectories(rlib.getParent());
            Path tmp = Files.createTempFile(rlib.getParent(), ".libjsmacros-", ".rlib");
            try {
                runner.compile(new ProcessBuilder(
                        "rustc", "--edition=2021", "--crate-name", "jsmacros", "--crate-type=rlib",
                        "-C", "debuginfo=0", "--cap-lints=allow",
                        sdkDir.resolve("src/lib.rs").toString(), "-o", tmp.toString()));
                RustWorkspace.moveReplacing(tmp, rlib);
            } finally {
                Files.deleteIfExists(tmp);
            }
            return rlib;
        } finally {
            SDK_LOCK.unlock();
        }
    }

    private Path buildCachedStandalone(Path script, boolean withSdk, Path workspaceRoot, Path tempDir) throws Exception {
        String rustc = rustcFingerprint();
        String sdkPart = withSdk
                ? RustWorkspace.sha256Hex((rustc + "\0" + RustWorkspace.sdkDigest()).getBytes(StandardCharsets.UTF_8))
                : "no-sdk";
        byte[] scriptBytes = Files.readAllBytes(script);
        MessageDigest md = RustWorkspace.sha256();
        md.update(rustc.getBytes(StandardCharsets.UTF_8));
        md.update((byte) 0);
        md.update(sdkPart.getBytes(StandardCharsets.UTF_8));
        md.update((byte) 0);
        md.update(script.toString().getBytes(StandardCharsets.UTF_8));
        md.update((byte) 0);
        md.update(RustWorkspace.sha256().digest(scriptBytes));
        String entryKey = java.util.HexFormat.of().formatHex(md.digest());

        Path binDir = workspaceRoot.resolve("cache/bins").resolve(entryKey);
        Path cachedExe = binDir.resolve(executableName());
        Path depsMeta = binDir.resolve("deps.txt");
        ReentrantLock lock = BIN_LOCKS.computeIfAbsent(entryKey, ignored -> new ReentrantLock());
        lock.lockInterruptibly();
        try {
            if (Files.isRegularFile(cachedExe) && Files.isExecutable(cachedExe) && verifyDeps(depsMeta)) {
                return cachedExe;
            }
            Path tmpExe = tempDir.resolve(executableName());
            Path tmpDep = tempDir.resolve("script.d");
            ProcessBuilder compiler = new ProcessBuilder(
                    "rustc", "--edition=2021", "--crate-name", "jsmacros_script",
                    script.toString(), "-o", tmpExe.toString(),
                    "--emit=dep-info=" + tmpDep + ",link");
            if (withSdk) {
                Path rlib = ensureCachedSdkRlib(workspaceRoot, this);
                compiler.command().add("--extern");
                compiler.command().add("jsmacros=" + rlib);
            }
            compile(compiler);

            String depsContent = buildDepsMetadata(tmpDep);
            Files.createDirectories(binDir);
            Path stageExe = Files.createTempFile(binDir, ".bin-", ".tmp");
            try {
                RustWorkspace.moveReplacing(tmpExe, stageExe);
                stageExe.toFile().setExecutable(true, false);
                RustWorkspace.moveReplacing(stageExe, cachedExe);
                RustWorkspace.writeIfChanged(depsMeta, depsContent.getBytes(StandardCharsets.UTF_8));
            } finally {
                Files.deleteIfExists(stageExe);
            }
            return cachedExe;
        } finally {
            lock.unlock();
        }
    }

    private Path buildCargo(Path manifest, Path script) throws Exception {
        Path cargoDir = manifest.getParent();
        List<String> command = new ArrayList<>();
        command.add("cargo");
        command.add("build");
        command.add("--manifest-path");
        command.add(manifest.toString());
        String binName = inferCargoBinName(cargoDir, script);
        if (binName != null) {
            command.add("--bin");
            command.add(binName);
        }
        command.add("--message-format=json-render-diagnostics");
        command.add("--quiet");

        List<String> jsonLines = new ArrayList<>();
        StringBuilder stderr = new StringBuilder();
        Path stderrFile = directory.resolve("cargo-stderr.txt");
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(cargoDir.toFile())
                .redirectError(stderrFile.toFile());
        int exit = execute(builder, jsonLines::add, null);
        if (Files.exists(stderrFile)) {
            stderr.append(Files.readString(stderrFile, StandardCharsets.UTF_8));
        }
        if (exit != 0) {
            throw new IOException("Rust compilation failed (exit " + exit + "):\n" + stderr);
        }
        Path matched = null;
        Path fallback = null;
        for (String line : jsonLines) {
            if (!"compiler-artifact".equals(jsonStringField(line, "reason")) || line.contains("\"custom-build\"")) {
                continue;
            }
            String exe = jsonStringField(line, "executable");
            if (exe == null) {
                continue;
            }
            Path exePath = Path.of(exe);
            String srcPath = jsonStringField(line, "src_path");
            if (srcPath != null && Path.of(srcPath).toAbsolutePath().normalize().equals(script)) {
                matched = exePath;
            } else {
                fallback = exePath;
            }
        }
        Path result = matched != null ? matched : fallback;
        if (result == null || !Files.isRegularFile(result)) {
            throw new IOException("Cargo build produced no binary executable for " + script);
        }
        return result;
    }

    private static String inferCargoBinName(Path cargoDir, Path script) {
        Path binDir = cargoDir.resolve("src/bin").toAbsolutePath().normalize();
        Path parent = script.getParent();
        if (parent == null) {
            return null;
        }
        if (parent.equals(binDir)) {
            String name = script.getFileName().toString();
            return name.endsWith(".rs") ? name.substring(0, name.length() - 3) : name;
        }
        if ("main.rs".equals(script.getFileName().toString()) && binDir.equals(parent.getParent())) {
            return parent.getFileName().toString();
        }
        return null;
    }

    private static String jsonStringField(String json, String key) {
        String needle = "\"" + key + "\":";
        int idx = 0;
        while (idx < json.length()) {
            int pos = json.indexOf(needle, idx);
            if (pos < 0) {
                return null;
            }
            int i = pos + needle.length();
            while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
                i++;
            }
            if (i >= json.length()) {
                return null;
            }
            if (json.startsWith("null", i)) {
                return null;
            }
            if (json.charAt(i) != '"') {
                idx = i;
                continue;
            }
            i++;
            StringBuilder out = new StringBuilder();
            while (i < json.length()) {
                char c = json.charAt(i++);
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\' && i < json.length()) {
                    char esc = json.charAt(i++);
                    switch (esc) {
                        case '"', '\\', '/' -> out.append(esc);
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'u' -> {
                            if (i + 4 <= json.length()) {
                                out.append((char) Integer.parseInt(json.substring(i, i + 4), 16));
                                i += 4;
                            }
                        }
                        default -> out.append(esc);
                    }
                } else {
                    out.append(c);
                }
            }
            return null;
        }
        return null;
    }

    private static String buildDepsMetadata(Path depFile) throws IOException {
        if (!Files.isRegularFile(depFile)) {
            return "";
        }
        String raw = Files.readString(depFile, StandardCharsets.UTF_8)
                .replace("\\\r\n", " ")
                .replace("\\\n", " ");
        StringBuilder out = new StringBuilder();
        for (String line : raw.split("\\R")) {
            int colon = findRuleColon(line);
            if (colon < 0) {
                continue;
            }
            for (String token : splitMakefileTokens(line.substring(colon + 1))) {
                Path dep = Path.of(token).toAbsolutePath().normalize();
                if (Files.isRegularFile(dep)) {
                    String hash = RustWorkspace.sha256Hex(Files.readAllBytes(dep));
                    out.append(hash).append('\t').append(dep).append('\n');
                }
            }
        }
        return out.toString();
    }

    private static boolean verifyDeps(Path depsMeta) throws IOException {
        if (!Files.isRegularFile(depsMeta)) {
            return false;
        }
        List<String> lines = Files.readAllLines(depsMeta, StandardCharsets.UTF_8);
        for (String line : lines) {
            if (line.isEmpty()) {
                continue;
            }
            int tab = line.indexOf('\t');
            if (tab <= 0) {
                return false;
            }
            String expectedHash = line.substring(0, tab);
            Path path = Path.of(line.substring(tab + 1));
            if (!Files.isRegularFile(path)) {
                return false;
            }
            String actualHash = RustWorkspace.sha256Hex(Files.readAllBytes(path));
            if (!expectedHash.equals(actualHash)) {
                return false;
            }
        }
        return true;
    }

    private static int findRuleColon(String line) {
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && i + 1 < line.length()) {
                i++;
                continue;
            }
            if (c == ':' && (i + 1 == line.length() || Character.isWhitespace(line.charAt(i + 1)))) {
                return i;
            }
        }
        return -1;
    }

    private static List<String> splitMakefileTokens(String text) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                char next = text.charAt(i + 1);
                if (next == ' ' || next == '#' || next == '\\' || next == ':') {
                    current.append(next);
                    i++;
                    continue;
                }
            }
            if (Character.isWhitespace(c)) {
                if (!current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static String rustcFingerprint() throws Exception {
        String cached = cachedRustcVersion;
        if (cached != null) {
            return cached;
        }
        Process running = null;
        try {
            running = new ProcessBuilder("rustc", "-vV").redirectErrorStream(true).start();
            byte[] out = running.getInputStream().readAllBytes();
            if (!running.waitFor(10, TimeUnit.SECONDS)) {
                throw new IOException("Timed out running rustc -vV");
            }
            String text = new String(out, StandardCharsets.UTF_8).trim();
            if (running.exitValue() != 0 || text.isEmpty()) {
                throw new IOException("rustc -vV failed (exit " + running.exitValue() + "): " + text);
            }
            cachedRustcVersion = text;
            return text;
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("rustc -vV")) {
                throw e;
            }
            throw new IOException("Could not start rustc: " + e.getMessage(), e);
        } finally {
            if (running != null && running.isAlive()) {
                running.destroyForcibly();
            }
        }
    }

    private static String executableName() {
        return System.getProperty("os.name").startsWith("Windows") ? "script.exe" : "script";
    }

    private void compile(ProcessBuilder compiler) throws Exception {
        StringBuilder diagnostics = new StringBuilder();
        int exit = execute(compiler.redirectErrorStream(true), line -> diagnostics.append(line).append('\n'), null);
        if (exit != 0) {
            throw new IOException("Rust compilation failed (exit " + exit + "):\n" + diagnostics);
        }
    }

    private int execute(ProcessBuilder builder, Consumer<String> output, RustBridge bridge) throws Exception {
        Process running;
        synchronized (this) {
            if (stopped) {
                throw new InterruptedException("Rust runner stopped");
            }
            try {
                running = builder.start();
                process = running;
            } catch (IOException e) {
                throw new IOException("Could not start " + builder.command().getFirst() + ": " + e.getMessage(), e);
            }
        }
        FutureTask<Void> reader = new FutureTask<>(() -> {
            try (var lines = new BufferedReader(new InputStreamReader(
                    running.getInputStream(), StandardCharsets.UTF_8))) {
                while (!stopped && !Thread.currentThread().isInterrupted()) {
                    String line = lines.readLine();
                    if (line == null || stopped || Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    if (bridge == null) output.accept(line);
                    else bridge.receive(line, output);
                }
            } finally {
                if (bridge != null) bridge.finish();
            }
            return null;
        });
        try {
            if (bridge == null) running.getOutputStream().close();
            else bridge.writeTo(running.outputWriter(StandardCharsets.UTF_8));
            Thread.startVirtualThread(reader);
            if (bridge != null) bridge.dispatch();
            try {
                reader.get();
            } catch (ExecutionException e) {
                if (e.getCause() instanceof Exception exception) {
                    throw exception;
                }
                throw (Error) e.getCause();
            }
            return running.waitFor();
        } catch (Exception | Error e) {
            stopped = true;
            throw e;
        } finally {
            if (bridge != null) bridge.finish();
            reader.cancel(true);
            stopProcess();
        }
    }

    private synchronized void stopProcess() {
        if (process == null) {
            return;
        }
        try (var descendants = process.descendants()) {
            descendants.forEach(child -> {
                try {
                    child.destroyForcibly();
                } catch (UnsupportedOperationException | SecurityException ignored) {
                }
            });
        } catch (UnsupportedOperationException | SecurityException ignored) {
        }
        if (process.isAlive()) {
            process.destroyForcibly();
            process.onExit().join();
        }
        process = null;
    }

    private synchronized void close() throws IOException {
        stopped = true;
        stopProcess();
        if (directory != null && Files.exists(directory)) {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }
}
