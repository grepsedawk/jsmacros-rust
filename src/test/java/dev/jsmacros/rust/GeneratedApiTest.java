// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import xyz.wagyourtail.jsmacros.core.Core;
import xyz.wagyourtail.jsmacros.core.event.impl.EventCustom;
import xyz.wagyourtail.jsmacros.core.language.EventContainer;
import xyz.wagyourtail.jsmacros.core.library.impl.FGlobalVars;
import xyz.wagyourtail.jsmacros.core.service.EventService;
import xyz.wagyourtail.jsmacros.test.stubs.EventRegistryStub;
import xyz.wagyourtail.jsmacros.test.stubs.ProfileStub;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class GeneratedApiTest {
    private Core<ProfileStub, EventRegistryStub> core;
    private FGlobalVars globals;

    @BeforeEach
    void setup(@TempDir Path config) {
        core = new Core<>(EventRegistryStub::new, ProfileStub::new, config.toFile(),
                config.resolve("Macros").toFile(), LoggerFactory.getLogger("RustGeneratedTest"));
    }

    private EventContainer<?> runScript(String body, Path file, EventCustom customEvent, CompletableFuture<Void> done) {
        var language = new RustExtension().getLanguage(core);
        globals = (FGlobalVars) language.retrieveOnceLibs().get("GlobalVars");
        customEvent.registerEvent();
        return language.trigger("rs", "use jsmacros::prelude::*;\nfn main() {\n" + body + "\n}",
                file == null ? null : file.toFile(), customEvent,
                () -> done.complete(null), done::completeExceptionally);
    }

    @Test
    void typedLibrariesOptionsCollectionsDerefAndMacrosWorkEndToEnd(@TempDir Path dir) throws Exception {
        Path tmpFile = dir.resolve("data.bin");
        var language = new RustExtension().getLanguage(core);
        ((FGlobalVars) language.retrieveOnceLibs().get("GlobalVars")).putString("targetPath", tmpFile.toString());
        var event = new EventCustom(core, "TypedTest");
        event.putInt("seed", 10);

        var done = new CompletableFuture<Void>();
        var container = runScript("""
                assert!(Time::time() > 0);
                assert_eq!(GlobalVars::get_string("missing"), None);
                GlobalVars::put_int("from_rust", 7);
                assert_eq!(GlobalVars::get_int("from_rust"), Some(7));

                let ev = events::Custom::current();
                assert_eq!(ev.event_name(), "TypedTest");
                assert_eq!(ev.get_int("seed"), Some(10));

                let pos = jsmacros::types::Pos3D::new_with_x_y_z(1.5, 64.0, -2.0);
                let moved = pos.add_with_x_y_z(2.5, 1.0, 2.0);
                assert_eq!(moved.get_x(), 4.0);
                assert_eq!(moved.get_y(), 65.0);
                assert_eq!(moved.get_z(), 0.0);

                let target = GlobalVars::get_string("targetPath").unwrap();
                let handler = FS::open(&target);
                handler.write(vec![1u8, 2, 3, 255]);
                assert_eq!(handler.read_bytes(), vec![1u8, 2, 3, 255]);
                handler.write_with_s("hello\\nworld");
                assert_eq!(handler.read(), "hello\\nworld");

                let raw = GlobalVars::get_raw();
                assert_eq!(raw.get("from_rust").and_then(|v| v.as_i64()), Some(7));

                let jl = jlist!("alpha", "beta");
                assert_eq!(java!(jl[1]).as_str(), Some("beta"));
                let jm = jmap!("one" => 11, "two" => 22);
                assert_eq!(java!(jm["two"]).as_i64(), Some(22));
                java!(ev.putString("via_macro", "yes"));
                assert!(try_java!("missing.Type"::nope()).is_err());

                let tuple_ret = ev.as_value().call("putInt", ("tuple_key", 99));
                assert_eq!(tuple_ret.as_i64(), Some(99));
                GlobalVars::put_int("tuple_read", ev.get_int("tuple_key").unwrap());
                GlobalVars::put_string("macro_read", ev.get_string("via_macro").unwrap());
                """, dir.resolve("inline.rs"), event, done);

        try {
            done.get(30, TimeUnit.SECONDS);
        } finally {
            container.getCtx().closeContext();
        }

        assertEquals(7, globals.getInt("from_rust"));
        assertEquals(99, globals.getInt("tuple_read"));
        assertEquals("yes", globals.getString("macro_read"));
        assertEquals("hello\nworld", Files.readString(tmpFile));
    }

    @Test
    void typedEventsFiltersWaitForSlotSharedAndVarargsWork() throws Exception {
        var event = new EventCustom(core, "Custom");
        var done = new CompletableFuture<Void>();
        var container = runScript("""
                let seen = Shared::new(Vec::<i32>::new());
                let last = Slot::new();

                let filter = JsMacros::create_modulus_event_filterer(2);
                let seen_cb = seen.clone();
                let last_cb = last.clone();
                let filtered = JsMacros::on_filtered::<events::Custom>(&filter, false, move |ev, _| {
                    let n = ev.get_int("n").unwrap();
                    seen_cb.update(|list| {
                        list.push(n);
                        list.sort();
                    });
                    last_cb.set(n);
                });

                for i in 1..=4 {
                    let ev = JsMacros::create_custom_event("Custom");
                    ev.put_int("n", i);
                    ev.trigger();
                }

                while seen.update(|list| list.len()) < 2 {
                    std::thread::sleep(std::time::Duration::from_millis(5));
                }
                assert!(last.is_some());
                filtered.off();

                let (waited, _) = JsMacros::wait_for_matching::<events::Custom>(
                    |ev| ev.get_int("n") == Some(42),
                    || {
                        let ev = JsMacros::create_custom_event("Custom");
                        ev.put_int("n", 7);
                        ev.trigger_async(|| {
                            let ok = JsMacros::create_custom_event("Custom");
                            ok.put_int("n", 42);
                            ok.trigger();
                        });
                    },
                );
                assert_eq!(waited.get_int("n"), Some(42));
                GlobalVars::put_string("seen", format!("{:?}", seen.get()));
                """, null, event, done);

        try {
            done.get(30, TimeUnit.SECONDS);
        } finally {
            container.getCtx().closeContext();
        }
        assertEquals("[2, 4]", globals.getString("seen"));
    }

    @Test
    void serviceUnregisterOnStopAcceptsEmptyAndSingleVarargs() throws Exception {
        var done = new CompletableFuture<Void>();
        var language = new RustExtension().getLanguage(core);
        globals = (FGlobalVars) language.retrieveOnceLibs().get("GlobalVars");
        var serviceEvent = new EventService(core, "VarargTest");
        var container = language.trigger("rs", """
                use jsmacros::prelude::*;
                fn main() {
                    let svc = events::Service::current();
                    assert_eq!(svc.service_name(), "VarargTest");
                    svc.unregister_on_stop(false, ());
                    GlobalVars::put_boolean("ok", true);
                }
                """, null, serviceEvent, () -> done.complete(null), done::completeExceptionally);

        done.get(30, TimeUnit.SECONDS);
        assertTrue(globals.getBoolean("ok"));
        container.getCtx().closeContext();
    }
}
