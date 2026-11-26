//! Local transcription with transcribe.cpp (relay/src/core/providers/local.ts).
//!
//! Node loads the library through the `transcribe-cpp` koffi binding; here the same
//! prebuilt `libtranscribe` from `node_modules/@transcribe-cpp/<tuple>` (or
//! `TRANSCRIBE_LIBRARY`) is opened with `libloading`. The struct layouts are the
//! binding's generated ABI (header hash below) and are checked against the library's
//! own `transcribe_abi_struct_size` before any call.

use std::{
    ffi::{CStr, CString, c_char, c_int, c_void},
    path::{Path, PathBuf},
    sync::{
        Arc, OnceLock,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
    time::{Duration, Instant},
};

use serde_json::{Value, json};
use tokio::sync::Mutex;

use crate::{
    error::{RelayError, Result},
    js, log,
};

const HEADER_HASH: &str = "f99ad4169374b8f3";
const OK: c_int = 0;
const ERR_ABORTED: c_int = 13;
const ERR_OUTPUT_TRUNCATED: c_int = 18;
const ERR_OUTPUT_REPETITION: c_int = 19;
const ABI_MODEL_LOAD_PARAMS: c_int = 0;
const ABI_SESSION_PARAMS: c_int = 1;
const ABI_RUN_PARAMS: c_int = 2;
const MODEL_LOAD_PARAMS_SIZE: usize = 32;
const SESSION_PARAMS_SIZE: usize = 24;
const RUN_PARAMS_SIZE: usize = 104;
const LABEL: &str = "Local (Qwen3-ASR no homelab)";

type AbortCb = extern "C" fn(*mut c_void) -> bool;
type LogCb = extern "C" fn(c_int, *const c_char, *mut c_void);

struct Lib {
    _lib: libloading::Library,
    status_string: unsafe extern "C" fn(c_int) -> *const c_char,
    abi_struct_size: unsafe extern "C" fn(c_int) -> u64,
    model_load_params_init: unsafe extern "C" fn(*mut c_void),
    model_load_file: unsafe extern "C" fn(*const c_char, *const c_void, *mut *mut c_void) -> c_int,
    model_free: unsafe extern "C" fn(*mut c_void),
    session_params_init: unsafe extern "C" fn(*mut c_void),
    session_init: unsafe extern "C" fn(*mut c_void, *const c_void, *mut *mut c_void) -> c_int,
    session_free: unsafe extern "C" fn(*mut c_void),
    run_params_init: unsafe extern "C" fn(*mut c_void),
    run: unsafe extern "C" fn(*mut c_void, *const f32, c_int, *const c_void) -> c_int,
    full_text: unsafe extern "C" fn(*mut c_void) -> *const c_char,
    set_abort_callback: unsafe extern "C" fn(*mut c_void, Option<AbortCb>, *mut c_void),
}

extern "C" fn quiet_log(_level: c_int, _msg: *const c_char, _ud: *mut c_void) {}

extern "C" fn abort_requested(ud: *mut c_void) -> bool {
    if ud.is_null() {
        return false;
    }
    // SAFETY: `ud` is the address of an `AtomicBool` owned by the `Arc` the running job holds
    // until after the callback is uninstalled (see `Model::transcribe`).
    unsafe { (*ud.cast::<AtomicBool>()).load(Ordering::Relaxed) }
}

/// 8-byte aligned, zeroed buffer for a C parameter struct.
struct Params(Vec<u64>);

impl Params {
    fn new(size: usize) -> Self {
        Self(vec![0; size.div_ceil(8)])
    }

    fn ptr(&mut self) -> *mut c_void {
        self.0.as_mut_ptr().cast()
    }

    fn put<T: Copy>(&mut self, offset: usize, value: T) {
        let bytes = self.0.len() * 8;
        assert!(
            offset + std::mem::size_of::<T>() <= bytes
                && offset.is_multiple_of(std::mem::align_of::<T>())
        );
        // SAFETY: bounds and alignment checked above; the buffer is plain bytes we own.
        unsafe {
            self.0
                .as_mut_ptr()
                .cast::<u8>()
                .add(offset)
                .cast::<T>()
                .write(value)
        }
    }
}

impl Lib {
    /// # Safety
    /// `path` must be a transcribe.cpp shared library matching `HEADER_HASH`; its symbols
    /// are bound with the prototypes from the binding's generated `ffi.js`.
    unsafe fn open(path: &Path) -> std::result::Result<Self, String> {
        // SAFETY: loading runs the library's initializers; it is the same library Node loads.
        let lib = unsafe { libloading::Library::new(path) }.map_err(|e| e.to_string())?;
        macro_rules! sym {
            ($name:literal) => {
                // SAFETY: the symbol type matches the C prototype documented in ffi.js.
                *unsafe { lib.get(concat!($name, "\0").as_bytes()) }
                    .map_err(|e: libloading::Error| e.to_string())?
            };
        }
        let init_backends: unsafe extern "C" fn(*const c_char) -> c_int =
            sym!("transcribe_init_backends");
        let init_default: unsafe extern "C" fn() -> c_int =
            sym!("transcribe_init_backends_default");
        let device_count: unsafe extern "C" fn() -> c_int = sym!("transcribe_device_count");
        let log_set: unsafe extern "C" fn(Option<LogCb>, *mut c_void) = sym!("transcribe_log_set");
        let me = Self {
            status_string: sym!("transcribe_status_string"),
            abi_struct_size: sym!("transcribe_abi_struct_size"),
            model_load_params_init: sym!("transcribe_model_load_params_init"),
            model_load_file: sym!("transcribe_model_load_file"),
            model_free: sym!("transcribe_model_free"),
            session_params_init: sym!("transcribe_session_params_init"),
            session_init: sym!("transcribe_session_init"),
            session_free: sym!("transcribe_session_free"),
            run_params_init: sym!("transcribe_run_params_init"),
            run: sym!("transcribe_run"),
            full_text: sym!("transcribe_full_text"),
            set_abort_callback: sym!("transcribe_set_abort_callback"),
            _lib: lib,
        };
        for (kind, size) in [
            (ABI_MODEL_LOAD_PARAMS, MODEL_LOAD_PARAMS_SIZE),
            (ABI_SESSION_PARAMS, SESSION_PARAMS_SIZE),
            (ABI_RUN_PARAMS, RUN_PARAMS_SIZE),
        ] {
            // SAFETY: pure query of the library's compiled struct size.
            let actual = unsafe { (me.abi_struct_size)(kind) };
            if actual != size as u64 {
                return Err(format!(
                    "ABI do transcribe.cpp diferente (struct {kind}: {actual} != {size})"
                ));
            }
        }
        let dir = CString::new(
            path.parent()
                .unwrap_or(Path::new("."))
                .as_os_str()
                .to_string_lossy()
                .as_bytes(),
        )
        .map_err(|e| e.to_string())?;
        // SAFETY: `quiet_log` has the C callback signature and never unwinds; `dir` outlives the call.
        unsafe {
            log_set(Some(quiet_log), std::ptr::null_mut());
            let mut st = init_backends(dir.as_ptr());
            if st != OK {
                st = init_default();
            }
            if st != OK || device_count() <= 0 {
                return Err(format!(
                    "transcribe_init_backends found no usable compute device in {}",
                    path.display()
                ));
            }
        }
        Ok(me)
    }

    fn status_text(&self, status: c_int) -> String {
        // SAFETY: returns a static NUL-terminated string (or null) for any status.
        let p = unsafe { (self.status_string)(status) };
        if p.is_null() {
            return String::new();
        }
        // SAFETY: non-null, NUL-terminated, owned by the library.
        unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned()
    }

    fn failure(&self, context: &str, status: c_int) -> String {
        format!("{context}: {} (status {status})", self.status_text(status))
    }
}

struct Model {
    lib: Arc<Lib>,
    handle: *mut c_void,
}

// SAFETY: transcribe.cpp models may be used from any thread provided calls are serialized;
// every use goes through the provider's mutex (one job at a time), like Node's model lock.
unsafe impl Send for Model {}

impl Drop for Model {
    fn drop(&mut self) {
        // SAFETY: `handle` came from `transcribe_model_load_file` and is freed exactly once.
        unsafe { (self.lib.model_free)(self.handle) }
    }
}

impl Model {
    fn load(lib: Arc<Lib>, path: &str) -> std::result::Result<Self, String> {
        let c_path = CString::new(path).map_err(|_| "path must not contain NUL".to_owned())?;
        let mut params = Params::new(MODEL_LOAD_PARAMS_SIZE);
        let mut out: *mut c_void = std::ptr::null_mut();
        // SAFETY: params is a correctly sized/aligned buffer initialised by the library itself.
        let st = unsafe {
            (lib.model_load_params_init)(params.ptr());
            (lib.model_load_file)(c_path.as_ptr(), params.ptr(), &mut out)
        };
        if st != OK {
            return Err(lib.failure(&format!("loading model {path}"), st));
        }
        if out.is_null() {
            return Err(format!("model load returned a null handle for {path}"));
        }
        Ok(Self { lib, handle: out })
    }

    fn transcribe(
        &mut self,
        pcm: &[f32],
        language: &str,
        terms: &[String],
        abort: &Arc<AtomicBool>,
    ) -> std::result::Result<String, String> {
        if pcm.is_empty() {
            return Err("PCM is empty".into());
        }
        let lib = Arc::clone(&self.lib);
        let mut sp = Params::new(SESSION_PARAMS_SIZE);
        let mut session: *mut c_void = std::ptr::null_mut();
        // SAFETY: buffer sized by the checked ABI; the model handle is live and exclusively ours.
        let st = unsafe {
            (lib.session_params_init)(sp.ptr());
            (lib.session_init)(self.handle, sp.ptr(), &mut session)
        };
        if st != OK {
            return Err(lib.failure("opening session", st));
        }
        if session.is_null() {
            return Err("session init returned a null handle".into());
        }
        struct Session<'a>(&'a Lib, *mut c_void);
        impl Drop for Session<'_> {
            fn drop(&mut self) {
                // SAFETY: uninstall the abort hook, then free the session exactly once.
                unsafe {
                    (self.0.set_abort_callback)(self.1, None, std::ptr::null_mut());
                    (self.0.session_free)(self.1);
                }
            }
        }
        let guard = Session(&lib, session);
        let language =
            CString::new(language).map_err(|_| "language must not contain NUL".to_owned())?;
        let terms: Vec<CString> = terms
            .iter()
            .map(|t| CString::new(t.as_str()))
            .collect::<std::result::Result<_, _>>()
            .map_err(|_| "vocabulary must not contain NUL".to_owned())?;
        let term_ptrs: Vec<*const c_char> = terms.iter().map(|t| t.as_ptr()).collect();
        let mut rp = Params::new(RUN_PARAMS_SIZE);
        // SAFETY: the library initialises defaults; we then set fields at the generated offsets.
        unsafe { (lib.run_params_init)(rp.ptr()) };
        rp.put::<c_int>(8, 0); // task: transcribe
        rp.put::<c_int>(12, 1); // timestamps: auto
        rp.put::<c_int>(16, 0); // pnc: default
        rp.put::<c_int>(20, 0); // itn: default
        rp.put::<c_int>(24, 0); // diarize: default
        rp.put::<*const c_char>(32, language.as_ptr());
        if !term_ptrs.is_empty() {
            rp.put::<*const *const c_char>(72, term_ptrs.as_ptr());
            rp.put::<i32>(80, i32::try_from(term_ptrs.len()).unwrap_or(i32::MAX));
        }
        let n = c_int::try_from(pcm.len()).map_err(|_| "audio too long".to_owned())?;
        // SAFETY: `abort` outlives the run (we hold the Arc); `pcm`, `language`, `terms` and
        // `term_ptrs` all outlive the synchronous `transcribe_run` call.
        let st = unsafe {
            (lib.set_abort_callback)(
                guard.1,
                Some(abort_requested),
                Arc::as_ptr(abort).cast_mut().cast(),
            );
            (lib.run)(guard.1, pcm.as_ptr(), n, rp.ptr())
        };
        match st {
            OK => {}
            ERR_ABORTED => return Err("run aborted".into()),
            ERR_OUTPUT_TRUNCATED => return Err("run output truncated".into()),
            ERR_OUTPUT_REPETITION => return Err("run stopped: output began repeating".into()),
            other => return Err(lib.failure("transcribe_run", other)),
        }
        // SAFETY: valid until the next run/free on this session, which happens after we copy it.
        let text = unsafe {
            let p = (lib.full_text)(guard.1);
            if p.is_null() {
                String::new()
            } else {
                CStr::from_ptr(p).to_string_lossy().into_owned()
            }
        };
        drop(guard);
        Ok(js::trim(&text).to_owned())
    }
}

