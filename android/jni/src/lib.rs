//! vØrk Music for Android: the music core to Kotlin through JNI
//! (`org.vork.music.Core`), answers as JSON (Kotlin parses them with
//! org.json).
//!
//! vorkd's socket is in the vØrk storage app's files, out of this app's reach:
//! every connection comes from the vØrk storage app's access service, asked
//! through `org.vork.music.Vork.connect()` (a descriptor, or -1).
#![cfg(unix)]

use std::cell::RefCell;
use std::collections::HashMap;
use std::os::fd::FromRawFd;
use std::sync::OnceLock;

use jni::objects::{GlobalRef, JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jlong, jstring, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use libvork::{AttrValue, GroupOpView, GroupRow, ViewOp, ViewRow};
use vork_music_core::views::{GroupSpec, GroupWait, Groups, Page, Spec, Wait};
use vork_music_core::{Album, Library, Track};
use serde_json::{json, Value};

static VM: OnceLock<(JavaVM, GlobalRef)> = OnceLock::new();

thread_local! {
    /// A core per thread (each with its own small runtime).
    static LIB: RefCell<Option<Library>> = const { RefCell::new(None) };
}

fn connect() -> Result<std::os::unix::net::UnixStream, String> {
    let (vm, class) = VM.get().ok_or("not set up")?;
    let mut env = vm.attach_current_thread().map_err(|e| e.to_string())?;
    let class: &JClass = class.as_obj().into();
    let fd = env.call_static_method(class, "connect", "()I", &[]).and_then(|v| v.i()).map_err(|e| e.to_string())?;
    if fd < 0 {
        return Err("vØrk storage hasn't let this app in, or isn't running".into());
    }
    // SAFETY: the descriptor was detached from its ParcelFileDescriptor for us.
    Ok(unsafe { std::os::unix::net::UnixStream::from_raw_fd(fd) })
}

fn with<T>(f: impl FnOnce(&Library) -> T) -> T {
    LIB.with(|l| {
        let mut l = l.borrow_mut();
        f(l.get_or_insert_with(|| Library::with_connector(Box::new(connect))))
    })
}

fn arg(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(Into::into).unwrap_or_default()
}

fn out(env: &mut JNIEnv, s: impl Into<String>) -> jstring {
    env.new_string(s.into()).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

fn track_json(t: &Track) -> Value {
    json!({
        "ns": t.ns, "id": t.id, "title": t.title, "artist": t.artist, "album": t.album,
        "albumartist": t.albumartist, "track": t.track, "disc": t.disc, "year": t.year,
        "genre": t.genre, "duration": t.duration, "cap": t.cap, "mime": t.mime, "favorite": t.favorite,
        "clipStart": t.start_ms, "clipEnd": t.end_ms,
    })
}

fn album_json(a: &Album) -> Value {
    json!({
        "key": a.key, "group": a.group, "name": a.name, "artist": a.artist, "year": a.year,
        "cover": a.cover.as_ref().map(|c| json!({ "ns": c.ns, "thumb": c.thumb, "full": c.full })),
        "artistCover": a.artist_cover.as_ref().map(|c| json!({ "ns": c.ns, "thumb": c.thumb, "full": c.full })),
        "tracks": a.tracks.iter().map(track_json).collect::<Vec<_>>(),
    })
}

fn list(env: &mut JNIEnv, s: &JString) -> Vec<String> {
    serde_json::from_str(&arg(env, s)).unwrap_or_default()
}

fn base64(bytes: &[u8]) -> String {
    const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut s = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for c in bytes.chunks(3) {
        let n = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
        s.push(T[(n >> 18) as usize & 63] as char);
        s.push(T[(n >> 12) as usize & 63] as char);
        s.push(if c.len() > 1 { T[(n >> 6) as usize & 63] as char } else { '=' });
        s.push(if c.len() > 2 { T[n as usize & 63] as char } else { '=' });
    }
    s
}

fn attr_json(v: &AttrValue) -> Value {
    match v {
        AttrValue::Null => Value::Null,
        AttrValue::Bool(b) => json!(b),
        AttrValue::Int(i) => json!(i),
        AttrValue::Float(f) => json!(f),
        AttrValue::Str(s) => json!(s),
        AttrValue::Bytes(b) => json!(base64(b)),
        AttrValue::List(l) => Value::Array(l.iter().map(attr_json).collect()),
    }
}

/// A row of a view: `{library, id, key (base64), attrs, blocks}`.
fn row_json(r: &ViewRow) -> Value {
    let attrs: serde_json::Map<String, Value> = r.record.attrs.iter().map(|(k, v)| (k.clone(), attr_json(v))).collect();
    json!({ "library": r.library, "id": r.record.id, "key": base64(&r.key), "attrs": attrs, "blocks": r.record.blocks })
}

fn group_json(g: &GroupRow) -> Value {
    json!({ "value": g.value, "count": g.count, "first": row_json(&g.first) })
}

fn page_json(p: &Page) -> Value {
    json!({ "view": p.view, "version": p.version, "total": p.total, "start": p.start, "rows": p.rows.iter().map(row_json).collect::<Vec<_>>() })
}

fn groups_json(g: &Groups) -> Value {
    json!({ "view": g.view, "version": g.version, "total": g.total, "start": g.start, "groups": g.groups.iter().map(group_json).collect::<Vec<_>>() })
}

/// A row view's spec as Kotlin gives it: `{"songs": "<search>"}` or `{"library": true}`.
fn spec_of(v: &Value) -> Result<Spec, String> {
    if let Some(search) = v["songs"].as_str() {
        Ok(Spec::Songs { search: search.to_string() })
    } else if v["library"].as_bool() == Some(true) {
        Ok(Spec::Library)
    } else {
        Err("unknown view spec".into())
    }
}

/// A group view's spec: `{"albums": q}`, `{"artists": q}` or `{"artistAlbums": "<sort.artist>"}`.
fn group_spec_of(v: &Value) -> Result<GroupSpec, String> {
    if let Some(search) = v["albums"].as_str() {
        Ok(GroupSpec::Albums { search: search.to_string() })
    } else if let Some(search) = v["artists"].as_str() {
        Ok(GroupSpec::Artists { search: search.to_string() })
    } else if let Some(artist) = v["artistAlbums"].as_str() {
        Ok(GroupSpec::ArtistAlbums { artist: artist.to_string() })
    } else {
        Err("unknown group spec".into())
    }
}

fn wait_json(w: Result<Wait, String>) -> Value {
    match w {
        Ok(Wait::Ops { version, total, ops }) => {
            let ops: Vec<Value> = ops
                .iter()
                .map(|o| match o {
                    ViewOp::Insert { pos, row } => json!({ "op": "insert", "pos": pos, "row": row.as_ref().map(row_json) }),
                    ViewOp::Remove { pos } => json!({ "op": "remove", "pos": pos, "row": null }),
                    ViewOp::Update { pos, row } => json!({ "op": "update", "pos": pos, "row": row.as_ref().map(row_json) }),
                })
                .collect();
            json!({ "version": version, "total": total, "ops": ops })
        }
        Ok(Wait::Reset(p)) => json!({ "reset": page_json(&p) }),
        Err(e) => json!({ "error": e }),
    }
}

fn group_wait_json(w: Result<GroupWait, String>) -> Value {
    match w {
        Ok(GroupWait::Ops { version, total, ops }) => {
            let ops: Vec<Value> = ops
                .iter()
                .map(|o| match o {
                    GroupOpView::Upsert { pos, group } => json!({ "op": "upsert", "pos": pos, "group": group_json(group) }),
                    GroupOpView::Remove { pos } => json!({ "op": "remove", "pos": pos, "group": null }),
                })
                .collect();
            json!({ "version": version, "total": total, "ops": ops })
        }
        Ok(GroupWait::Reset(g)) => json!({ "reset": groups_json(&g) }),
        Err(e) => json!({ "error": e }),
    }
}

fn cover_json(c: &vork_music_core::Cover) -> Value {
    json!({ "ns": c.ns, "thumb": c.thumb, "full": c.full })
}

/// Opens a row view (ADR-0041) on `libraries` (a JSON array) and reads rows
/// `pos .. pos + len`: `{view, version, total, start, rows}`, or `{"error"}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_viewOpen<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>, spec: JString<'l>, pos: jlong, len: jlong) -> jstring {
    let libraries = list(&mut env, &libraries);
    let spec: Value = serde_json::from_str(&arg(&mut env, &spec)).unwrap_or_default();
    let r = match spec_of(&spec) {
        Ok(s) => with(|l| l.view_open(&libraries, &s, pos.max(0) as u64, len.max(0) as u64)).map(|p| page_json(&p)),
        Err(e) => Err(e),
    };
    out(&mut env, r.unwrap_or_else(|e| json!({ "error": e })).to_string())
}

/// Rows `pos .. pos + len` of row view `view`, as `viewOpen` answers.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_viewRead<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, view: jlong, pos: jlong, len: jlong) -> jstring {
    let r = with(|l| l.view_read(view as u64, pos.max(0) as u64, len.max(0) as u64)).map(|p| page_json(&p));
    out(&mut env, r.unwrap_or_else(|e| json!({ "error": e })).to_string())
}

