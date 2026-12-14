use std::collections::BTreeMap;

use libvork::AttrValue;
use vork_music_core::{album_of_records, Rec};

fn rec(id: &str, attrs: &[(&str, AttrValue)], blocks: &[&str]) -> Rec {
    Rec {
        ns: "music".into(),
        id: id.into(),
        attrs: attrs.iter().map(|(k, v)| (k.to_string(), v.clone())).collect::<BTreeMap<_, _>>(),
        blocks: blocks.iter().map(|s| s.to_string()).collect(),
    }
}

fn s(v: &str) -> AttrValue {
    AttrValue::Str(v.into())
}

#[test]
fn album_from_cue_sheet() {
    let tracks = r#"[{"n":1,"title":"One","performer":"Finisterre","start":0},{"n":2,"title":"Two","performer":"","start":600000},{"n":3,"title":"Three","performer":"","start":1200000}]"#;
    let recs = vec![
        rec("w", &[("path", s("/Finisterre/XXV/XXV.flac")), ("mime", s("audio/flac")), ("file.kind", s("music")), ("audio.albumkey", s("K")), ("duration", AttrValue::Int(2400))], &["cap"]),
        rec("c", &[("path", s("/Finisterre/XXV/XXV.cue")), ("mime", s("application/x-cue")), ("cue.title", s("XXV")), ("cue.performer", s("Finisterre")), ("cue.tracks", s(tracks))], &["cuecap"]),
        rec("i", &[("path", s("/Finisterre/XXV/cover.jpg")), ("mime", s("image/jpeg")), ("block:thumb", AttrValue::Int(1))], &["full", "thumb"]),
        // Another album's track in the same folder is not this album.
        rec("o", &[("path", s("/Finisterre/XXV/other.flac")), ("mime", s("audio/flac")), ("audio.albumkey", s("OTHER")), ("audio.album", s("Else"))], &["ocap"]),
    ];
    let a = album_of_records(&recs, "K").expect("the album");
    assert_eq!(a.group, "K");
    assert_eq!(a.tracks.len(), 3);
    assert_eq!(a.tracks[1].id, "w#2");
    assert_eq!(a.cover.as_ref().map(|c| c.thumb.as_str()), Some("thumb"));
    assert!(album_of_records(&recs, "NONE").is_none());
}

#[test]
fn folder_scans_skip_root_level_tracks() {
    use vork_music_core::folder_scans;
    let recs = vec![
        rec("a", &[("path", s("/loose.flac")), ("audio.albumkey", s("K"))], &["c1"]),
        rec("b", &[("path", s("bare.flac")), ("audio.albumkey", s("K"))], &["c2"]),
        rec("c", &[("path", s("/Artist/Album/01 - x.flac")), ("audio.albumkey", s("K"))], &["c3"]),
        rec("d", &[("path", s("/Artist/Album/02 - y.flac")), ("audio.albumkey", s("K"))], &["c4"]),
    ];
    // A track at the library's root has no folder of its own: scanning "" would read the whole library.
    assert_eq!(folder_scans(&recs), vec![("music".to_string(), "/Artist/Album".to_string())]);
}

#[test]
fn folder_scan_keeps_only_the_folders_own_files() {
    use vork_music_core::in_folder;
    let r = |p: &str| rec("x", &[("path", s(p))], &["c"]);
    assert!(in_folder(&r("/A/B/cover.jpg"), "/A/B"));
    assert!(!in_folder(&r("/A/B/Live/cover.jpg"), "/A/B"), "a subfolder is another album's");
    assert!(!in_folder(&r("/A/Bx/cover.jpg"), "/A/B"));
}

/// I1: the album screen lists every track of an album merged by `audio.albumkey`,
/// even where vork-music's own `album_key` (trimmed, lowercased) would split it.
#[test]
fn album_merged_by_albumkey_lists_all_its_tracks() {
    let track = |id: &str, path: &str, artist: &str, album: &str, n: i64| {
        rec(
            id,
            &[
                ("path", s(path)),
                ("mime", s("audio/flac")),
                ("file.kind", s("music")),
                ("audio.albumkey", s("K")),
                ("audio.albumartist", s(artist)),
                ("audio.album", s(album)),
                ("audio.title", s(id)),
                ("audio.track", AttrValue::Int(n)),
            ],
            &[id],
        )
    };
    let recs = vec![
        track("two", "/Bjork/Debut/02.flac", "Bjork", "Debut", 2),
        track("one", "/Björk/Debut/01.flac", "Björk", "Debut", 1),
        track("three", "/The Beatles/Debut/03.flac", "The Beatles", "Debut", 3),
        track("four", "/Beatles/Debut (1993)/04.flac", "Beatles", "Debut (1993)", 4),
    ];
    let a = album_of_records(&recs, "K").expect("the album");
    let ids: Vec<&str> = a.tracks.iter().map(|t| t.id.as_str()).collect();
    assert_eq!(ids, vec!["one", "two", "three", "four"], "every track carrying K, in play order");
    assert_eq!(a.group, "K");
}
