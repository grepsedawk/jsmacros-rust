// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.util.Map;
import java.util.Objects;
import xyz.wagyourtail.jsmacros.client.api.helper.world.entity.ClientPlayerEntityHelper;
import xyz.wagyourtail.jsmacros.client.api.library.impl.FChat;
import xyz.wagyourtail.jsmacros.client.api.library.impl.FClient;
import xyz.wagyourtail.jsmacros.client.api.library.impl.FKeyBind;
import xyz.wagyourtail.jsmacros.client.api.library.impl.FPlayer;
import xyz.wagyourtail.jsmacros.client.api.library.impl.FWorld;
import xyz.wagyourtail.jsmacros.core.library.BaseLibrary;
import xyz.wagyourtail.jsmacros.core.library.impl.FGlobalVars;

final class RustApi {
    private final Object playerLock = new Object();
    private final FChat chat;
    private final FClient client;
    private final FPlayer player;
    private final FWorld world;
    private final FGlobalVars globals;
    private final FKeyBind keys;
    private ClientPlayerEntityHelper<?> currentPlayer;
    private String playerHandle;
    private long nextHandle;

    RustApi(Map<String, BaseLibrary> libraries) {
        chat = (FChat) libraries.get("Chat");
        client = (FClient) libraries.get("Client");
        player = (FPlayer) libraries.get("Player");
        world = (FWorld) libraries.get("World");
        globals = (FGlobalVars) libraries.get("GlobalVars");
        keys = (FKeyBind) libraries.get("KeyBind");
    }

    void log(String line) {
        try {
            chat.log(line);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    String call(String method, String[] args) throws Exception {
        int arity = switch (method) {
            case "Player.getPlayer", "World.isWorldLoaded", "World.getDimension", "World.getTime" -> 0;
            case "Chat.log", "Chat.say", "Client.waitTick", "Player.getPos", "Player.getName",
                    "GlobalVars.getString", "GlobalVars.getInt", "GlobalVars.getBoolean",
                    "GlobalVars.toggleBoolean", "GlobalVars.remove" -> 1;
            case "GlobalVars.putString", "GlobalVars.putInt", "GlobalVars.putBoolean",
                    "KeyBind.key", "KeyBind.keyBind" -> 2;
            default -> throw new IllegalArgumentException("Unsupported Rust API method: " + method);
        };
        Objects.requireNonNull(args, "args");
        if (args.length != arity) {
            throw new IllegalArgumentException(method + " expects " + arity + " arguments, got " + args.length);
        }
        for (String arg : args) {
            Objects.requireNonNull(arg, "argument");
        }
        switch (method) {
            case "Chat.log" -> chat.log(args[0]);
            case "Chat.say" -> chat.say(args[0]);
            case "Client.waitTick" -> client.waitTick(Integer.parseInt(args[0]));
            case "Player.getPlayer" -> {
                synchronized (playerLock) {
                    refreshPlayer();
                    return playerHandle;
                }
            }
            case "Player.getPos" -> {
                var pos = requirePlayer(args[0]).getPos();
                return pos.x + " " + pos.y + " " + pos.z;
            }
            case "Player.getName" -> {
                return requirePlayer(args[0]).getName().getString();
            }
            case "World.isWorldLoaded" -> {
                return Boolean.toString(world.isWorldLoaded());
            }
            case "World.getDimension" -> {
                return world.getDimension();
            }
            case "World.getTime" -> {
                return Long.toString(world.getTime());
            }
            case "GlobalVars.getString" -> {
                return globals.getString(args[0]);
            }
            case "GlobalVars.putString" -> globals.putString(args[0], args[1]);
            case "GlobalVars.getInt" -> {
                Integer value = globals.getInt(args[0]);
                return value == null ? null : value.toString();
            }
            case "GlobalVars.putInt" -> globals.putInt(args[0], Integer.parseInt(args[1]));
            case "GlobalVars.getBoolean" -> {
                Boolean value = globals.getBoolean(args[0]);
                return value == null ? null : value.toString();
            }
            case "GlobalVars.putBoolean" -> globals.putBoolean(args[0], parseBoolean(args[1]));
            case "GlobalVars.toggleBoolean" -> {
                Boolean value = globals.toggleBoolean(args[0]);
                return value == null ? null : value.toString();
            }
            case "GlobalVars.remove" -> globals.remove(args[0]);
            case "KeyBind.key" -> keys.key(args[0], parseBoolean(args[1]));
            case "KeyBind.keyBind" -> keys.keyBind(args[0], parseBoolean(args[1]));
        }
        return null;
    }

    private static boolean parseBoolean(String value) {
        return switch (value) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Expected true or false, got: " + value);
        };
    }

    private void refreshPlayer() {
        var latest = player.getPlayer();
        if (latest == null) {
            currentPlayer = null;
            playerHandle = null;
        } else if (currentPlayer == null || currentPlayer.getRaw() != latest.getRaw()) {
            currentPlayer = latest;
            playerHandle = "player:" + ++nextHandle;
        }
    }

    private ClientPlayerEntityHelper<?> requirePlayer(String handle) {
        synchronized (playerLock) {
            refreshPlayer();
            if (currentPlayer == null || !handle.equals(playerHandle)) {
                throw new IllegalArgumentException("Unknown or stale player handle: " + handle);
            }
            return currentPlayer;
        }
    }
}