/// Finds `libtranscribe` the way the binding does: `TRANSCRIBE_LIBRARY`, then the platform package.
pub fn resolve_library() -> std::result::Result<PathBuf, String> {
    if let Some(over) = std::env::var_os("TRANSCRIBE_LIBRARY").filter(|v| !v.is_empty()) {
        let p = PathBuf::from(&over);
        return if p.exists() {
            Ok(p)
        } else {
            Err(format!(
                "TRANSCRIBE_LIBRARY points at a missing file: {}",
                p.display()
            ))
        };
    }
    let name = if js::platform() == "darwin" {
        "libtranscribe.dylib"
    } else {
        "libtranscribe.so"
    };
    let base = match (js::platform(), js::arch()) {
        ("darwin", "arm64") => "darwin-arm64-metal",
        ("darwin", "x64") => "darwin-x64-cpu",
        ("linux", "x64") => "linux-x64-cpu-vulkan",
        ("linux", "arm64") => "linux-arm64-cpu-vulkan",
        _ => return Err("No transcribe.cpp native library found for this platform".into()),
    };
    let mut tuples = vec![base.to_owned()];
    if js::platform() == "linux" && js::arch() == "x64" {
        tuples.insert(0, "linux-x64-cuda".into());
    }
    let mut roots: Vec<PathBuf> = Vec::new();
    if let Some(dir) = std::env::var_os("DITA_RELAY_NODE_MODULES").filter(|v| !v.is_empty()) {
        roots.push(PathBuf::from(dir));
    }
    if let Ok(cwd) = std::env::current_dir() {
        roots.push(cwd.join("node_modules"));
    }
    if let Ok(exe) = std::env::current_exe() {
        for up in exe.ancestors().skip(1).take(5) {
            roots.push(up.join("node_modules"));
        }
    }
    for root in &roots {
        for tuple in &tuples {
            let dir = root.join("@transcribe-cpp").join(tuple);
            let lib = dir.join(name);
            if !lib.exists() {
                continue;
            }
            let contract = std::fs::read(dir.join("contract.json"))
                .ok()
                .and_then(|b| serde_json::from_slice::<Value>(&b).ok());
            match contract
                .as_ref()
                .and_then(|c| c.get("header_hash"))
                .and_then(Value::as_str)
            {
                Some(HEADER_HASH) => return Ok(lib),
                Some(other) => {
                    return Err(format!(
                        "provider @transcribe-cpp/{tuple} was built against header hash {other} but this relay expects {HEADER_HASH}"
                    ));
                }
                None => {
                    return Err(format!(
                        "provider @transcribe-cpp/{tuple} is missing a readable contract.json"
                    ));
                }
            }
        }
    }
    Err("No transcribe.cpp native library found: @transcribe-cpp is not installed (npm install --include=optional) or set TRANSCRIBE_LIBRARY".into())
}