/// Waits up to `timeout_ms` for row view `view` to pass `version`: `{version, total, ops}`, `{reset: page}` or `{"error"}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_viewWait<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, view: jlong, version: jlong, pos: jlong, len: jlong, timeout_ms: jlong) -> jstring {
    let r = with(|l| l.view_wait(view as u64, version.max(0) as u64, pos.max(0) as u64, len.max(0) as u64, std::time::Duration::from_millis(timeout_ms.max(0) as u64)));
    out(&mut env, wait_json(r).to_string())
}

/// Lets row view `view` go.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_viewClose<'l>(_: JNIEnv<'l>, _: JClass<'l>, view: jlong) {
    with(|l| l.view_close(view as u64));
}

/// Opens a group view and reads groups `pos .. pos + len`: `{view, version, total, start, groups}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_groupOpen<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>, spec: JString<'l>, pos: jlong, len: jlong) -> jstring {
    let libraries = list(&mut env, &libraries);
    let spec: Value = serde_json::from_str(&arg(&mut env, &spec)).unwrap_or_default();
    let r = match group_spec_of(&spec) {
        Ok(s) => with(|l| l.group_open(&libraries, &s, pos.max(0) as u64, len.max(0) as u64)).map(|g| groups_json(&g)),
        Err(e) => Err(e),
    };
    out(&mut env, r.unwrap_or_else(|e| json!({ "error": e })).to_string())
}

