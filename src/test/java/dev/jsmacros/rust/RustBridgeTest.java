// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

@Timeout(30)
class RustBridgeTest {
    public static final class PosStub {
        private final double x, y, z;

        PosStub(double x, double y, double z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public double getX() { return x; }
        public double getY() { return y; }
        public double getZ() { return z; }
    }

    public static final class NameStub {
        private final String text;

        NameStub(String text) {
            this.text = text;
        }

        public String getString() { return text; }
        @Override
        public String toString() { return text; }
    }

    public static final class EntityStub {
        public PosStub getPos() { return new PosStub(-1.5, 64.0, 3.0); }
        public NameStub getName() { return new NameStub("Test"); }
    }

    public static final class WorldStub {
        public boolean isWorldLoaded() { return true; }
        public String getDimension() { return "minecraft:overworld"; }
        public long getTime() { return 5_000_000_000L; }
    }

    public static final class PlayerStub {
        private int queries;

        public EntityStub getPlayer() {
            return queries++ == 0 ? new EntityStub() : null;
        }
    }

    public static final class ChatStub {
        final List<String> logged = new ArrayList<>();

        public void log(Object message) {
            logged.add(String.valueOf(message));
        }
    }

    public static final class KeyBindStub {
        final List<String> events = new ArrayList<>();

        public void keyBind(String key, boolean down) {
            events.add(key + ":" + down);
        }
    }

    public static final class ClientStub {
        int ticks;

        public void waitTick() {
            ticks++;
        }

        public void waitTick(int count) {
            ticks += count;
        }
    }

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
        var java = new JavaAccess(Map.of("GlobalVars", globals));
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
            return java.call(method, args);
        });
        assertEquals(List.of("Key"), logs);
        assertEquals(42, globals.getInt("count"));
        assertEquals("hello\t🌱\nworld", globals.getString("message"));
        assertTrue(globals.getBoolean("running"));
    }

    @Test
    void playerHandlesAndClientCallsRoundTrip() throws Exception {
        var chat = new ChatStub();
        var keyBind = new KeyBindStub();
        var client = new ClientStub();
        var roots = new LinkedHashMap<String, Object>();
        roots.put("World", new WorldStub());
        roots.put("Player", new PlayerStub());
        roots.put("Chat", chat);
        roots.put("KeyBind", keyBind);
        roots.put("Client", client);
        var java = new JavaAccess(roots);
        var calls = new ArrayList<String>();

        RustRunner.run(null, """
                use jsmacros::prelude::*;
                fn main() {
                    assert!(World::is_world_loaded());
                    assert_eq!(World::get_dimension().unwrap(), "minecraft:overworld");
                    assert_eq!(World::get_time(), 5000000000);
                    let player = java!(root("Player").getPlayer());
                    let pos = java!(player.getPos());
                    let name = java!(player.getName().getString());
                    Chat::log(format!(
                        "{} at {},{},{}",
                        name.as_str().unwrap(),
                        java!(pos.getX()).as_f64().unwrap(),
                        java!(pos.getY()).as_f64().unwrap(),
                        java!(pos.getZ()).as_f64().unwrap(),
                    ));
                    KeyBind::key_bind("key.jump", true);
                    Client::wait_tick_with_i(2);
                    KeyBind::key_bind("key.jump", false);
                    assert!(java!(root("Player").getPlayer()).is_null());
                }
                """, "Key", line -> fail(line), (method, args) -> {
            if ("Java.call".equals(method) && args.length >= 2) {
                calls.add(args[1]);
            }
            return java.call(method, args);
        });

        assertEquals(List.of("Test at -1.5,64,3"), chat.logged);
        assertEquals(List.of("key.jump:true", "key.jump:false"), keyBind.events);
        assertEquals(2, client.ticks);
        assertTrue(calls.containsAll(List.of(
                "isWorldLoaded", "getDimension", "getTime", "getPlayer", "getPos", "getX", "getName", "log", "keyBind", "waitTick")));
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
            assertInstanceOf(InterruptedException.class, stopped.get(5, TimeUnit.SECONDS));
            assertFalse(child.isAlive());
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    @Test
    void reportsJavaExceptionsWithMethodName() {
        IOException failure = assertThrows(IOException.class, () -> RustRunner.run(null,
                "fn main() { jsmacros::Client::wait_tick(); }", "Tick", line -> fail(line), (method, args) -> {
                    if ("Java.call".equals(method)) {
                        throw new IllegalThreadStateException("joined thread");
                    }
                    return "h1";
                }));
        assertTrue(failure.getMessage().contains("wait_tick"), failure::getMessage);
        assertTrue(failure.getMessage().contains("joined thread"), failure::getMessage);
    }
}
