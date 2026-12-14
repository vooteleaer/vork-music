//! Requests for the live views of music (ADR-0041): which records and groups
//! each screen asks the daemon for, built from the derived keys (`file.kind`,
//! `audio.albumkey`, `sort.artist`, `sort.title`, `find`, `file.*`).

use crate::Library;
use libvork::{GroupOpView, GroupRow, Request, Response, ViewOp, ViewRow, WindowSpec};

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

/// Audio files, by what the extractor of any version gives them.
const FILE_TERMS: &[&str] = &["has:path", "mime^=audio/"];

/// The terms finding an image saved as the cover of the album `album` by
/// `artist` (`cover.album` = [`crate::album_key`]).
pub fn cover_terms(artist: &str, album: &str) -> Vec<String> {
    vec![quoted("cover.album", &crate::album_key(artist, album))]
}

/// The terms reading the pictures in `folder` (and the folders below it: the
/// caller keeps the folder's own). Pictures only: a flat library's audio
/// all lies under one folder, and would be read whole.
pub fn folder_cover_terms(folder: &str) -> Vec<String> {
    vec![quoted("path^", &format!("{folder}/")), "mime^=image/".to_string()]
}

/// As [`folder_cover_terms`], with the cue sheets too (an album read cuts a
/// whole-album file into its parts).
pub fn folder_album_terms(folder: &str) -> Vec<String> {
    vec![quoted("path^", &format!("{folder}/")), format!("mime^=image/ | {}", quoted("mime", "application/x-cue"))]
}

/// A row view the app opens.
#[derive(Debug, Clone, PartialEq)]
pub enum Spec {
    /// Every song by title, optionally narrowed by a search and to the starred ones.
    Songs { search: String, starred: bool },
    /// The music filter alone, for a count (a window of length 0).
    Library,
    /// Every audio file with a path, derived keys or not, for a count: a
    /// library whose owner's extractor is older has these but no music
    /// (Review Focus 1).
    Files,
    /// The [`Spec::Files`] that carry derived keys (`file.kind`, music or
    /// not), for a count: files less these are the unsorted ones.
    Kinded,
    /// One album's tracks (`audio.albumkey`), for a count: its version moves
    /// on any change to them (an open album screen reads itself again).
    Album { group: String },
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
        Spec::Songs { search, starred } => {
            let mut extra = search_terms(search);
            if *starred {
                extra.push("favorite=true".to_string());
            }
            (terms_with(extra), len)
        }
        Spec::Library => (terms_with(vec![]), 0),
        Spec::Files => (strings(FILE_TERMS), 0),
        Spec::Kinded => {
            let mut t = strings(FILE_TERMS);
            t.push("has:file.kind".to_string());
            (t, 0)
        }
        Spec::Album { group } => (terms_with(vec![quoted("audio.albumkey", group)]), 0),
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

/// A window of a row view.
#[derive(Debug, Clone, PartialEq)]
pub struct Page {
    pub view: u64,
    pub version: u64,
    pub total: u64,
    pub start: u64,
    pub rows: Vec<ViewRow>,
}

/// What a wait on a row view answers.
#[derive(Debug, Clone, PartialEq)]
pub enum Wait {
    /// The view moved on (or timed out: same version, no ops).
    Ops { version: u64, total: u64, ops: Vec<ViewOp> },
    /// Too much changed: the window, read again.
    Reset(Page),
}

/// A window of a group view.
#[derive(Debug, Clone, PartialEq)]
pub struct Groups {
    pub view: u64,
    pub version: u64,
    pub total: u64,
    pub start: u64,
    pub groups: Vec<GroupRow>,
}

/// What a wait on a group view answers.
#[derive(Debug, Clone, PartialEq)]
pub enum GroupWait {
    Ops { version: u64, total: u64, ops: Vec<GroupOpView> },
    Reset(Groups),
}

fn window(pos: u64, len: u64) -> WindowSpec {
    WindowSpec::Start { pos, len }
}

fn page(r: Response) -> Result<Page, String> {
    match r {
        Response::View { view, version, total, start, rows } => Ok(Page { view, version, total, start, rows }),
        _ => Err("unexpected answer".into()),
    }
}

fn groups(r: Response) -> Result<Groups, String> {
    match r {
        Response::Groups { view, version, total, start, groups } => Ok(Groups { view, version, total, start, groups }),
        _ => Err("unexpected answer".into()),
    }
}

impl Library {
    /// A call on a connection of its own (a wait blocks its connection).
    fn call_alone(&self, req: Request) -> Result<Response, String> {
        let mut c = self.client()?;
        match self.rt.block_on(c.call(req)).map_err(|e| e.to_string())? {
            Response::Error { message } => Err(message),
            r => Ok(r),
        }
    }

    /// Opens a row view (ADR-0041) and reads its window. Views live in the
    /// daemon: close it with [`Library::view_close`].
    pub fn view_open(&self, libraries: &[String], spec: &Spec, pos: u64, len: u64) -> Result<Page, String> {
        page(self.request(view_request(libraries, spec, pos, len))?)
    }

    pub fn view_read(&self, view: u64, pos: u64, len: u64) -> Result<Page, String> {
        page(self.request(Request::ViewRead { view, window: window(pos, len) })?)
    }