#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_groupRead<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, view: jlong, pos: jlong, len: jlong) -> jstring {
    let r = with(|l| l.group_read(view as u64, pos.max(0) as u64, len.max(0) as u64)).map(|g| groups_json(&g));
    out(&mut env, r.unwrap_or_else(|e| json!({ "error": e })).to_string())
}

#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_groupWait<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, view: jlong, version: jlong, pos: jlong, len: jlong, timeout_ms: jlong) -> jstring {
    let r = with(|l| l.group_wait(view as u64, version.max(0) as u64, pos.max(0) as u64, len.max(0) as u64, std::time::Duration::from_millis(timeout_ms.max(0) as u64)));
    out(&mut env, group_wait_json(r).to_string())
}

#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_groupClose<'l>(_: JNIEnv<'l>, _: JClass<'l>, view: jlong) {
    with(|l| l.group_close(view as u64));
}

/// The album whose tracks carry `audio.albumkey` `key` in `libraries` (a JSON
/// array), as `albums` gives an album plus its `group`; `null` when there is none.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_album<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>, key: JString<'l>) -> jstring {
    let libraries = list(&mut env, &libraries);
    let key = arg(&mut env, &key);
    let r = match with(|l| l.album(&libraries, &key)) {
        Ok(Some(a)) => album_json(&a),
        Ok(None) => Value::Null,
        Err(e) => json!({ "error": e }),
    };
    out(&mut env, r.to_string())
}

/// The best cover image in `folder` of library `ns` (`names` a JSON array, best first): `{ns, thumb, full}` or `null`.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_folderCover<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, ns: JString<'l>, folder: JString<'l>, names: JString<'l>) -> jstring {
    let (ns, folder) = (arg(&mut env, &ns), arg(&mut env, &folder));
    let names = list(&mut env, &names);
    let names: Vec<&str> = names.iter().map(String::as_str).collect();
    let r = with(|l| l.folder_cover(&ns, &folder, &names)).map(|c| cover_json(&c)).unwrap_or(Value::Null);
    out(&mut env, r.to_string())
}

/// Called once: the class whose static `connect()` gives connections.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_init<'l>(env: JNIEnv<'l>, _: JClass<'l>, vork: JClass<'l>) {
    if VM.get().is_some() {
        return;
    }
    if let (Ok(vm), Ok(class)) = (env.get_java_vm(), env.new_global_ref(vork)) {
        let _ = VM.set((vm, class));
    }
}

/// The libraries this app was let in to: `[{name, writable}]`, or `{"error"}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_libraries<'l>(mut env: JNIEnv<'l>, _: JClass<'l>) -> jstring {
    let r = with(|l| match l.libraries() {
        Ok(names) => Value::Array(names.iter().map(|n| json!({ "name": n, "writable": l.writable(n) })).collect()),
        Err(e) => json!({ "error": e }),
    });
    out(&mut env, r.to_string())
}

