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
