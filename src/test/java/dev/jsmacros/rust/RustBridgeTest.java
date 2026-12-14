// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import org.slf4j.LoggerFactory;
import xyz.wagyourtail.jsmacros.core.Core;
import xyz.wagyourtail.jsmacros.core.event.impl.EventCustom;
import xyz.wagyourtail.jsmacros.test.stubs.EventRegistryStub;
import xyz.wagyourtail.jsmacros.test.stubs.ProfileStub;
import xyz.wagyourtail.jsmacros.core.library.impl.FGlobalVars;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class RustBridgeTest {
    @Test
    void scriptTriggerUsesRegisteredLibraries(@TempDir Path config) throws Exception {
        var core = new Core<ProfileStub, EventRegistryStub>(EventRegistryStub::new, ProfileStub::new,
                config.toFile(), config.resolve("Macros").toFile(), LoggerFactory.getLogger("RustTest"));
        var extension = new RustExtension();
        var language = extension.getLanguage(core);
        var result = new CompletableFuture<Void>();
        language.trigger("rs", """
                use jsmacros::prelude::*;
                fn main() { GlobalVars::put_string("event", Event::name()); }
                """, null, new EventCustom(core, "RustTest"), () -> result.complete(null), result::completeExceptionally);
        result.get();
        var globals = (FGlobalVars) language.retrieveOnceLibs().get("GlobalVars");
        assertEquals("RustTest", globals.getString("event"));
    }

    @Test
    void rustReadsAndWritesJsMacrosGlobals() throws Exception {
        var globals = new FGlobalVars(null);
        globals.putInt("count", 41);
        var api = new RustApi(Map.of("GlobalVars", globals));
        var logs = new ArrayList<String>();
        var thread = Thread.currentThread();
        RustRunner.run(null, """
                use jsmacros::prelude::*;
                fn main() {
                    println!("{}", Event::name());
                    let count = GlobalVars::get_int("count").unwrap();
                    GlobalVars::put_int("count", count + 1);
                    GlobalVars::put_string("message", "hello\\t🌱\\nworld");
                    assert_eq!(GlobalVars::get_string("message").unwrap(), "hello\\t🌱\\nworld");
                    GlobalVars::put_string("empty", "");
                    assert_eq!(GlobalVars::get_string("empty").as_deref(), Some(""));
                    GlobalVars::remove("empty");
                    assert_eq!(GlobalVars::get_string("empty"), None);
                    GlobalVars::put_boolean("running", false);
                    assert_eq!(GlobalVars::toggle_boolean("running"), Some(true));
                    assert_eq!(GlobalVars::toggle_boolean("count"), None);
                    assert_eq!(GlobalVars::get_boolean("running"), Some(true));
                }
                """, "Key", logs::add, (method, args) -> {
            assertSame(thread, Thread.currentThread());
            return api.call(method, args);
        });
        assertEquals(List.of("Key"), logs);
        assertEquals(42, globals.getInt("count"));
        assertEquals("hello\t🌱\nworld", globals.getString("message"));
        assertTrue(globals.getBoolean("running"));
    }

    @Test
    void playerHandlesAndClientCallsRoundTrip() throws Exception {
        var calls = new ArrayList<String>();
        RustRunner.run(null, """
                use jsmacros::prelude::*;
                fn main() {
                    assert!(World::is_world_loaded());
                    assert_eq!(World::get_dimension().unwrap(), "minecraft:overworld");
                    assert_eq!(World::get_time(), 5000000000);
                    let player = Player::get_player().unwrap();
                    let pos = player.pos();
                    Chat::log(format!("{} at {},{},{}", player.name(), pos.x, pos.y, pos.z));
                    KeyBind::key_bind("key.jump", true);
                    Client::wait_tick(2);
                    KeyBind::key_bind("key.jump", false);
                    assert!(Player::get_player().is_none());
                }
                """, "Key", line -> fail(line), (method, args) -> {
            calls.add(method + ":" + String.join(",", args));
            return switch (method) {
                case "World.isWorldLoaded" -> "true";
                case "World.getDimension" -> "minecraft:overworld";
                case "World.getTime" -> "5000000000";
                case "Player.getPlayer" -> calls.size() == 4 ? "p" : null;
                case "Player.getPos" -> "-1.5 64 3";
                case "Player.getName" -> "Test";
                default -> null;
            };
        });
        assertEquals(List.of("Player.getPos:p", "Player.getName:p", "Chat.log:Test at -1.5,64,3",
                "KeyBind.keyBind:key.jump,true", "Client.waitTick:2", "KeyBind.keyBind:key.jump,false",
                "Player.getPlayer:"), calls.subList(4, calls.size()));
    }

    @Test
    void cancellationStopsScriptThatDoesNotReadItsReply() throws Exception {
        var request = new CompletableFuture<ProcessHandle>();
        var stopped = new CompletableFuture<Throwable>();
        var runner = Thread.startVirtualThread(() -> {
            try {
                RustRunner.run(null, """
                        fn main() {
                            println!("{}test.{}", std::env::var("JSMACROS_RPC").unwrap(), std::process::id());
                            std::thread::sleep(std::time::Duration::from_secs(20));
                        }
                        """, "", line -> fail(line), (method, args) -> {
                    request.complete(ProcessHandle.of(Long.parseLong(method.substring(5))).orElseThrow());
                    return "x".repeat(1024 * 1024);
                });
                stopped.complete(null);
            } catch (Throwable t) {
                stopped.complete(t);
                request.completeExceptionally(t);
            }
        });
        var child = request.get();
        try {
            Thread.sleep(200);
            runner.interrupt();
            assertInstanceOf(InterruptedException.class, stopped.get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(child.isAlive());
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    @Test
    void reportsJavaExceptionsWithMethodName() {
        IOException failure = assertThrows(IOException.class, () -> RustRunner.run(null,
                "fn main() { jsmacros::Client::wait_tick(1); }", "Tick", line -> fail(line), (method, args) -> {
                    throw new IllegalThreadStateException("joined thread");
                }));
        assertTrue(failure.getMessage().contains("Client.waitTick"), failure::getMessage);
        assertTrue(failure.getMessage().contains("joined thread"), failure::getMessage);
    }
}
