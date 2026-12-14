// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import xyz.wagyourtail.jsmacros.core.Core;
import xyz.wagyourtail.jsmacros.core.event.BaseEvent;
import xyz.wagyourtail.jsmacros.core.event.Event;
import xyz.wagyourtail.jsmacros.core.event.impl.EventCustom;
import xyz.wagyourtail.jsmacros.core.language.EventContainer;
import xyz.wagyourtail.jsmacros.core.library.impl.FGlobalVars;
import xyz.wagyourtail.jsmacros.test.stubs.EventRegistryStub;
import xyz.wagyourtail.jsmacros.test.stubs.ProfileStub;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
public class RustCallbacksTest {
    private Core<ProfileStub, EventRegistryStub> core;
    private FGlobalVars globals;
    private final CompletableFuture<Void> done = new CompletableFuture<>();

    @BeforeEach
    void setup(@TempDir Path config) {
        core = new Core<>(EventRegistryStub::new, ProfileStub::new, config.toFile(),
                config.resolve("Macros").toFile(), LoggerFactory.getLogger("RustTest"));
        core.eventRegistry.addEvent(Probe.class);
    }

    @Event(value = "Probe", cancellable = true)
    public static class Probe extends BaseEvent {
        public int count;

        public Probe(Core<?, ?> core) {
            super(core);
        }
    }

    private EventContainer<?> start(String body) {
        var language = new RustExtension().getLanguage(core);
        globals = (FGlobalVars) language.retrieveOnceLibs().get("GlobalVars");
        var event = new EventCustom(core, "FromRust");
        event.registerEvent();
        return language.trigger("rs", "use jsmacros::prelude::*; fn main() {\n" + body + "\n}", null, event,
                () -> done.complete(null), done::completeExceptionally);
    }

    @Test
    void onceReceivesLiveEventAndMakesNestedCalls() throws Exception {
        start("""
                let event = Java::root("event");
                assert!(Java::roots().contains(&"Time".to_string()));
                assert!(jsmacros::api::Time::time().as_i64().unwrap() > 0);
                assert!(Java::root("file").is_null());
                JsMacros::once("FromRust", |event, ctx| {
                    assert_eq!(event.get("eventName").as_str(), Some("FromRust"));
                    assert!(!ctx.call("getCtx", &[]).is_null());
                    let value = event.call("getInt", &["answer".into()]);
                    assert!(Java::root("JsMacros").try_call("assertEvent", &[event, "Wrong".into()]).is_err());
                    jsmacros::api::GlobalVars::put_int("answer", value);
                });
                event.call("putInt", &["answer".into(), 42.into()]);
                event.call("trigger", &[]);
                JsMacros::run();
                """);
        done.get();
        assertEquals(42, globals.getInt("answer"));
        assertTrue(core.eventRegistry.getListeners("FromRust").isEmpty());
    }

    @Test
    void callbacksCanReturnObjectsAndCallBackAgain() throws Exception {
        start("""
                let (inner, a) = JsMacros::wrap(|args| {
                    std::thread::spawn(|| GlobalVars::put_string("nested", "yes")).join().unwrap();
                    args[0].clone()
                });
                let (outer, b) = JsMacros::wrap(move |args| inner.call("apply", &args));
                let original = Java::root("event");
                let returned = outer.call("apply", &[original]);
                returned.call("putString", &["k".into(), "v".into()]);
                assert_eq!(Java::root("event").call("getString", &["k".into()]).as_str(), Some("v"));
                a.off();
                b.off();
                JsMacros::run();
                """);
        done.get();
        assertEquals("yes", globals.getString("nested"));
    }

    @Test
    void joinedCallbackMutatesAndCancelsBeforeTriggerReturns() throws Exception {
        var script = start("""
                JsMacros::once_joined("Probe", |event, _| {
                    event.set("count", 17);
                    event.call("cancel", &[]);
                });
                GlobalVars::put_boolean("ready", true);
                JsMacros::run();
                """);
        try {
            awaitReady();
            var event = new Probe(core);
            event.trigger();
            assertTrue(event.isCanceled());
            assertEquals(17, event.count);
            done.get();
        } finally {
            script.getCtx().closeContext();
        }
    }

    @Test
    void offAndStopRemoveListeners() throws Exception {
        var script = start("""
                let unused = JsMacros::on("FromRust", |_, _| panic!("removed"));
                unused.off();
                JsMacros::on("Probe", |_, _| {});
                GlobalVars::put_boolean("ready", true);
                JsMacros::run();
                """);
        try {
            awaitReady();
            assertTrue(core.eventRegistry.getListeners("FromRust").isEmpty());
            assertEquals(1, core.eventRegistry.getListeners("Probe").size());
        } finally {
            script.getCtx().closeContext();
        }
        var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> done.get(5, TimeUnit.SECONDS));
        assertInstanceOf(InterruptedException.class, failure.getCause());
        assertTrue(core.eventRegistry.getListeners("Probe").isEmpty());
    }

    @Test
    void concurrentSnapshotsOnlyRunOnce() throws Exception {
        var script = start("""
                JsMacros::once("Probe", |_, _| {
                    jsmacros::api::GlobalVars::increment_and_get_int("hits");
                    while GlobalVars::get_boolean("release") != Some(true) {
                        std::thread::sleep(std::time::Duration::from_millis(5));
                    }
                });
                GlobalVars::put_int("hits", 0);
                GlobalVars::put_boolean("ready", true);
                JsMacros::run();
                """);
        try {
            awaitReady();
            var listener = core.eventRegistry.getListeners("Probe").iterator().next();
            var first = listener.trigger(new Probe(core));
            while (globals.getInt("hits") == 0) Thread.sleep(5);
            var duplicate = listener.trigger(new Probe(core));
            duplicate.awaitLock(() -> {});
            globals.putBoolean("release", true);
            first.awaitLock(() -> {});
            done.get();
            assertEquals(1, globals.getInt("hits"));
        } finally {
            script.getCtx().closeContext();
        }
    }

    @Test
    void processExitInterruptsPendingWait() throws Exception {
        var script = start("""
                JsMacros::once("Probe", |_, _| std::process::exit(17));
                jsmacros::api::JsMacros::wait_for_event("FromRust");
                """);
        try {
            while (core.eventRegistry.getListeners("FromRust").isEmpty()) {
                if (done.isDone()) done.get();
                Thread.sleep(5);
            }
            new Probe(core).trigger();
            var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> done.get(5, TimeUnit.SECONDS));
            assertTrue(failure.getCause().toString().contains("exit 17"), failure.getCause()::toString);
            assertTrue(core.eventRegistry.getListeners("FromRust").isEmpty());
        } finally {
            script.getCtx().closeContext();
        }
    }

    private void awaitReady() throws Exception {
        while (!Boolean.TRUE.equals(globals.getBoolean("ready"))) {
            if (done.isDone()) {
                done.get();
                fail("Rust script exited before registration");
            }
            Thread.sleep(10);
        }
    }
}
