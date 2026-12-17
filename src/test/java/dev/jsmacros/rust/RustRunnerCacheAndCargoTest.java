// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import xyz.wagyourtail.jsmacros.core.Core;
import xyz.wagyourtail.jsmacros.core.event.impl.EventCustom;
import xyz.wagyourtail.jsmacros.core.library.impl.FGlobalVars;
import xyz.wagyourtail.jsmacros.test.stubs.EventRegistryStub;
import xyz.wagyourtail.jsmacros.test.stubs.ProfileStub;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class RustRunnerCacheAndCargoTest {
    @Test
    void cachesStandaloneBinaryAndInvalidatesOnIncludedDependencyChange(@TempDir Path temp) throws Exception {
        Path rustRoot = temp.resolve("rust-root");
        Path macroFolder = temp.resolve("Macros");
        Files.createDirectories(macroFolder);
        Path msg = macroFolder.resolve("message.txt");
        Files.writeString(msg, "v1");
        Path script = macroFolder.resolve("cached.rs");
        Files.writeString(script, """
                fn main() {
                    println!("{}", include_str!("message.txt"));
                }
                """);

        List<String> first = new ArrayList<>();
        RustRunner.run(script, null, "Tick", first::add, null, rustRoot, macroFolder);
        assertEquals(List.of("v1"), first);
        assertEquals(List.of("cached.rs", "message.txt"), listNames(macroFolder));

        Path cachedExe = findSingleCachedExe(rustRoot.resolve("cache/bins"));
        var firstMtime = Files.getLastModifiedTime(cachedExe);

        List<String> second = new ArrayList<>();
        RustRunner.run(script, null, "Tick", second::add, null, rustRoot, macroFolder);
        assertEquals(List.of("v1"), second);
        assertEquals(firstMtime, Files.getLastModifiedTime(cachedExe));

        Files.writeString(msg, "v2");
        List<String> third = new ArrayList<>();
        RustRunner.run(script, null, "Tick", third::add, null, rustRoot, macroFolder);
        assertEquals(List.of("v2"), third);
    }

    @Test
    void syncRustProjectIndexesStandaloneScriptsOnly(@TempDir Path temp) throws Exception {
        Path rustRoot = temp.resolve("rust-root");
        Path macroFolder = temp.resolve("Macros");
        Files.createDirectories(macroFolder.resolve("nested"));
        Files.createDirectories(macroFolder.resolve(".hidden"));
        Files.createDirectories(macroFolder.resolve("target"));
        Files.createDirectories(macroFolder.resolve("cargo_sub/src"));

        Files.writeString(macroFolder.resolve("top.rs"), "fn main() {}\n");
        Files.writeString(macroFolder.resolve("nested/sub.rs"), "fn main() {}\n");
        Files.writeString(macroFolder.resolve(".hidden/ignored.rs"), "fn main() {}\n");
        Files.writeString(macroFolder.resolve("target/ignored.rs"), "fn main() {}\n");
        Files.writeString(macroFolder.resolve("cargo_sub/Cargo.toml"), "[package]\nname = \"x\"\nversion = \"0.1.0\"\n");
        Files.writeString(macroFolder.resolve("cargo_sub/src/main.rs"), "fn main() {}\n");

        Path sdkDir = RustWorkspace.syncSdk(rustRoot);
        RustWorkspace.syncRustProject(sdkDir, macroFolder);

        Path projectJson = macroFolder.resolve("rust-project.json");
        assertTrue(Files.isRegularFile(projectJson));
        String json = Files.readString(projectJson);
        assertTrue(json.contains("\"display_name\": \"jsmacros\""));
        assertTrue(json.contains(sdkDir.resolve("src/lib.rs").toString().replace("\\", "\\\\")));
        assertTrue(json.contains("\"display_name\": \"top\""));
        assertTrue(json.contains("\"display_name\": \"nested/sub\""));
        assertFalse(json.contains(".hidden"));
        assertFalse(json.contains("target/ignored"));
        assertFalse(json.contains("cargo_sub"));
    }

    @Test
    void buildsAndRunsOfflineCargoMacroProject(@TempDir Path config) throws Exception {
        var core = new Core<ProfileStub, EventRegistryStub>(EventRegistryStub::new, ProfileStub::new,
                config.toFile(), config.resolve("Macros").toFile(), LoggerFactory.getLogger("RustCargoTest"));
        Path rustRoot = config.resolve("rust");
        Path sdkDir = RustWorkspace.syncSdk(rustRoot);

        Path crateDir = config.resolve("Macros/my_macro");
        Files.createDirectories(crateDir.resolve("src/bin"));
        Files.writeString(crateDir.resolve("Cargo.toml"), """
                [package]
                name = "my_macro"
                version = "0.1.0"
                edition = "2021"

                [dependencies]
                jsmacros = { path = "%s" }
                """.formatted(sdkDir.toString().replace("\\", "\\\\")));
        Path mainRs = crateDir.resolve("src/main.rs");
        Files.writeString(mainRs, """
                use jsmacros::prelude::*;
                fn main() {
                    GlobalVars::put_string("cargo_main", "works");
                }
                """);
        Path binRs = crateDir.resolve("src/bin/extra.rs");
        Files.writeString(binRs, """
                use jsmacros::prelude::*;
                fn main() {
                    GlobalVars::put_string("cargo_bin", "extra_works");
                }
                """);

        var language = new RustExtension().getLanguage(core);
        var globals = (FGlobalVars) language.retrieveOnceLibs().get("GlobalVars");

        var doneMain = new CompletableFuture<Void>();
        language.trigger("rs", null, mainRs.toFile(), new EventCustom(core, "CargoMain"),
                () -> doneMain.complete(null), doneMain::completeExceptionally);
        doneMain.get(60, TimeUnit.SECONDS);
        assertEquals("works", globals.getString("cargo_main"));

        var doneBin = new CompletableFuture<Void>();
        language.trigger("rs", null, binRs.toFile(), new EventCustom(core, "CargoBin"),
                () -> doneBin.complete(null), doneBin::completeExceptionally);
        doneBin.get(60, TimeUnit.SECONDS);
        assertEquals("extra_works", globals.getString("cargo_bin"));
    }

    private static Path findSingleCachedExe(Path binsRoot) throws Exception {
        String expectedName = System.getProperty("os.name").startsWith("Windows") ? "script.exe" : "script";
        try (var walk = Files.walk(binsRoot)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equals(expectedName))
                    .findFirst()
                    .orElseThrow();
        }
    }

    private static List<String> listNames(Path dir) throws Exception {
        try (var list = Files.list(dir)) {
            return list.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }
}
