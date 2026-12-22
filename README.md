<p align="center">
  <img src="src/main/resources/assets/jsmacros_rust/icon.png" alt="JsMacros Rust" width="128">
</p>

# JsMacros Rust

Write Minecraft macros in Rust with JsMacros 26+ on Fabric. Uses the full typed JsMacros API, typed events, closures, and dynamic Java interop with cached builds and IDE support.

**[jsmacros.com](https://jsmacros.com/)** · **[Rust docs](https://jsmacros.com/languages/rust/)** · [Releases](https://github.com/grepsedawk/jsmacros-rust/releases) · [Examples](https://jsmacros.com/guides/examples/) · [API reference](https://jsmacros.com/api/)

You need [JsMacros 26+](https://modrinth.com/mod/jsmacros-reloaded) 2.5 or newer and [Rust](https://rustup.rs/) 1.80 or newer. Put both mod jars in `mods/` and make sure your Minecraft launcher can find `rustc` on its `PATH`. If you want Cargo package projects, keep `cargo` on `PATH` too.

Save this as `hello.rs` in `config/jsMacros/Macros/`. Press `K`, add a keybind, select `hello.rs`, and close the menu. Press your key in a world to see your position in local chat.

```rust
use jsmacros::prelude::*;

fn main() {
    if let Some(player) = Player::get_player() {
        let pos = player.get_pos();
        Chat::log(format!(
            "{} at {:.1}, {:.1}, {:.1}",
            player.get_name().get_string(),
            pos.get_x(),
            pos.get_y(),
            pos.get_z()
        ));
    }
}
```

**Only run scripts you trust.** Each trigger compiles a native program and runs it with your account's permissions. Avoid binding a standalone script directly to high-frequency events such as `Tick` when a single listener handles it cleanly:

```rust
use jsmacros::prelude::*;

fn main() {
    JsMacros::once_event::<events::Tick>(|_, _| Chat::log("Hello from Rust!"));
    JsMacros::run();
}
```

`JsMacros::run()` keeps the process alive while callbacks are registered. Use `JsMacros::on_event` for recurring typed events, `Slot<T>` or `Shared<T>` for state across callbacks, and `.off()` on a `Listener` to remove it.

## What `0.2.0` includes

- **Full typed JsMacros API**: `use jsmacros::prelude::*;` imports every `@Library` singleton (`Chat`, `Client`, `FS`, `GlobalVars`, `Hud`, `JsMacros`, `KeyBind`, `Player`, `Request`, `Time`, `World`, and more), `events::*` structs, helper wrappers with `Deref` inheritance, `Option<T>` nullables, 1-RPC `Vec<T>` / `HashMap<K, V>` / `Vec<u8>`, varargs, and direct Rust closure inference.
- **Dynamic Java escape hatch**: `java!` and `try_java!` chains (`java!(mc.options.gamma = 2.0)`) and `.into()`-free tuple `.call("method", (a, b))` work directly on raw Java or Minecraft objects.
- **Build cache and IDE autocomplete**: `libjsmacros.rlib` and compiled `.rs` binaries are cached under `config/jsMacros/rust/cache/`, and `config/jsMacros/Macros/rust-project.json` stays synced for `rust-analyzer`.
- **Optional Cargo projects**: Put a `Cargo.toml` in a subfolder (depending on `jsmacros = { path = "../../rust/jsmacros" }`) and `jsmacros-rust` builds it with `cargo build`.
