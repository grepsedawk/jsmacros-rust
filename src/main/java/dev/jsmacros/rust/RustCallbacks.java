// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import xyz.wagyourtail.jsmacros.core.event.BaseEvent;
import xyz.wagyourtail.jsmacros.core.event.EventFilterer;
import xyz.wagyourtail.jsmacros.core.event.IEventListener;
import xyz.wagyourtail.jsmacros.core.language.BaseScriptContext;
import xyz.wagyourtail.jsmacros.core.language.EventContainer;
import xyz.wagyourtail.jsmacros.core.library.impl.FJsMacros;

import java.util.HashMap;
import java.util.Map;

public final class RustCallbacks implements AutoCloseable {
    private final BaseScriptContext<?> context;
    private final FJsMacros macros;
    private final JavaAccess java;
    private final RustBridge bridge;
    private final Map<Long, Registration> listeners = new HashMap<>();
    private boolean closed;

    public RustCallbacks(BaseScriptContext<?> context, FJsMacros macros, JavaAccess java, RustBridge bridge) {
        this.context = context;
        this.macros = macros;
        this.java = java;
        this.bridge = bridge;
    }

    public String call(String method, String[] args) throws Exception {
        synchronized (context) {
            if (closed || context.isContextClosed()) {
                throw new BaseScriptContext.ScriptAssertionError("Context closed");
            }
            return switch (method) {
                case "Callback.wrap" -> {
                    requireArity(method, args, 1);
                    yield java.encode(new RustMethodWrapper<>(context, java, bridge, Long.parseLong(args[0])));
                }
                case "Callback.on", "Callback.once" -> {
                    boolean once = method.equals("Callback.once");
                    if (once) {
                        requireArity(method, args, 3);
                    } else if (args.length != 3 && args.length != 4) {
                        throw new IllegalArgumentException(method + " requires 3 or 4 arguments");
                    }
                    long callbackId = Long.parseLong(args[0]);
                    if (!args[2].equals("true") && !args[2].equals("false")) {
                        throw new IllegalArgumentException("Joined must be true or false");
                    }
                    if (listeners.containsKey(callbackId)) {
                        throw new IllegalArgumentException("Callback already registered: " + callbackId);
                    }
                    Registration registration = new Registration();
                    RustMethodWrapper<BaseEvent, EventContainer<?>> wrapper =
                        new RustMethodWrapper<>(context, java, bridge, callbackId) {
                            @Override
                            public void accept(BaseEvent event, EventContainer<?> container) {
                                if (once && !forget(callbackId, registration)) return;
                                try {
                                    super.accept(event, container);
                                } catch (RuntimeException | Error e) {
                                    forget(callbackId, registration);
                                    throw e;
                                }
                            }
                        };
                    boolean joined = Boolean.parseBoolean(args[2]);
                    EventFilterer filterer = args.length == 4 ? (EventFilterer) java.decode(args[3]) : null;
                    registration.listener = once
                        ? macros.once(args[1], joined, wrapper)
                        : (filterer != null
                            ? macros.on(args[1], filterer, joined, wrapper)
                            : macros.on(args[1], joined, wrapper));
                    listeners.put(callbackId, registration);
                    yield null;
                }
                case "Callback.off" -> {
                    requireArity(method, args, 1);
                    long callbackId = Long.parseLong(args[0]);
                    Registration registration = listeners.get(callbackId);
                    if (registration != null) {
                        forget(callbackId, registration);
                    }
                    yield null;
                }
                default -> throw new IllegalArgumentException("Unknown callback method: " + method);
            };
        }
    }

    private boolean forget(long callbackId, Registration registration) {
        synchronized (context) {
            if (!listeners.remove(callbackId, registration)) return false;
            macros.off(registration.listener);
            context.eventListeners.remove(registration.listener);
            return true;
        }
    }

    @Override
    public void close() {
        synchronized (context) {
            if (closed) return;
            closed = true;
            IEventListener[] owned = context.eventListeners.keySet().toArray(IEventListener[]::new);
            for (IEventListener listener : owned) {
                macros.off(listener);
            }
            context.eventListeners.clear();
            listeners.clear();
        }
    }

    private static void requireArity(String method, String[] args, int expected) {
        if (args.length != expected) {
            throw new IllegalArgumentException(method + " requires " + expected + " arguments");
        }
    }

    private static final class Registration {
        private IEventListener listener;
    }
}
