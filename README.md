<p align="center">
  <img src="src/main/resources/assets/jsmacros_rust/icon.png" alt="JsMacros Rust" width="128">
</p>

# JsMacros Rust

Write Minecraft macros in Rust with JsMacros 26+ on Fabric. Bind scripts to keys, listen for events, and call the JsMacros API from Rust.

**[Rust docs](https://jsmacros.com/languages/rust/)** · [Examples](https://jsmacros.com/guides/examples/) · [API reference](https://jsmacros.com/api/)

You need [JsMacros 26+](https://modrinth.com/mod/jsmacros-reloaded) 2.4 or later and [Rust](https://rustup.rs/). Put both mod jars in `mods/` and make sure your Minecraft launcher can find `rustc` on its `PATH`.

Save this as `hello.rs` in `config/jsMacros/Macros/`. Press `K`, add a keybind, select `hello.rs`, and close the menu. Press your key in a world to see your position in local chat.

```rust
use jsmacros::prelude::*;

fn main() {
    if let Some(player) = Player::get_player() {
        Chat::log(format!("{} at {:?}", player.name(), player.pos()));
    }
}
```

**Only run scripts you trust.** Each trigger compiles a native program and runs it with your account's permissions. Avoid binding a file directly to `Tick`. Register a listener once instead.

```rust
use jsmacros::prelude::*;

fn main() {
    JsMacros::once("Tick", |_, _| Chat::log("Hello from Rust!"));
    JsMacros::run();
}
```

`JsMacros::run()` keeps the process alive while callbacks are registered. Use `JsMacros::on` for recurring events and call `.off()` on the returned listener to remove it.

The `jsmacros::api` module exposes generated library functions. Use `Java::root("event")` for the triggering event and `.call()` or `.get()` on Java objects for methods and fields. The compiler uses Rust 2021 and the standard library. It doesn't resolve Cargo dependencies.
