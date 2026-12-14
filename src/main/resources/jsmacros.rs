// SPDX-License-Identifier: MIT
#![crate_name = "jsmacros"]
#![crate_type = "rlib"]

pub mod api;
mod callbacks;
pub mod java;
use callbacks::{release, try_call};
pub use callbacks::{JsMacros, Listener};
use std::str::FromStr;

fn encode(value: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut encoded = String::with_capacity(value.len() * 2);
    for byte in value.bytes() {
        encoded.push(HEX[(byte >> 4) as usize] as char);
        encoded.push(HEX[(byte & 15) as usize] as char);
    }
    encoded
}

fn decode(value: &str, method: &str) -> String {
    fn digit(byte: u8) -> Option<u8> {
        match byte {
            b'0'..=b'9' => Some(byte - b'0'),
            b'a'..=b'f' => Some(byte - b'a' + 10),
            _ => None,
        }
    }
    if value.len() % 2 != 0 {
        panic!("JsMacros {method}: response has odd-length hex");
    }
    let bytes: Vec<u8> = value
        .as_bytes()
        .chunks_exact(2)
        .map(|pair| match (digit(pair[0]), digit(pair[1])) {
            (Some(high), Some(low)) => high * 16 + low,
            _ => panic!("JsMacros {method}: response contains invalid hex"),
        })
        .collect();
    String::from_utf8(bytes)
        .unwrap_or_else(|error| panic!("JsMacros {method}: response is not UTF-8: {error}"))
}

fn call(method: &str, args: &[&str]) -> Option<String> {
    try_call(method, args).unwrap_or_else(|error| panic!("JsMacros {method}: {error}"))
}

fn required(method: &str, args: &[&str]) -> String {
    call(method, args).unwrap_or_else(|| panic!("JsMacros {method}: unexpected null response"))
}

fn parse<T: FromStr>(method: &str, value: &str) -> T {
    value
        .parse()
        .unwrap_or_else(|_| panic!("JsMacros {method}: invalid response value {value:?}"))
}

fn void(method: &str, args: &[&str]) {
    if call(method, args).is_some() {
        panic!("JsMacros {method}: expected null response for void call");
    }
}

pub struct Chat;

impl Chat {
    pub fn log(message: impl AsRef<str>) {
        void("Chat.log", &[message.as_ref()]);
    }

    pub fn say(message: impl AsRef<str>) {
        void("Chat.say", &[message.as_ref()]);
    }
}

pub struct Client;

impl Client {
    pub fn wait_tick(ticks: i32) {
        void("Client.waitTick", &[&ticks.to_string()]);
    }
}

pub struct Player;

impl Player {
    pub fn get_player() -> Option<LocalPlayer> {
        call("Player.getPlayer", &[]).map(|handle| LocalPlayer { handle })
    }
}

#[derive(Clone, Debug)]
pub struct LocalPlayer {
    handle: String,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Pos3D {
    pub x: f64,
    pub y: f64,
    pub z: f64,
}

impl LocalPlayer {
    pub fn pos(&self) -> Pos3D {
        let value = required("Player.getPos", &[&self.handle]);
        let coordinates: Vec<&str> = value.split_whitespace().collect();
        if coordinates.len() != 3 {
            panic!("JsMacros Player.getPos: expected three coordinates, got {value:?}");
        }
        Pos3D {
            x: parse("Player.getPos", coordinates[0]),
            y: parse("Player.getPos", coordinates[1]),
            z: parse("Player.getPos", coordinates[2]),
        }
    }

    pub fn name(&self) -> String {
        required("Player.getName", &[&self.handle])
    }
}

pub struct World;

impl World {
    pub fn is_world_loaded() -> bool {
        parse("World.isWorldLoaded", &required("World.isWorldLoaded", &[]))
    }

    pub fn get_dimension() -> Option<String> {
        call("World.getDimension", &[])
    }

    pub fn get_time() -> i64 {
        parse("World.getTime", &required("World.getTime", &[]))
    }
}

pub struct GlobalVars;

impl GlobalVars {
    pub fn get_string(name: impl AsRef<str>) -> Option<String> {
        call("GlobalVars.getString", &[name.as_ref()])
    }

    pub fn put_string(name: impl AsRef<str>, value: impl AsRef<str>) {
        void("GlobalVars.putString", &[name.as_ref(), value.as_ref()]);
    }

    pub fn get_int(name: impl AsRef<str>) -> Option<i32> {
        call("GlobalVars.getInt", &[name.as_ref()]).map(|value| parse("GlobalVars.getInt", &value))
    }

    pub fn put_int(name: impl AsRef<str>, value: i32) {
        void("GlobalVars.putInt", &[name.as_ref(), &value.to_string()]);
    }

    pub fn get_boolean(name: impl AsRef<str>) -> Option<bool> {
        call("GlobalVars.getBoolean", &[name.as_ref()])
            .map(|value| parse("GlobalVars.getBoolean", &value))
    }

    pub fn put_boolean(name: impl AsRef<str>, value: bool) {
        void(
            "GlobalVars.putBoolean",
            &[name.as_ref(), &value.to_string()],
        );
    }

    pub fn toggle_boolean(name: impl AsRef<str>) -> Option<bool> {
        call("GlobalVars.toggleBoolean", &[name.as_ref()])
            .map(|value| parse("GlobalVars.toggleBoolean", &value))
    }

    pub fn remove(name: impl AsRef<str>) {
        void("GlobalVars.remove", &[name.as_ref()]);
    }
}

pub struct KeyBind;

impl KeyBind {
    pub fn key(key: impl AsRef<str>, pressed: bool) {
        void("KeyBind.key", &[key.as_ref(), &pressed.to_string()]);
    }

    pub fn key_bind(binding: impl AsRef<str>, pressed: bool) {
        void("KeyBind.keyBind", &[binding.as_ref(), &pressed.to_string()]);
    }
}

pub struct Event;

impl Event {
    pub fn name() -> String {
        std::env::var("JSMACROS_EVENT").unwrap_or_default()
    }
}

pub mod prelude {
    pub use crate::java::{Java, Value};
    pub use crate::{Chat, Client, Event, GlobalVars, KeyBind, LocalPlayer, Player, Pos3D, World};
    pub use crate::{JsMacros, Listener};
}
