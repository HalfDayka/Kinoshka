//! Synthetic throughput check for the turbo parser.
//!
//! Run with:
//!   cargo run --release --example bench
//!
//! This is deliberately dependency-free and does not replace a real
//! benchmark harness; it exists to catch order-of-magnitude regressions and
//! to compare the Rust path against the Kotlin fallback on the same machine.

use base64::{engine::general_purpose::STANDARD, Engine as _};
use std::time::Instant;

fn main() {
    let json = synthetic_config(40, 10);
    let blob = obfuscate(&json);
    println!(
        "blob: {} KiB, entries: {}",
        blob.len() / 1024,
        json.matches("\"title\"").count()
    );

    // Warm-up: base64/regex caches and allocator.
    let warm = kino_core::extract_turbo_entries(&blob);
    println!("parsed entries: {}", warm.len());

    let iterations = 50;
    let started = Instant::now();
    let mut total = 0usize;
    for _ in 0..iterations {
        total += kino_core::extract_turbo_entries(&blob).len();
    }
    let elapsed = started.elapsed();
    println!(
        "{} iterations in {:?} ({:.2} ms/iter, {} entries/iter)",
        iterations,
        elapsed,
        elapsed.as_secs_f64() * 1000.0 / iterations as f64,
        total / iterations
    );
}

fn synthetic_config(episodes: usize, dubs: usize) -> String {
    let mut entries = Vec::new();
    for dub in 0..dubs {
        for episode in 1..=episodes {
            entries.push(format!(
                "{{\"title\":\"(RU) DUB {dub}\",\"t1\":\"S01E{episode:02} - Episode {episode}\",\
                 \"file\":\"[240p]https://cdn.example/d{dub}/e{episode}-240.mp4,\
                 [720p]https://cdn.example/d{dub}/e{episode}-720.mp4,\
                 [1080p]https://cdn.example/d{dub}/e{episode}-1080.mp4,\
                 [Auto]https://cdn.example/d{dub}/e{episode}/index.m3u8\"}}"
            ));
        }
    }
    format!("{{\"file\":[{}]}}", entries.join(","))
}

fn obfuscate(json: &str) -> String {
    let payload = STANDARD.encode(json.as_bytes());
    let prefix = "TU7OIX3m1TZWcJbYJa2VBWKETvEJCLzkwvf6qPVMqnvvwzRcUhGajjnQPbCYWIBNlKeKWX1w";
    let with_junk = format!("{}//dS91L3U=F{}", &payload[..40], &payload[40..]);
    format!("{prefix}{with_junk}")
}