    /// Waits up to `timeout` for the view to pass `version`.
    pub fn view_wait(&self, view: u64, version: u64, pos: u64, len: u64, timeout: std::time::Duration) -> Result<Wait, String> {
        let req = Request::ViewWait { view, version, window: window(pos, len), timeout_ms: timeout.as_millis() as u64 };
        match self.call_alone(req)? {
            Response::ViewChanged { version, total, ops: Some(ops) } => Ok(Wait::Ops { version, total, ops }),
            Response::ViewChanged { ops: None, .. } => Ok(Wait::Reset(self.view_read(view, pos, len)?)),
            _ => Err("unexpected answer".into()),
        }
    }

    pub fn view_close(&self, view: u64) {
        let _ = self.request(Request::ViewClose { view });
    }

    /// Opens a group view and reads its window.
    pub fn group_open(&self, libraries: &[String], spec: &GroupSpec, pos: u64, len: u64) -> Result<Groups, String> {
        groups(self.request(group_request(libraries, spec, pos, len))?)
    }

    pub fn group_read(&self, view: u64, pos: u64, len: u64) -> Result<Groups, String> {
        groups(self.request(Request::GroupRead { view, window: window(pos, len) })?)
    }

    pub fn group_wait(&self, view: u64, version: u64, pos: u64, len: u64, timeout: std::time::Duration) -> Result<GroupWait, String> {
        let req = Request::GroupWait { view, version, window: window(pos, len), timeout_ms: timeout.as_millis() as u64 };
        match self.call_alone(req)? {
            Response::GroupsChanged { version, total, ops: Some(ops) } => Ok(GroupWait::Ops { version, total, ops }),
            Response::GroupsChanged { ops: None, .. } => Ok(GroupWait::Reset(self.group_read(view, pos, len)?)),
            _ => Err("unexpected answer".into()),
        }
    }

    pub fn group_close(&self, view: u64) {
        let _ = self.request(Request::GroupClose { view });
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

        let Request::ViewOpen { terms, order, blocks, window, .. } = view_request(&libs(), &Spec::Songs { search: "bohemian rh".into(), starred: false }, 5, 200) else { panic!() };
        assert_eq!(terms, vec!["file.kind=music", "find^=bohemian", "find^=rh"]);
        assert_eq!(order, vec!["sort.title", "file.artist"]);
        assert!(blocks);
        assert_eq!(window, WindowSpec::Start { pos: 5, len: 200 });

        let Request::ViewOpen { window, .. } = view_request(&libs(), &Spec::Library, 3, 50) else { panic!() };
        assert_eq!(window, WindowSpec::Start { pos: 3, len: 0 });

        let Request::ViewOpen { terms, .. } = view_request(&libs(), &Spec::Songs { search: "x love".into(), starred: true }, 0, 200) else { panic!() };
        assert_eq!(terms, vec!["file.kind=music", "find^=love", "favorite=true"]);
    }

    /// Review Focus 1: a library's audio files with a path, whether or not they carry derived keys.
    #[test]
    fn library_counts_include_unsorted_audio() {
        let Request::ViewOpen { terms, window, .. } = view_request(&libs(), &Spec::Files, 0, 200) else { panic!() };
        assert_eq!(terms, vec!["has:path", "mime^=audio/"]);
        assert!(!terms.iter().any(|t| t.starts_with("file.kind")), "files without derived keys count too");
        assert_eq!(window, WindowSpec::Start { pos: 0, len: 0 });
    }

    /// Review Focus 1: audio files without derived keys are the files less those with a `file.kind`,
    /// so a library of audiobooks with current keys has none unsorted.
    #[test]
    fn unsorted_audio_is_files_less_kinded() {
        let terms = |spec: &Spec| match view_request(&libs(), spec, 0, 200) {
            Request::ViewOpen { terms, window, .. } => {
                assert_eq!(window, WindowSpec::Start { pos: 0, len: 0 });
                terms
            }
            _ => panic!(),
        };
        let files = terms(&Spec::Files);
        let kinded = terms(&Spec::Kinded);
        assert_eq!(kinded[..files.len()], files[..], "the same audio filter");
        assert_eq!(kinded[files.len()..], ["has:file.kind".to_string()]);
    }

    /// Review Focus 4: an open album follows its tracks (any change, not just its representative's).
    #[test]
    fn album_count_view_follows_its_tracks() {
        let Request::ViewOpen { terms, window, .. } = view_request(&libs(), &Spec::Album { group: "a\u{1f}b\u{1f}2019".into() }, 0, 200) else { panic!() };
        assert_eq!(terms, vec!["file.kind=music".to_string(), "audio.albumkey=\"a\u{1f}b\u{1f}2019\"".to_string()]);
        assert_eq!(window, WindowSpec::Start { pos: 0, len: 0 });
    }

    /// I2: a folder scan never reads the folder's audio (a flat library would come whole).
    #[test]
    fn folder_scans_read_only_pictures_and_cue_sheets() {
        assert_eq!(folder_cover_terms("/Music"), vec!["path^=\"/Music/\"".to_string(), "mime^=image/".to_string()]);
        assert_eq!(
            folder_album_terms("/Music"),
            vec!["path^=\"/Music/\"".to_string(), "mime^=image/ | mime=\"application/x-cue\"".to_string()]
        );
    }

    #[test]
    fn album_cover_terms() {
        assert_eq!(cover_terms("X", "Y"), vec!["cover.album=\"ce3890a816f5237a17aa\"".to_string()]);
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
