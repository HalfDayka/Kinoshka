//! Общие тестовые фикстуры из `test-fixtures/` и smoke-тест их чтения.
//!
//! Файл не использует feature-флаги, поэтому запускается обычным
//! `cargo test --test fixtures` и `cargo test`.

use std::fs;
use std::path::{Path, PathBuf};

/// Корень каталога `test-fixtures` (`rust/../test-fixtures`).
pub fn fixtures_root() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .join("test-fixtures")
}

/// Полный путь к фикстуре по относительному пути внутри `test-fixtures`.
pub fn fixture_path(relative: &str) -> PathBuf {
    fixtures_root().join(relative)
}

/// Есть ли такой файл фикстуры.
pub fn fixture_exists(relative: &str) -> bool {
    fixture_path(relative).is_file()
}

/// Читает текстовую фикстуру в UTF-8 с понятной ошибкой, если файла нет.
pub fn read_fixture(relative: &str) -> String {
    let path = fixture_path(relative);
    fs::read_to_string(&path).unwrap_or_else(|error| {
        panic!(
            "Не удалось прочитать фикстуру '{}' ({}): {}",
            relative,
            path.display(),
            error
        )
    })
}

/// Все файлы в подкаталоге фикстур (рекурсивно), пути относительно `test-fixtures`.
pub fn list_fixtures(relative_dir: &str) -> Vec<String> {
    let root = fixtures_root();
    let dir = root.join(relative_dir);
    let mut files = Vec::new();
    collect_files(&dir, &root, &mut files);
    files.sort();
    files
}

fn collect_files(dir: &Path, root: &Path, out: &mut Vec<String>) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_dir() {
            collect_files(&path, root, out);
        } else if path.is_file() {
            if let Ok(relative) = path.strip_prefix(root) {
                out.push(relative.to_string_lossy().replace('\\', "/"));
            }
        }
    }
}

#[test]
fn fixtures_root_exists() {
    let root = fixtures_root();
    assert!(
        root.is_dir(),
        "каталог test-fixtures не найден: {}",
        root.display()
    );
}

#[test]
fn reads_basic_manifest() {
    let text = read_fixture("manifests/master_basic.m3u8");
    assert_eq!(text.lines().next(), Some("#EXTM3U"), "нет заголовка #EXTM3U");
    assert!(text.contains("BANDWIDTH="));
    assert!(text.contains("RESOLUTION=1280x720"));
    assert!(text.contains("RESOLUTION=1920x1080"));
    assert!(text.contains("https://cdn.fixture.invalid/"));
}

#[test]
fn reads_multi_audio_manifest() {
    let text = read_fixture("manifests/master_multi_audio.m3u8");
    assert_eq!(text.lines().next(), Some("#EXTM3U"));
    assert!(text.contains("#EXT-X-MEDIA:TYPE=AUDIO"));
    assert!(text.contains("GROUP-ID=\"audio\""));
    assert!(text.contains("LANGUAGE=\"ru\""));
    assert!(text.contains("LANGUAGE=\"en\""));
    assert!(text.contains("NAME=\"Russian\""));
    assert!(text.contains("URI=\"https://cdn.fixture.invalid/"));
    assert!(text.contains("RESOLUTION=1280x720"));
    assert!(text.contains("RESOLUTION=1920x1080"));
}

#[test]
fn reads_multi_audio_subtitles_manifest() {
    let text = read_fixture("manifests/master_multi_audio_subtitles.m3u8");
    assert_eq!(text.lines().next(), Some("#EXTM3U"));
    assert!(text.contains("#EXT-X-MEDIA:TYPE=AUDIO"));
    assert!(text.contains("#EXT-X-MEDIA:TYPE=SUBTITLES"));
    assert!(text.contains("SUBTITLES=\"subs\""));
}

#[test]
fn reads_invalid_manifest() {
    let text = read_fixture("manifests/master_invalid.m3u8");
    assert!(!text.trim().is_empty());
    assert!(!text.contains("#EXTM3U"), "битый плейлист не должен содержать #EXTM3U");
}

#[test]
fn reads_all_manifests() {
    let files = list_fixtures("manifests");
    assert!(!files.is_empty(), "в test-fixtures/manifests нет файлов");
    for relative in &files {
        let text = read_fixture(relative);
        assert!(!text.trim().is_empty(), "пустая фикстура {relative}");
    }
    for expected in [
        "manifests/master_basic.m3u8",
        "manifests/master_multi_audio.m3u8",
        "manifests/master_multi_audio_subtitles.m3u8",
        "manifests/master_invalid.m3u8",
    ] {
        assert!(
            files.iter().any(|file| file == expected),
            "не найден ожидаемый манифест {expected}"
        );
    }
}

#[test]
fn all_fixture_urls_use_invalid_hosts() {
    let mut files = list_fixtures("manifests");
    files.extend(list_fixtures("sources"));
    assert!(!files.is_empty());
    for relative in files {
        let text = read_fixture(&relative);
        for token in text.split_whitespace() {
            let token = token
                .trim_matches(|c: char| matches!(c, ',' | ';' | ')' | ']' | '}'));
            let token = token.strip_prefix("URI=").unwrap_or(token);
            let candidate = token.trim_matches(|c: char| matches!(c, '"' | '\''));
            if let Some(rest) = candidate
                .strip_prefix("https://")
                .or_else(|| candidate.strip_prefix("http://"))
            {
                let host = rest.split('/').next().unwrap_or("");
                assert!(
                    host.ends_with(".invalid"),
                    "URL в {relative} должен быть на *.invalid: {candidate}"
                );
            }
        }
    }
}
