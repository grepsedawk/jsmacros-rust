// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

final class RustBridge {
    interface Api {
        String call(String method, String[] args) throws Exception;
        default void attach(RustBridge bridge) {}
        default String workerCall(String method, String[] args) throws Exception { return call(method, args); }
    }

    private static final HexFormat HEX = HexFormat.of();
    private static final String[] END = {};
    private final String prefix = "jsmacros:" + UUID.randomUUID() + ":";
    private final Map<Long, LinkedBlockingQueue<String[]>> channels = new HashMap<>();
    private final LinkedBlockingQueue<String[]> main = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<String> outbound = new LinkedBlockingQueue<>();
    private final Api api;
    private final Map<Long, Thread> workers = new HashMap<>();
    private Thread mainCall;
    private boolean exitInterrupt;
    private long nextChannel;
    private boolean closed;

    RustBridge(ProcessBuilder runtime, Api api) {
        this.api = api;
        channels.put(0L, main);
        runtime.environment().put("JSMACROS_RPC", prefix);
        api.attach(this);
    }

    void writeTo(BufferedWriter stdin) {
        Thread.startVirtualThread(() -> {
            try {
                while (true) {
                    String message = outbound.take();
                    if (message.isEmpty()) return;
                    stdin.write(message);
                    stdin.write('\n');
                    stdin.flush();
                }
            } catch (InterruptedException | IOException e) {
                finish();
            }
        });
    }

    void receive(String line, Consumer<String> log) {
        int start = line.indexOf(prefix);
        if (start < 0) {
            log.accept(line);
            return;
        }
        if (start > 0) log.accept(line.substring(0, start));
        String[] request = line.substring(start + prefix.length()).split("\t", -1);
        int separator = request[0].indexOf(':');
        long channel = separator < 0 ? 0 : Long.parseLong(request[0].substring(0, separator));
        request[0] = request[0].substring(separator + 1);
        synchronized (this) {
            if (closed) return;
            if (channel < 0) {
                var worker = Thread.ofVirtual().unstarted(() -> {
                    try {
                        respond(channel, request, arguments(request));
                    } catch (InterruptedException e) {
                        error(channel, e);
                    } finally {
                        synchronized (this) {
                            workers.remove(channel, Thread.currentThread());
                        }
                    }
                });
                workers.put(channel, worker);
                worker.start();
                return;
            }
            var requests = channels.get(channel);
            if (requests != null) requests.add(request);
            else error(channel, new IllegalStateException("Callback has ended"));
        }
    }

    synchronized void finish() {
        if (closed) return;
        closed = true;
        channels.values().forEach(queue -> queue.add(END));
        channels.clear();
        workers.values().forEach(Thread::interrupt);
        if (mainCall != null) {
            exitInterrupt = true;
            mainCall.interrupt();
        }
        outbound.add("");
    }

    void dispatch() throws InterruptedException {
        try {
            pump(0, main, null);
        } catch (InterruptedException e) {
            synchronized (this) {
                if (!exitInterrupt) throw e;
            }
        } finally {
            synchronized (this) {
                if (exitInterrupt) Thread.interrupted();
            }
        }
    }

    Object invoke(long callbackId, String[] args, JavaAccess java) throws Exception {
        var requests = new LinkedBlockingQueue<String[]>();
        long channel;
        synchronized (this) {
            if (closed) throw new IllegalStateException("Rust script exited");
            channel = ++nextChannel;
            channels.put(channel, requests);
        }
        try {
            var message = new StringBuilder(channel + ":invoke\t" + callbackId);
            for (String arg : args) message.append('\t').append(encode(arg));
            outbound.add(message.toString());
            return pump(channel, requests, java);
        } catch (InterruptedException e) {
            error(channel, e);
            throw e;
        } finally {
            synchronized (this) {
                channels.remove(channel);
            }
        }
    }

    private Object pump(long channel, LinkedBlockingQueue<String[]> requests, JavaAccess java) throws InterruptedException {
        while (true) {
            String[] request = requests.take();
            if (request == END) return null;
            String[] args = arguments(request);
            if (java != null && (request[0].equals("return") || request[0].equals("panic"))) {
                try {
                    if (request[0].equals("panic")) throw new IllegalStateException(args[0]);
                    return java.decode(args[0]);
                } finally {
                    outbound.add(channel + ":null");
                }
            }
            synchronized (this) {
                if (closed) return null;
                if (channel == 0) mainCall = Thread.currentThread();
            }
            try {
                respond(channel, request, args);
            } finally {
                synchronized (this) {
                    if (channel == 0) mainCall = null;
                }
            }
        }
    }

    private static String[] arguments(String[] request) {
        String[] args = new String[request.length - 1];
        for (int i = 0; i < args.length; i++) {
            args[i] = new String(HEX.parseHex(request[i + 1]), StandardCharsets.UTF_8);
        }
        return args;
    }

    private void error(long channel, Throwable e) {
        outbound.add(channel + ":error\t" + encode(e.toString()));
    }

    private void respond(long channel, String[] request, String[] args) throws InterruptedException {
        try {
            String result = channel < 0 ? api.workerCall(request[0], args) : api.call(request[0], args);
            outbound.add(channel + ":" + (result == null ? "null" : "ok\t" + encode(result)));
        } catch (InterruptedException e) {
            throw e;
        } catch (Throwable e) {
            error(channel, e);
            if (e instanceof VirtualMachineError fatal) throw fatal;
        }
    }

    private static String encode(String value) {
        return HEX.formatHex(value.getBytes(StandardCharsets.UTF_8));
    }
}
