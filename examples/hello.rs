// SPDX-License-Identifier: MIT
use jsmacros::prelude::*;

fn main() {
    if let Some(player) = Player::get_player() {
        let pos = player.pos();
        Chat::log(format!(
            "{} at {:.1}, {:.1}, {:.1}",
            player.name(),
            pos.x,
            pos.y,
            pos.z
        ));
    } else {
        Chat::log("Join a world first.");
    }
}
