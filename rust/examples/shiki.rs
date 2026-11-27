//! Diagnostic probe for a real Shikimori offline index.
//!
//! Usage: cargo run --release --example shiki -- C:\Temp\shiki.json

use kino_core::{ShikiIndex, ShikiQuery};

fn main() {
    let path = std::env::args().nth(1).expect("path to shiki_index.json");
    let bytes = std::fs::read(&path).expect("read index");
    let started = std::time::Instant::now();
    let index = ShikiIndex::parse(&bytes).expect("parse index");
    println!("parse: {:?}", started.elapsed());

    for title in ["steins gate", "bpata шteйha", "napyto", "ataka titahob"] {
        let hit = index.match_titles(&ShikiQuery {
            norms: vec![title.to_string()],
            solids: vec![title.replace(' ', "")],
            cores: vec![title.to_string()],
        });
        println!("{title:?} -> {hit:?}");
    }
}