static LIB: OnceLock<Arc<Lib>> = OnceLock::new();

fn library() -> std::result::Result<Arc<Lib>, String> {
    if let Some(lib) = LIB.get() {
        return Ok(Arc::clone(lib));
    }
    let path = resolve_library()?;
    // SAFETY: `resolve_library` only returns a platform package whose contract matches HEADER_HASH.
    let lib = Arc::new(unsafe { Lib::open(&path) }?);
    Ok(Arc::clone(LIB.get_or_init(|| lib)))
}

pub struct Local {
    model_path: Option<String>,
    model: Arc<Mutex<Option<Model>>>,
    idle_unload: Duration,
    generation: Arc<AtomicU64>,
}

fn access_error(path: &str, err: &std::io::Error) -> String {
    match err.kind() {
        std::io::ErrorKind::NotFound => {
            format!("ENOENT: no such file or directory, access '{path}'")
        }
        std::io::ErrorKind::PermissionDenied => {
            format!("EACCES: permission denied, access '{path}'")
        }
        _ => format!("{err}, access '{path}'"),
    }
}

impl Local {
    pub fn new(model_path: Option<String>) -> Self {
        Self {
            model_path: model_path.filter(|p| !p.is_empty()),
            model: Arc::new(Mutex::new(None)),
            idle_unload: Duration::from_secs(10 * 60),
            generation: Arc::new(AtomicU64::new(0)),
        }
    }

