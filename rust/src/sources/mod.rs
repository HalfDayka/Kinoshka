#![allow(dead_code)]

//! Pure source parsers. Network/HTTP glue stays in Kotlin for now; these
//! modules own provider-specific parsing, ladders and normalization so they can
//! be reused by desktop, Android and tests without WebView.

pub mod alloha;
pub mod anime_core;
pub mod anixart;
pub mod anistar;
pub mod generic_embed;
pub mod hdrezka;
pub mod kodik;
pub mod rutracker;
pub mod shikimori_video;
pub mod smarthard;
pub mod source_parse;
pub mod stremio;
pub mod videocdn;
pub mod videohub;
pub mod webmaster;

use serde::Serialize;
use std::collections::BTreeMap;

/// Structured episode row shared by Alloha/VideoCDN/VideoHub and future ports.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EpisodeTrack {
    pub dub_id: String,
    pub dub_title: String,
    pub season_number: i64,
    pub episode_number: i64,
    pub title: Option<String>,
    pub player_url: String,
}

/// Provider-neutral `SourceParse` mirroring the Kotlin data class.
///
/// Maps serialize as JSON objects; tuple arrays become two-element arrays.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceParse {
    pub source_name: String,
    pub url: String,
    pub headers: BTreeMap<String, String>,
    pub qualities: BTreeMap<String, String>,
    pub voice_rows: Vec<(String, String)>,
    pub tracks: Vec<EpisodeTrack>,
    pub ladders: BTreeMap<String, BTreeMap<String, String>>,
    pub headers_by_url: BTreeMap<String, BTreeMap<String, String>>,
}
