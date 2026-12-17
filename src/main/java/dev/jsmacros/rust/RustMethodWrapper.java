// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import xyz.wagyourtail.jsmacros.core.MethodWrapper;
import xyz.wagyourtail.jsmacros.core.language.BaseScriptContext;

public class RustMethodWrapper<T, U> extends MethodWrapper<T, U, Object, BaseScriptContext<?>> {
    private final long callbackId;
    private final JavaAccess java;
    private final RustBridge bridge;

    public RustMethodWrapper(BaseScriptContext<?> context, JavaAccess java, RustBridge bridge, long callbackId) {
        super(context);
        this.callbackId = callbackId;
        this.java = java;
        this.bridge = bridge;
    }

    private Object invoke(Object... args) {
        Thread caller = Thread.currentThread();
        boolean bound;
        synchronized (ctx) {
            if (ctx.isContextClosed()) {
                throw new BaseScriptContext.ScriptAssertionError("Context closed");
            }
            bound = !ctx.getBoundThreads().contains(caller) && ctx.bindCallerThread();
        }
        try {
            String[] taggedArgs = new String[args.length];
            try {
                for (int i = 0; i < args.length; i++) {
                    taggedArgs[i] = java.encode(args[i]);
                }
            } catch (RuntimeException | Error e) {
                for (String tagged : taggedArgs) {
                    if (tagged != null && tagged.startsWith("h")) {
                        java.release(Long.parseLong(tagged.substring(1)));
                    }
                }
                throw e;
            }
            return bridge.invoke(callbackId, taggedArgs, java);
        } catch (InterruptedException e) {
            caller.interrupt();
            throw new RuntimeException("Rust callback interrupted", e);
        } catch (Exception e) {
            throw new RuntimeException("Rust callback failed", e);
        } finally {
            if (bound) {
                ctx.unbindThread(caller);
            }
        }
    }

    @Override
    public void accept(T value) {
        invoke(value);
    }

    @Override
    public void accept(T first, U second) {
        invoke(first, second);
    }

    @Override
    public Object apply(T value) {
        return invoke(value);
    }

    @Override
    public Object apply(T first, U second) {
        return invoke(first, second);
    }

    @Override
    public boolean test(T value) {
        return Boolean.TRUE.equals(invoke(value));
    }

    @Override
    public boolean test(T first, U second) {
        return Boolean.TRUE.equals(invoke(first, second));
    }

    @Override
    public int compare(T first, T second) {
        return ((Number) invoke(first, second)).intValue();
    }

    @Override
    public void run() {
        invoke();
    }

    @Override
    public Object get() {
        return invoke();
    }
}