/// The albums of library `ns` (each with its tracks and cover), or `{"error"}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_albums<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, ns: JString<'l>) -> jstring {
    let ns = arg(&mut env, &ns);
    let r = with(|l| match l.records(&ns) {
        Ok(recs) => Value::Array(vork_music_core::albums_of(&recs).iter().map(album_json).collect()),
        Err(e) => json!({ "error": e }),
    });
    out(&mut env, r.to_string())
}

/// Bytes `offset..offset + len` of `cap` in `ns` (fewer at its end, empty
/// past it), or null if they couldn't be had within `waitMs`.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_readRange<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, ns: JString<'l>, cap: JString<'l>, offset: jlong, len: jlong, wait_ms: jlong) -> jbyteArray {
    let (ns, cap) = (arg(&mut env, &ns), arg(&mut env, &cap));
    match with(|l| l.read_range(&ns, &cap, offset.max(0) as u64, len.max(0) as u64, wait_ms.max(0) as u64)) {
        Ok(data) => env.byte_array_from_slice(&data).map(JByteArray::into_raw).unwrap_or(std::ptr::null_mut()),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Block `cap` of a record in `ns` if at most `max` bytes, else null.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_read<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, ns: JString<'l>, cap: JString<'l>, max: jlong) -> jbyteArray {
    let (ns, cap) = (arg(&mut env, &ns), arg(&mut env, &cap));
    match with(|l| l.read(&ns, &cap, max.max(0) as u64)) {
        Some(data) => env.byte_array_from_slice(&data).map(JByteArray::into_raw).unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// Stars a track, or not: "" when fine, else the error.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_setFavorite<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, ns: JString<'l>, id: JString<'l>, on: jboolean) -> jstring {
    let (ns, id) = (arg(&mut env, &ns), arg(&mut env, &id));
    let r = with(|l| l.set_favorite(&ns, &id, on == JNI_TRUE));
    out(&mut env, r.err().unwrap_or_default())
}

/// Each library's change count (`libraries` a JSON array): `{name: count}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_changeCounts<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>) -> jstring {
    let libraries: Vec<String> = serde_json::from_str(&arg(&mut env, &libraries)).unwrap_or_default();
    let r = with(|l| json!(l.change_counts(&libraries)));
    out(&mut env, r.to_string())
}

/// Where the core's own panics are written (ADR-0036): `dir`, each report
/// starting with `header`; the app sends them to vØrk storage at its next start.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_crashDir<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, dir: JString<'l>, header: JString<'l>) {
    let (dir, header) = (arg(&mut env, &dir), arg(&mut env, &header));
    let previous = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        previous(info);
        let ms = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0);
        let thread = std::thread::current().name().unwrap_or("unnamed").to_string();
        let text = format!("{header}Panic in the music core, thread '{thread}': {info}\n\n--- backtrace ---\n{}", std::backtrace::Backtrace::force_capture());
        let part = format!("{dir}/.{ms}-app_panic.txt.part");
        if std::fs::write(&part, text).is_ok() {
            let _ = std::fs::rename(&part, format!("{dir}/{ms}-app_panic.txt"));
        }
    }));
}

/// A crash or trouble report to vØrk storage (storage ADR-0036): whether it took it.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_crashReport<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, kind: JString<'l>, source: JString<'l>, text: JString<'l>) -> jboolean {
    let (kind, source, text) = (arg(&mut env, &kind), arg(&mut env, &source), arg(&mut env, &text));
    with(|l| l.crash_report(&kind, &source, &text).is_ok()) as jboolean
}

/// Waits until a library in `known` (`{name: count}`) changes, for at most
/// `timeout_ms`: `{"changed", "known"}`, the counts brought up to date.
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_waitChange<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, known: JString<'l>, timeout_ms: jlong) -> jstring {
    let mut known: HashMap<String, u64> = serde_json::from_str(&arg(&mut env, &known)).unwrap_or_default();
    let changed = with(|l| l.wait_change(&mut known, std::time::Duration::from_millis(timeout_ms.max(0) as u64)));
    out(&mut env, json!({ "changed": changed, "known": known }).to_string())
}

/// Keeps libvork's query cache in `path` (the app's cache folder), so the
/// next start asks vorkd only what changed since (ADR-0040).
#[no_mangle]
pub extern "system" fn Java_org_vork_music_Core_keepQueryCache<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, path: JString<'l>) {
    if let Ok(path) = env.get_string(&path) {
        libvork::keep_query_cache(std::path::PathBuf::from(String::from(path)));
    }
}
