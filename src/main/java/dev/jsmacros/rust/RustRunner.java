// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;

final class RustRunner {
    private Path directory;
    private Process process;
    private volatile boolean stopped;

    private RustRunner() {
    }

    static void run(Path file, String source, String eventName, Consumer<String> log) throws Exception {
        run(file, source, eventName, log, null);
    }

    static void run(Path file, String source, String eventName, Consumer<String> log, RustBridge.Api api) throws Exception {
        Objects.requireNonNull(log, "log");
        if (source == null && file == null) {
            throw new IllegalArgumentException("A Rust file or source is required");
        }
        Path script = file == null ? null : file.toAbsolutePath().normalize();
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
            Path input = script;
            if (source != null) {
                input = directory.resolve("main.rs");
                Files.writeString(input, source, StandardCharsets.UTF_8);
            }
            Path executable = directory.resolve(System.getProperty("os.name").startsWith("Windows")
                    ? "script.exe" : "script");
            ProcessBuilder compiler = new ProcessBuilder("rustc", "--edition=2021", "--crate-name",
                    "jsmacros_script", input.toString(), "-o", executable.toString());
            if (api != null) {
                Path sdk = directory.resolve("jsmacros.rs");
                for (String fileName : new String[]{"jsmacros.rs", "java.rs", "callbacks.rs", "api.rs"}) {
                    try (var resource = RustRunner.class.getResourceAsStream("/" + fileName)) {
                        Files.copy(Objects.requireNonNull(resource, "Missing " + fileName), directory.resolve(fileName));
                    }
                }
                Path library = directory.resolve("libjsmacros.rlib");
                runner.compile(new ProcessBuilder("rustc", "--edition=2021", "--crate-type=rlib",
                        sdk.toString(), "-o", library.toString()));
                compiler.command().add("--extern");
                compiler.command().add("jsmacros=" + library);
            }
            runner.compile(compiler);
            Path errors = directory.resolve("stderr.txt");
            ProcessBuilder runtime = new ProcessBuilder(executable.toString()).redirectError(errors.toFile());
            if (script != null) {
                runtime.directory(script.getParent().toFile());
            }
            runtime.environment().put("JSMACROS_EVENT", eventName == null ? "" : eventName);
            int runtimeExit = runner.execute(runtime, log, api == null ? null : new RustBridge(runtime, api));
            if (runtimeExit != 0) {
                throw new IOException("Rust script failed (exit " + runtimeExit + "):\n"
                        + new String(Files.readAllBytes(errors), StandardCharsets.UTF_8));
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