    pub async fn status(&self) -> Value {
        let status = |ok: bool, detail: String| json!({ "id": "local", "label": LABEL, "ok": ok, "detail": detail });
        let Some(path) = &self.model_path else {
            return status(false, "LOCAL_MODEL_PATH não configurado".into());
        };
        if let Err(e) = tokio::fs::metadata(path).await {
            return status(false, access_error(path, &e));
        }
        if let Err(e) = resolve_library() {
            return status(false, e);
        }
        let loaded = self.model.try_lock().map_or(true, |m| m.is_some());
        status(
            true,
            if loaded {
                "modelo carregado".into()
            } else {
                "modelo carrega no primeiro uso (~10 s)".into()
            },
        )
    }

    /// One job at a time (the GPU is shared), FIFO through the async mutex.
    pub async fn transcribe(
        &self,
        pcm16: &[u8],
        language: &str,
        terms: &[String],
    ) -> Result<String> {
        let Some(path) = self.model_path.clone() else {
            return Err(RelayError::new(
                "local_not_configured",
                "LOCAL_MODEL_PATH não configurado",
                503,
            ));
        };
        let mut slot = Arc::clone(&self.model).lock_owned().await;
        let abort = Arc::new(AtomicBool::new(false));
        /// Aborts the native run if the request goes away, and always re-arms the idle unload.
        struct Finish<'a>(&'a Local, Arc<AtomicBool>, bool);
        impl Drop for Finish<'_> {
            fn drop(&mut self) {
                if !self.2 {
                    self.1.store(true, Ordering::Relaxed);
                }
                self.0.schedule_unload();
            }
        }
        let mut finish = Finish(self, Arc::clone(&abort), false);
        let pcm = crate::audio::pcm16_to_f32(pcm16);
        let language = language.to_owned();
        let terms: Vec<String> = terms.iter().take(64).cloned().collect();
        let job = tokio::task::spawn_blocking(move || {
            if slot.is_none() {
                let started = Instant::now();
                let model = library().and_then(|lib| Model::load(lib, &path));
                match model {
                    Ok(m) => {
                        log::info(
                            "modelo local carregado",
                            Some(json!({ "ms": started.elapsed().as_millis() as u64 })),
                        );
                        *slot = Some(m);
                    }
                    Err(e) => {
                        return Err(RelayError::new(
                            "local_load_failed",
                            format!("Falha ao carregar modelo local: {e}"),
                            503,
                        ));
                    }
                }
            }
            let Some(model) = slot.as_mut() else {
                return Err(RelayError::internal("model"));
            };
            model
                .transcribe(&pcm, &language, &terms, &abort)
                .map_err(RelayError::internal)
        });
        let result = job
            .await
            .unwrap_or_else(|e| Err(RelayError::internal(e.to_string())));
        finish.2 = true;
        result
    }

    fn schedule_unload(&self) {
        let generation = self.generation.fetch_add(1, Ordering::SeqCst) + 1;
        let (counter, model, after) = (
            Arc::clone(&self.generation),
            Arc::clone(&self.model),
            self.idle_unload,
        );
        tokio::spawn(async move {
            tokio::time::sleep(after).await;
            if counter.load(Ordering::SeqCst) != generation {
                return;
            }
            let mut slot = model.lock().await;
            if counter.load(Ordering::SeqCst) == generation && slot.take().is_some() {
                log::info("modelo local descarregado", None);
            }
        });
    }

    /// Frees the model before exit (ggml-metal asserts if buffers outlive its teardown).
    pub async fn dispose(&self) {
        self.generation.fetch_add(1, Ordering::SeqCst);
        if let Ok(mut slot) = tokio::time::timeout(Duration::from_secs(4), self.model.lock()).await
            && slot.take().is_some()
        {
            log::info("modelo local descarregado", None);
        }
    }
}
