// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class RustRunnerTest {
    @TempDir
    Path directory;

    @Test
    void compilesFileDirectlyWithRust2021AndStreamsLines() throws Exception {
        Path script = directory.resolve("a script-with-spaces.rs");
        Files.writeString(directory.resolve("message.txt"), "from sibling");
        Files.writeString(script, """
                async fn edition_2021() {}
                fn main() {
                    let _ = edition_2021();
                    println!("{}", include_str!("message.txt"));
                    println!("second line");
                    print!("last line");
                }
                """);
        List<String> lines = new ArrayList<>();

        RustRunner.run(script, null, "Tick", lines::add);

        assertEquals(List.of("from sibling", "second line", "last line"), lines);
        assertEquals(List.of("a script-with-spaces.rs", "message.txt"),
                listNames(directory));
    }

    @Test
    void sourceOverridesFileAndUsesItsParentAsWorkingDirectory() throws Exception {
        Path script = directory.resolve("original.rs");
        Files.writeString(script, "not valid Rust");
        Files.writeString(directory.resolve("message.txt"), "working directory");
        List<String> lines = new ArrayList<>();

        RustRunner.run(script, """
                fn main() {
                    println!("{}", std::fs::read_to_string("message.txt").unwrap());
                    println!("{}", std::env::var("JSMACROS_EVENT").unwrap());
                }
                """, "Joined server", lines::add);

        assertEquals(List.of("working directory", "Joined server"), lines);
        assertEquals("not valid Rust", Files.readString(script));
    }

    @Test
    void inlineSourceRunsAndTemporaryOutputIsRemoved() throws Exception {
        List<String> lines = new ArrayList<>();

        RustRunner.run(null, """
                fn main() {
                    println!("{}", std::env::current_exe().unwrap().display());
                    println!("event={}", std::env::var("JSMACROS_EVENT").unwrap());
                }
                """, null, lines::add);

        assertEquals("event=", lines.get(1));
        assertFalse(Files.exists(Path.of(lines.getFirst()).getParent()));
    }

    @Test
    void compilationErrorsIncludeCompilerDiagnostics() {
        List<String> lines = new ArrayList<>();

        IOException error = assertThrows(IOException.class,
                () -> RustRunner.run(null, "fn main() { missing_function(); }", "Tick", lines::add));

        assertTrue(error.getMessage().contains("compilation failed"));
        assertTrue(error.getMessage().contains("missing_function"));
        assertTrue(lines.isEmpty());
    }

    @Test
    void runtimeErrorsIncludeExitStatusAndStderrAndCleanUp() {
        List<String> lines = new ArrayList<>();

        IOException error = assertThrows(IOException.class, () -> RustRunner.run(null, """
                fn main() {
                    println!("{}", std::env::current_exe().unwrap().display());
                    eprintln!("runtime diagnostic");
                    std::io::Write::write_all(&mut std::io::stderr(), &[255]).unwrap();
                    std::process::exit(17);
                }
                """, "Tick", lines::add));

        assertTrue(error.getMessage().contains("exit 17"));
        assertTrue(error.getMessage().contains("runtime diagnostic"));
        assertEquals(1, lines.size());
        assertFalse(Files.exists(Path.of(lines.getFirst()).getParent()));
    }

    @Test
    void consumerFailureTerminatesRunningScript() {
        IllegalStateException expected = new IllegalStateException("logging failed");
        AtomicReference<Path> executable = new AtomicReference<>();

        IllegalStateException actual = assertThrows(IllegalStateException.class, () -> RustRunner.run(null, """
                fn main() {
                    println!("{}", std::env::current_exe().unwrap().display());
                    loop { std::thread::sleep(std::time::Duration::from_secs(1)); }
                }
                """, "Tick", line -> {
            executable.set(Path.of(line));
            throw expected;
        }));

        assertSame(expected, actual);
        assertFalse(Files.exists(executable.get().getParent()));
    }

    @Test
    void interruptionTerminatesProcessBlockedOnIncompleteStdoutLine() throws Exception {
        Path ready = directory.resolve("ready.txt");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread runner = Thread.ofPlatform().daemon().start(() -> {
            try {
                RustRunner.run(directory.resolve("script.rs"), """
                        use std::io::Write;
                        fn main() {
                            if std::env::args().len() > 1 {
                                loop { std::thread::sleep(std::time::Duration::from_secs(1)); }
                            }
                            let child = std::process::Command::new(std::env::current_exe().unwrap())
                                .arg("child").spawn().unwrap();
                            print!("no newline");
                            std::io::stdout().flush().unwrap();
                            std::fs::write("ready.tmp", format!("{}\\n{}\\n{}",
                                std::process::id(), std::env::current_exe().unwrap().display(), child.id())).unwrap();
                            std::fs::rename("ready.tmp", "ready.txt").unwrap();
                            loop { std::thread::sleep(std::time::Duration::from_secs(1)); }
                        }
                        """, "Tick", line -> {});
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        ProcessHandle child = null;
        ProcessHandle descendant = null;
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (!Files.exists(ready) && runner.isAlive() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(Files.exists(ready), () -> "Rust script did not start: " + failure.get());
            List<String> details = Files.readAllLines(ready);
            child = ProcessHandle.of(Long.parseLong(details.getFirst())).orElseThrow();
            descendant = ProcessHandle.of(Long.parseLong(details.get(2))).orElseThrow();
            Path executable = Path.of(details.get(1));

            runner.interrupt();
            runner.join(Duration.ofSeconds(5));

            assertFalse(runner.isAlive(), "Runner must not remain blocked reading stdout");
            assertInstanceOf(InterruptedException.class, failure.get());
            assertFalse(child.isAlive(), "Interrupted script must be terminated");
            descendant.onExit().get(5, TimeUnit.SECONDS);
            assertFalse(descendant.isAlive(), "Interrupted script's descendant must be terminated");
            assertFalse(Files.exists(executable.getParent()));
        } finally {
            runner.interrupt();
            if (descendant != null && descendant.isAlive()) {
                descendant.destroyForcibly();
            }
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
            }
            runner.join(Duration.ofSeconds(5));
        }
    }

    @Test
    void cancellationDoesNotDeliverBufferedLinesAfterCallbackReturns() throws Exception {
        CountDownLatch firstLine = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        List<String> lines = new CopyOnWriteArrayList<>();
        AtomicReference<Thread> outputThread = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread runner = Thread.ofPlatform().daemon().start(() -> {
            try {
                RustRunner.run(null, """
                        fn main() {
                            println!("{}", std::env::current_exe().unwrap().display());
                            println!("buffered line");
                            println!("another buffered line");
                            loop { std::thread::sleep(std::time::Duration::from_secs(1)); }
                        }
                        """, "Tick", line -> {
                    lines.add(line);
                    if (lines.size() == 1) {
                        outputThread.set(Thread.currentThread());
                        firstLine.countDown();
                        boolean released = false;
                        while (!released) {
                            try {
                                released = releaseCallback.await(20, TimeUnit.SECONDS);
                            } catch (InterruptedException ignored) {
                            }
                        }
                    }
                });
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        try {
            assertTrue(firstLine.await(20, TimeUnit.SECONDS), "Rust script did not produce output");
            runner.interrupt();
            runner.join(Duration.ofSeconds(5));

            assertFalse(runner.isAlive());
            assertInstanceOf(InterruptedException.class, failure.get());
            assertFalse(Files.exists(Path.of(lines.getFirst()).getParent()));
            releaseCallback.countDown();
            outputThread.get().join(Duration.ofSeconds(5));

            assertFalse(outputThread.get().isAlive());
            assertEquals(1, lines.size(), "Cancelled reader must not deliver buffered lines");
        } finally {
            releaseCallback.countDown();
            runner.interrupt();
            runner.join(Duration.ofSeconds(5));
        }
    }

    @Test
    void normalJvmShutdownTerminatesDaemonRunnerAndRemovesTemporaryDirectory() throws Exception {
        Path ready = directory.resolve("ready.txt");
        String classPath = String.join(System.getProperty("path.separator"),
                Path.of(RustRunnerTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(),
                Path.of(RustRunner.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        Path output = directory.resolve("jvm-output.txt");
        Process jvm = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classPath, ShutdownMain.class.getName(), ready.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        ProcessHandle child = null;
        try {
            assertTrue(jvm.waitFor(20, TimeUnit.SECONDS), "Forked JVM did not exit");
            assertEquals(0, jvm.exitValue(), () -> {
                try {
                    return Files.readString(output);
                } catch (IOException e) {
                    return e.toString();
                }
            });
            List<String> details = Files.readAllLines(ready);
            child = ProcessHandle.of(Long.parseLong(details.getFirst())).orElse(null);
            Path executable = Path.of(details.get(1));

            assertTrue(child == null || !child.isAlive(), "JVM shutdown must terminate the Rust process");
            assertFalse(Files.exists(executable.getParent()), "JVM shutdown must remove temporary files");
        } finally {
            jvm.destroyForcibly();
            jvm.waitFor(5, TimeUnit.SECONDS);
            if (child == null && Files.exists(ready)) {
                child = ProcessHandle.of(Long.parseLong(Files.readAllLines(ready).getFirst())).orElse(null);
            }
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }

    public static final class ShutdownMain {
        public static void main(String[] args) throws Exception {
            Path ready = Path.of(args[0]);
            Thread runner = Thread.ofPlatform().daemon().start(() -> {
                try {
                    RustRunner.run(ready.resolveSibling("script.rs"), """
                            fn main() {
                                std::fs::write("ready.tmp", format!("{}\\n{}",
                                    std::process::id(), std::env::current_exe().unwrap().display())).unwrap();
                                std::fs::rename("ready.tmp", "ready.txt").unwrap();
                                loop { std::thread::sleep(std::time::Duration::from_secs(1)); }
                            }
                            """, "Tick", line -> {});
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            while (!Files.exists(ready)) {
                if (!runner.isAlive()) {
                    throw new IllegalStateException("Rust runner exited before starting its script");
                }
                Thread.sleep(20);
            }
        }
    }

    private static List<String> listNames(Path directory) throws IOException {
        try (var paths = Files.list(directory)) {
            return paths.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }
}
