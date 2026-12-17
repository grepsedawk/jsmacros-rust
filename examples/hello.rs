// SPDX-License-Identifier: MIT
use jsmacros::prelude::*;

fn main() {
    if let Some(player) = Player::get_player() {
        let pos = player.get_pos();
        let summary = format!(
            "{} at {:.1}, {:.1}, {:.1} ({})",
            player.get_name().get_string(),
            pos.get_x(),
            pos.get_y(),
            pos.get_z(),
            Client::get_fps()
        );
        Chat::log(summary);
    } else {
        Chat::log("Join a world first.");
    }
}
