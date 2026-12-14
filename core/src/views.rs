//! Requests for the live views of music (ADR-0041): which records and groups
//! each screen asks the daemon for, built from the derived keys (`file.kind`,
//! `audio.albumkey`, `sort.artist`, `sort.title`, `find`, `file.*`).

use libvork::{Request, WindowSpec};

/// Music records only (derived keys v1); audiobooks are not Music's.
pub const MUSIC_FILTER: &str = "file.kind=music";
/// Songs by title, then artist.
const SONG_ORDER: &[&str] = &["sort.title", "file.artist"];
/// What a song or an album's representative row carries.
const ROW_KEYS: &[&str] = &[
    "file.title", "file.artist", "file.album", "file.year", "file.track", "file.disc", "audio.*", "duration", "mime", "path", "favorite", "block:cover", "block:artist",
];
/// What a group's representative row carries.
const GROUP_KEYS: &[&str] = &["file.album", "file.artist", "file.year", "path", "block:cover", "block:artist"];

/// A row view the app opens.
#[derive(Debug, Clone, PartialEq)]
pub enum Spec {
    /// Every song by title, optionally narrowed by a search.
    Songs { search: String },
    /// The music filter alone, for a count (a window of length 0).
    Library,
}

/// A group view the app opens.
#[derive(Debug, Clone, PartialEq)]
pub enum GroupSpec {
    Albums { search: String },
    Artists { search: String },
    /// One artist's albums; `artist` is the `sort.artist` value.
    ArtistAlbums { artist: String },
}

/// `find^=<word>` for each word of `q` (lowercased, all must match); words
/// shorter than 2 characters are dropped.
pub fn search_terms(q: &str) -> Vec<String> {
    q.split_whitespace().map(str::to_lowercase).filter(|w| w.chars().count() >= 2).map(|w| format!("find^={w}")).collect()
}

fn strings(v: &[&str]) -> Vec<String> {
    v.iter().map(|s| s.to_string()).collect()
}

/// `key="value"`: a quoted value stays a string (`2019` is not a number). A
/// value containing " | " is split by vorkd into alternatives: a known,
/// accepted limitation.
pub fn quoted(key: &str, value: &str) -> String {
    format!("{key}=\"{value}\"")
}

fn terms_with(extra: Vec<String>) -> Vec<String> {
    let mut terms = vec![MUSIC_FILTER.to_string()];
    terms.extend(extra);
    terms
}

/// The `ViewOpen` for `spec`.
pub fn view_request(libraries: &[String], spec: &Spec, pos: u64, len: u64) -> Request {
    let (terms, len) = match spec {
        Spec::Songs { search } => (terms_with(search_terms(search)), len),
        Spec::Library => (terms_with(vec![]), 0),
    };
    Request::ViewOpen {
        libraries: libraries.to_vec(),
        terms,
        order: strings(SONG_ORDER),
        keys: strings(ROW_KEYS),
        blocks: true,
        window: WindowSpec::Start { pos, len },
    }
}

/// The `GroupOpen` for `spec`.
pub fn group_request(libraries: &[String], spec: &GroupSpec, pos: u64, len: u64) -> Request {
    let (terms, key) = match spec {
        GroupSpec::Albums { search } => (terms_with(search_terms(search)), "audio.albumkey"),
        GroupSpec::Artists { search } => (terms_with(search_terms(search)), "sort.artist"),
        GroupSpec::ArtistAlbums { artist } => (terms_with(vec![quoted("sort.artist", artist)]), "audio.albumkey"),
    };
    Request::GroupOpen {
        libraries: libraries.to_vec(),
        terms,
        key: key.to_string(),
        bucket: "value".to_string(),
        order: vec![],
        desc: false,
        keys: strings(GROUP_KEYS),
        blocks: true,
        window: WindowSpec::Start { pos, len },
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use libvork::{Request, WindowSpec};

    fn libs() -> Vec<String> {
        vec!["music".to_string()]
    }

    #[test]
    fn requests_for_each_spec() {
        let Request::GroupOpen { libraries, terms, key, bucket, order, desc, keys, blocks, window } =
            group_request(&libs(), &GroupSpec::Albums { search: String::new() }, 0, 200)
        else {
            panic!()
        };
        assert_eq!(libraries, libs());
        assert_eq!(terms, vec!["file.kind=music"]);
        assert_eq!((key.as_str(), bucket.as_str(), desc, blocks), ("audio.albumkey", "value", false, true));
        assert!(order.is_empty());
        for k in ["file.album", "file.artist", "file.year", "path", "block:cover", "block:artist"] {
            assert!(keys.iter().any(|x| x == k), "{k}");
        }
        assert_eq!(window, WindowSpec::Start { pos: 0, len: 200 });

        let Request::GroupOpen { key, terms, .. } = group_request(&libs(), &GroupSpec::Artists { search: String::new() }, 0, 10) else { panic!() };
        assert_eq!((key.as_str(), terms), ("sort.artist", vec!["file.kind=music".to_string()]));

        let Request::GroupOpen { key, terms, .. } = group_request(&libs(), &GroupSpec::ArtistAlbums { artist: "queen".into() }, 0, 10) else { panic!() };
        assert_eq!(key, "audio.albumkey");
        assert_eq!(terms, vec!["file.kind=music".to_string(), "sort.artist=\"queen\"".to_string()]);

        let Request::ViewOpen { terms, order, blocks, window, .. } = view_request(&libs(), &Spec::Songs { search: "bohemian rh".into() }, 5, 200) else { panic!() };
        assert_eq!(terms, vec!["file.kind=music", "find^=bohemian", "find^=rh"]);
        assert_eq!(order, vec!["sort.title", "file.artist"]);
        assert!(blocks);
        assert_eq!(window, WindowSpec::Start { pos: 5, len: 200 });

        let Request::ViewOpen { window, .. } = view_request(&libs(), &Spec::Library, 3, 50) else { panic!() };
        assert_eq!(window, WindowSpec::Start { pos: 3, len: 0 });
    }

    #[test]
    fn search_terms_drop_short_words() {
        assert_eq!(search_terms(" A  Night "), vec!["find^=night"]);
    }

    #[test]
    fn quoted_values_survive() {
        let terms = |a: &str| match group_request(&libs(), &GroupSpec::ArtistAlbums { artist: a.into() }, 0, 10) {
            Request::GroupOpen { terms, .. } => terms,
            _ => panic!(),
        };
        assert_eq!(terms("2019")[1], "sort.artist=\"2019\"");
        // vorkd splits a term into alternatives on " | ", so such a name can't be
        // matched exactly: a known, accepted limitation. The value is kept verbatim.
        assert_eq!(terms("a | b")[1], "sort.artist=\"a | b\"");
    }
}
