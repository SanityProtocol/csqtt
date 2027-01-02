// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

//! The version beside the panel's name is a drawing, in the hand of the logo. It is made from Cargo.toml's `version` while the
//! server is built (build.rs), so no release has to draw it anew: 2.6.1's panel still said v2.6.0.

/// A sign's width, where its first stroke starts (from its left edge, and from the top of the page's drawing), and its strokes
/// from there. Signs are 34 high, from 14 to 48; a stroke is 6 wide.
fn sign(sign: char) -> Option<(f32, f32, f32, &'static str)> {
    Some(match sign {
        '0' => (24.0, 12.0, 14.0, "q-12,0 -12,17 q0,17 12,17 q12,0 12,-17 q0,-17 -12,-17 z"),
        '1' => (11.0, 0.0, 21.0, "l11,-7 v34"),
        '2' => (24.0, 0.0, 20.0, "q4,-6 12,-6 h4 q8,0 8,8 q0,6 -6,11 l-16,15 h22"),
        '3' => (24.0, 1.0, 19.0, "q4,-5 11,-5 q11,0 11,8.5 q0,8 -11,8 q12,0 12,9 q0,8.5 -12,8.5 q-8,0 -12,-6"),
        '4' => (24.0, 18.0, 48.0, "v-34 l-18,24 h24"),
        '5' => (24.0, 22.0, 14.0, "h-18 l-2,14 q4,-3 10,-3 q12,0 12,11 q0,12 -13,12 q-7,0 -11,-5"),
        '6' => (24.0, 23.0, 19.0, "q-4,-5 -11,-5 q-12,0 -12,17 q0,17 12,17 q12,0 12,-10 q0,-10 -12,-10 q-10,0 -12,7"),
        '7' => (24.0, 0.0, 14.0, "h24 l-15,34"),
        '8' => (24.0, 12.0, 30.0, "q-10,0 -10,-8 q0,-8 10,-8 q10,0 10,8 q0,8 -10,8 q-12,0 -12,9 q0,9 12,9 q12,0 12,-9 q0,-9 -12,-9 z"),
        '9' => (24.0, 1.0, 43.0, "q4,5 11,5 q12,0 12,-17 q0,-17 -12,-17 q-12,0 -12,10 q0,10 12,10 q10,0 12,-7"),
        '.' => (0.0, 0.0, 47.0, "h0.8"),
        _ => return None,
    })
}

/// «v» and [version]'s numbers as an svg. Its width in the page goes by the signs: `--wide` is 1 for a drawing 146 wide, which
/// v2.6.0's is, and web_panel.css gives what 1 measures on each screen.
pub fn draw(version: &str) -> String {
    let mut path = String::from("M8,24 l10,24 l10,-24");
    let (mut right, mut before) = (28.0, 'v');
    for c in version.chars() {
        let Some((width, x, y, strokes)) = sign(c) else { break };
        let gap = match (before, c) {
            ('v', _) => 6.0,
            (_, '.') => 8.5,
            ('.', _) => 11.5,
            _ => 10.0,
        };
        let left = right + gap;
        path.push_str(&format!(" M{},{y} {strokes}", left + x));
        (right, before) = (left + width, c);
    }
    let wide = right;
    format!(
        r##"<svg class="brand-version" style="--wide: {:.3}" viewBox="4 10 {wide} 42" aria-hidden="true" fill="none" stroke="url(#brandVersionGradient)" stroke-width="6" stroke-linecap="round" stroke-linejoin="round">
<defs><linearGradient id="brandVersionGradient" gradientUnits="userSpaceOnUse" x1="0" y1="0" x2="516" y2="64"><stop offset="0" stop-color="#45B7FF"></stop><stop offset="0.45" stop-color="#2087FF"></stop><stop offset="1" stop-color="#075BFF"></stop></linearGradient></defs>
<path d="{path}"></path>
</svg>"##,
        wide / 146.0
    )
}
