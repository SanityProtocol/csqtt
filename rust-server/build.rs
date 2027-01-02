// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

//! Draws the version the panel's header shows (version_drawing.rs) from Cargo.toml's.

mod version_drawing;

fn main() {
    println!("cargo::rerun-if-changed=build.rs");
    println!("cargo::rerun-if-changed=version_drawing.rs");
    println!("cargo::rerun-if-env-changed=CARGO_PKG_VERSION");
    let out = std::path::Path::new(&std::env::var_os("OUT_DIR").expect("cargo sets OUT_DIR")).join("brand_version.svg");
    std::fs::write(out, version_drawing::draw(&std::env::var("CARGO_PKG_VERSION").expect("cargo sets CARGO_PKG_VERSION"))).expect("the version's drawing");
}
