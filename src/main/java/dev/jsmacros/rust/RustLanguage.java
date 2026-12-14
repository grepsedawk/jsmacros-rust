// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.File;
import java.util.LinkedHashMap;
import xyz.wagyourtail.jsmacros.core.library.impl.FJsMacros;
import xyz.wagyourtail.jsmacros.core.Core;
import xyz.wagyourtail.jsmacros.core.config.ScriptTrigger;
import xyz.wagyourtail.jsmacros.core.event.BaseEvent;
import xyz.wagyourtail.jsmacros.core.event.impl.EventCustom;
import xyz.wagyourtail.jsmacros.core.language.BaseLanguage;
import xyz.wagyourtail.jsmacros.core.language.BaseScriptContext;
import xyz.wagyourtail.jsmacros.core.language.EventContainer;

final class RustLanguage extends BaseLanguage<Void, BaseScriptContext<Void>> {
    RustLanguage(RustExtension extension, Core<?, ?> runner) {
        super(extension, runner);
    }

    @Override
    public BaseScriptContext<Void> createContext(BaseEvent event, File file) {
        return new BaseScriptContext<>(runner, event, file) {
            @Override
            public boolean isMultiThreaded() {
                return true;
            }
        };
    }

    @Override
    protected void exec(EventContainer<BaseScriptContext<Void>> ctx, ScriptTrigger macro, BaseEvent event) throws Exception {
        exec(ctx, "rust", null, event);
    }

    @Override
    protected void exec(EventContainer<BaseScriptContext<Void>> ctx, String lang, String script, BaseEvent event) throws Exception {
        File file = ctx.getCtx().getFile();
        var libraries = retrieveLibs(ctx.getCtx());
        var roots = new LinkedHashMap<String, Object>(libraries);
        roots.put("event", event);
        roots.put("context", ctx);
        roots.put("file", file);
        var java = new JavaAccess(roots);
        var api = new RustApi(libraries);
        class Session implements RustBridge.Api, AutoCloseable {
            private RustCallbacks callbacks;
            private boolean closed;

            @Override
            public void attach(RustBridge bridge) {
                callbacks = new RustCallbacks(ctx.getCtx(), (FJsMacros) libraries.get("JsMacros"), java, bridge);
            }

            @Override
            public String workerCall(String method, String[] args) throws Exception {
                var thread = Thread.currentThread();
                ctx.getCtx().bindThread(thread);
                try {
                    return call(method, args);
                } finally {
                    ctx.getCtx().unbindThread(thread);
                }
            }

            @Override
            public String call(String method, String[] args) throws Exception {
                if (method.startsWith("Callback.")) return callbacks.call(method, args);
                if (!method.startsWith("Java.")) return api.call(method, args);
                if (method.equals("Java.call") && args.length >= 2 && (args[1].equals("on") || args[1].equals("once"))
                        && java.decode(args[0]) instanceof FJsMacros) {
                    synchronized (ctx.getCtx()) {
                        if (closed || ctx.getCtx().isContextClosed()) throw new IllegalStateException("Rust script exited");
                        return java.call(method, args);
                    }
                }
                return java.call(method, args);
            }

            @Override
            public void close() {
                synchronized (ctx.getCtx()) {
                    closed = true;
                    if (callbacks != null) callbacks.close();
                    ctx.getCtx().hasMethodWrapperBeenInvoked = false;
                }
            }
        }
        String name = switch (event) {
            case null -> "";
            case EventCustom custom -> custom.eventName;
            default -> event.getEventName();
        };
        try (var session = new Session()) {
            RustRunner.run(file == null ? null : file.toPath(), script, name, api::log, session);
        }
    }
}
