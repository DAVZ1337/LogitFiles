//! Núcleo Rust de LogitFiles: comprimir y extraer ZIP en streaming.
//! Nunca carga un archivo entero en RAM: copia con búfer de 512 KiB.

use std::collections::HashSet;
use std::fs::File;
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};

use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

static CANCEL: AtomicBool = AtomicBool::new(false);

pub fn request_cancel() {
    CANCEL.store(true, Ordering::SeqCst);
}
fn reset_cancel() {
    CANCEL.store(false, Ordering::SeqCst);
}
fn cancelled() -> bool {
    CANCEL.load(Ordering::SeqCst)
}

#[derive(Debug, Default, Clone, Copy)]
pub struct Stats {
    pub files: u64,
    pub bytes: u64,
    pub skipped: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Overwrite {
    Skip,
    Overwrite,
    Rename,
}

const BUF: usize = 512 * 1024;

/// Extensiones ya comprimidas: guardarlas sin recomprimir es mucho más rápido.
fn already_compressed(name: &str) -> bool {
    let ext = name.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
    matches!(
        ext.as_str(),
        "zip" | "jpg" | "jpeg" | "png" | "gif" | "webp" | "mp4" | "mkv" | "mp3" | "ogg"
            | "opus" | "apk" | "pdf" | "7z" | "rar" | "gz" | "xz" | "heic" | "avif" | "webm"
    )
}

struct Entry {
    path: PathBuf,
    arc: String,
    size: u64,
    is_dir: bool,
}

fn collect(
    path: &Path,
    arc: String,
    output_abs: &Path,
    out: &mut Vec<Entry>,
    skipped: &mut u64,
) -> Result<(), String> {
    let md = std::fs::symlink_metadata(path)
        .map_err(|e| format!("No se pudo leer «{}»: {e}", path.display()))?;
    if md.file_type().is_symlink() {
        *skipped += 1;
        return Ok(());
    }
    if md.is_dir() {
        out.push(Entry { path: path.to_path_buf(), arc: arc.clone(), size: 0, is_dir: true });
        let mut children: Vec<PathBuf> = Vec::new();
        let rd = std::fs::read_dir(path)
            .map_err(|e| format!("No se pudo abrir la carpeta «{}»: {e}", path.display()))?;
        for c in rd {
            match c {
                Ok(c) => children.push(c.path()),
                Err(_) => *skipped += 1,
            }
        }
        children.sort();
        for child in children {
            let name = child
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_default();
            if name.is_empty() {
                continue;
            }
            // No meter el propio ZIP de salida dentro de sí mismo.
            if let Ok(abs) = std::fs::canonicalize(&child) {
                if abs == output_abs {
                    continue;
                }
            }
            collect(&child, format!("{arc}/{name}"), output_abs, out, skipped)?;
        }
        Ok(())
    } else if md.is_file() {
        out.push(Entry { path: path.to_path_buf(), arc, size: md.len(), is_dir: false });
        Ok(())
    } else {
        *skipped += 1;
        Ok(())
    }
}

/// Comprime `inputs` en `output`. `level`: 1 rápido, 6 normal, 9 máximo.
/// Escribe primero en un temporal y renombra al final: si se cancela o falla,
/// un ZIP anterior con ese nombre queda intacto.
pub fn compress(
    inputs: &[PathBuf],
    output: &Path,
    level: i64,
    progress: &mut dyn FnMut(u64, u64, &str),
) -> Result<Stats, String> {
    reset_cancel();
    if inputs.is_empty() {
        return Err("No hay nada seleccionado para comprimir.".into());
    }
    let parent = output.parent().unwrap_or_else(|| Path::new("."));
    std::fs::create_dir_all(parent)
        .map_err(|e| format!("No se pudo crear la carpeta de destino: {e}"))?;
    let output_abs = std::fs::canonicalize(output).unwrap_or_else(|_| {
        let p = std::fs::canonicalize(parent).unwrap_or_else(|_| parent.to_path_buf());
        p.join(output.file_name().unwrap_or_default())
    });

    let mut entries: Vec<Entry> = Vec::new();
    let mut skipped = 0u64;
    let mut used_top: HashSet<String> = HashSet::new();
    for input in inputs {
        let base = input
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .filter(|n| !n.is_empty())
            .ok_or_else(|| format!("Ruta no válida: {}", input.display()))?;
        let mut arc = base.clone();
        let mut n = 2;
        while !used_top.insert(arc.clone()) {
            arc = format!("{base} ({n})");
            n += 1;
        }
        collect(input, arc, &output_abs, &mut entries, &mut skipped)?;
    }
    let total: u64 = entries.iter().map(|e| e.size).sum();
    let level = level.clamp(1, 9);

    let tmp = parent.join(format!(".logitfiles-tmp-{}.zip", std::process::id()));
    let result = (|| -> Result<Stats, String> {
        let file = File::create(&tmp)
            .map_err(|e| format!("No se pudo crear el ZIP: {e}"))?;
        let mut zip = ZipWriter::new(std::io::BufWriter::with_capacity(BUF, file));
        let mut done = 0u64;
        let mut files = 0u64;
        let mut buf = vec![0u8; BUF];
        for entry in &entries {
            if cancelled() {
                return Err("Cancelado.".into());
            }
            if entry.is_dir {
                let opts = SimpleFileOptions::default()
                    .compression_method(CompressionMethod::Stored)
                    .unix_permissions(0o755);
                zip.add_directory(format!("{}/", entry.arc), opts)
                    .map_err(|e| format!("Error al crear el ZIP: {e}"))?;
                continue;
            }
            let method = if already_compressed(&entry.arc) {
                CompressionMethod::Stored
            } else {
                CompressionMethod::Deflated
            };
            let opts = SimpleFileOptions::default()
                .compression_method(method)
                .compression_level(Some(level))
                .large_file(true)
                .unix_permissions(0o644);
            zip.start_file(&entry.arc, opts)
                .map_err(|e| format!("Error al crear el ZIP: {e}"))?;
            let mut f = File::open(&entry.path)
                .map_err(|e| format!("No se pudo abrir «{}»: {e}", entry.arc))?;
            progress(done, total, &entry.arc);
            loop {
                if cancelled() {
                    return Err("Cancelado.".into());
                }
                let read = f
                    .read(&mut buf)
                    .map_err(|e| format!("Error leyendo «{}»: {e}", entry.arc))?;
                if read == 0 {
                    break;
                }
                zip.write_all(&buf[..read])
                    .map_err(|e| format!("Error escribiendo el ZIP: {e}"))?;
                done += read as u64;
                progress(done, total, &entry.arc);
            }
            files += 1;
        }
        let mut inner = zip
            .finish()
            .map_err(|e| format!("Error al cerrar el ZIP: {e}"))?;
        inner.flush().map_err(|e| format!("Error al guardar el ZIP: {e}"))?;
        drop(inner);
        std::fs::rename(&tmp, output)
            .map_err(|e| format!("No se pudo guardar el ZIP en su sitio: {e}"))?;
        progress(total, total, "");
        Ok(Stats { files, bytes: total, skipped })
    })();
    if result.is_err() {
        let _ = std::fs::remove_file(&tmp);
    }
    result
}

fn unique_path(path: &Path) -> PathBuf {
    if std::fs::symlink_metadata(path).is_err() {
        return path.to_path_buf();
    }
    let parent = path.parent().unwrap_or_else(|| Path::new("."));
    let stem = path.file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
    let ext = path.extension().map(|s| s.to_string_lossy().into_owned());
    for n in 1..10000 {
        let name = match &ext {
            Some(e) => format!("{stem} ({n}).{e}"),
            None => format!("{stem} ({n})"),
        };
        let cand = parent.join(name);
        if std::fs::symlink_metadata(&cand).is_err() {
            return cand;
        }
    }
    path.to_path_buf()
}

/// Extrae `zip_path` dentro de `dest`. Protección zip-slip: las rutas que
/// saldrían de `dest` (../, absolutas) se saltan, nunca se escriben fuera.
pub fn extract(
    zip_path: &Path,
    dest: &Path,
    mode: Overwrite,
    progress: &mut dyn FnMut(u64, u64, &str),
) -> Result<Stats, String> {
    extract_inner(zip_path, dest, mode, "", progress)
}

/// Extrae solo un archivo o carpeta interna (`prefix`) del ZIP a `dest`.
/// Misma protección zip-slip y misma política de conflictos que `extract`.
pub fn extract_prefix(
    zip_path: &Path,
    dest: &Path,
    prefix: &str,
    mode: Overwrite,
    progress: &mut dyn FnMut(u64, u64, &str),
) -> Result<Stats, String> {
    extract_inner(zip_path, dest, mode, prefix, progress)
}

fn extract_inner(
    zip_path: &Path,
    dest: &Path,
    mode: Overwrite,
    prefix: &str,
    progress: &mut dyn FnMut(u64, u64, &str),
) -> Result<Stats, String> {
    reset_cancel();
    std::fs::create_dir_all(dest)
        .map_err(|e| format!("No se pudo crear la carpeta de destino: {e}"))?;
    let dest_canon = std::fs::canonicalize(dest)
        .map_err(|e| format!("Carpeta de destino no válida: {e}"))?;
    let file = File::open(zip_path)
        .map_err(|e| format!("No se pudo abrir el ZIP: {e}"))?;
    let mut archive = ZipArchive::new(std::io::BufReader::with_capacity(BUF, file))
        .map_err(|e| format!("No parece un ZIP válido: {e}"))?;

    let mut total = 0u64;
    for i in 0..archive.len() {
        if let Ok(entry) = archive.by_index_raw(i) {
            let rel = entry.enclosed_name().map(|p| p.to_path_buf());
            if let Some(rel) = rel {
                if prefix_output_rel(&rel, prefix).is_some() {
                    total += entry.size();
                }
            }
        }
    }

    let mut stats = Stats::default();
    let mut done = 0u64;
    let mut buf = vec![0u8; BUF];
    for i in 0..archive.len() {
        if cancelled() {
            return Err("Cancelado. Lo ya extraído se queda donde está.".into());
        }
        let mut entry = match archive.by_index(i) {
            Ok(e) => e,
            Err(_) => {
                stats.skipped += 1;
                continue;
            }
        };
        // enclosed_name() devuelve None si la ruta escapa del destino.
        let rel = match entry.enclosed_name() {
            Some(p) if !p.as_os_str().is_empty() => p.to_path_buf(),
            _ => {
                stats.skipped += 1;
                continue;
            }
        };
        if rel.components().any(|c| matches!(c, Component::ParentDir | Component::RootDir | Component::Prefix(_))) {
            stats.skipped += 1;
            continue;
        }
        let out_rel = match prefix_output_rel(&rel, prefix) {
            Some(p) => p,
            None => continue,
        };
        let name = rel.to_string_lossy().into_owned();
        let mut out_path = dest_canon.join(&out_rel);

        if entry.is_dir() {
            if std::fs::create_dir_all(&out_path).is_err() {
                stats.skipped += 1;
            }
            continue;
        }
        if let Some(parent) = out_path.parent() {
            if std::fs::create_dir_all(parent).is_err() {
                stats.skipped += 1;
                continue;
            }
            // Un enlace simbólico dentro del destino no debe redirigir fuera.
            match std::fs::canonicalize(parent) {
                Ok(c) if c.starts_with(&dest_canon) => {}
                _ => {
                    stats.skipped += 1;
                    continue;
                }
            }
        }
        let exists = std::fs::symlink_metadata(&out_path).is_ok();
        if exists {
            match mode {
                Overwrite::Skip => {
                    stats.skipped += 1;
                    done += entry.size();
                    progress(done, total, &name);
                    continue;
                }
                Overwrite::Rename => out_path = unique_path(&out_path),
                Overwrite::Overwrite => {
                    // Si es un enlace, se borra el enlace, no se sigue.
                    if let Ok(md) = std::fs::symlink_metadata(&out_path) {
                        if md.file_type().is_symlink() || md.is_dir() {
                            let _ = std::fs::remove_file(&out_path);
                        }
                    }
                }
            }
        }
        progress(done, total, &name);
        let mut out = match File::create(&out_path) {
            Ok(f) => std::io::BufWriter::with_capacity(BUF, f),
            Err(_) => {
                stats.skipped += 1;
                continue;
            }
        };
        let mut written = 0u64;
        let mut failed = false;
        loop {
            if cancelled() {
                drop(out);
                return Err("Cancelado. Lo ya extraído se queda donde está.".into());
            }
            match entry.read(&mut buf) {
                Ok(0) => break,
                Ok(read) => {
                    if out.write_all(&buf[..read]).is_err() {
                        failed = true;
                        break;
                    }
                    written += read as u64;
                    done += read as u64;
                    progress(done, total, &name);
                }
                Err(_) => {
                    failed = true;
                    break;
                }
            }
        }
        if out.flush().is_err() {
            failed = true;
        }
        drop(out);
        if failed {
            stats.skipped += 1;
        } else {
            stats.files += 1;
            stats.bytes += written;
        }
    }
    progress(total, total, "");
    Ok(stats)
}


#[derive(Debug, Clone)]
pub struct ZipEntryInfo {
    pub name: String,
    pub size: u64,
    pub compressed_size: u64,
    pub is_dir: bool,
}

/// Lista las entradas leyendo solo el directorio central del ZIP:
/// no descomprime nada, por eso abrir un ZIP es casi instantáneo.
pub fn list_zip(zip_path: &Path) -> Result<Vec<ZipEntryInfo>, String> {
    let file = File::open(zip_path)
        .map_err(|e| format!("No se pudo abrir el ZIP: {e}"))?;
    let mut archive = ZipArchive::new(std::io::BufReader::with_capacity(BUF, file))
        .map_err(|e| format!("No parece un ZIP válido: {e}"))?;
    let mut out = Vec::with_capacity(archive.len());
    for i in 0..archive.len() {
        // by_index_raw: solo metadatos del directorio central.
        if let Ok(entry) = archive.by_index_raw(i) {
            out.push(ZipEntryInfo {
                name: entry.name().to_string(),
                size: entry.size(),
                compressed_size: entry.compressed_size(),
                is_dir: entry.is_dir(),
            });
        }
    }
    Ok(out)
}

/// ¿La entrada pertenece a `prefix` (un archivo o una carpeta interna)?
/// Devuelve la ruta de salida relativa: se conserva el nombre del elemento
/// elegido y lo que cuelga de él, sin arrastrar sus carpetas padre.
fn prefix_output_rel(entry_rel: &Path, prefix: &str) -> Option<PathBuf> {
    let prefix = prefix.trim_matches('/');
    if prefix.is_empty() {
        return Some(entry_rel.to_path_buf());
    }
    let entry_str = entry_rel.to_string_lossy().replace('\\', "/");
    if entry_str != prefix && !entry_str.starts_with(&format!("{prefix}/")) {
        return None;
    }
    let parent_components = prefix.matches('/').count();
    let mut comps = entry_rel.components();
    for _ in 0..parent_components {
        comps.next()?;
    }
    let out: PathBuf = comps.collect();
    if out.as_os_str().is_empty() {
        None
    } else {
        Some(out)
    }
}

// ---------- JNI (solo Android) ----------
#[cfg(target_os = "android")]
mod jni_bridge {
    use super::*;
    use jni::objects::{JClass, JObject, JObjectArray, JString};
    use jni::sys::{jint, jstring};
    use jni::JNIEnv;

    fn result_string(env: &mut JNIEnv, r: Result<Stats, String>) -> jstring {
        let text = match r {
            Ok(s) => format!("OK|{}|{}|{}", s.files, s.bytes, s.skipped),
            Err(e) => format!("ERROR|{}", e.replace(['|', '\n'], " ")),
        };
        match env.new_string(text) {
            Ok(s) => s.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }

    /// Callback de progreso Rust -> Java, con freno para no inundar la UI.
    struct Callback<'a> {
        env: *mut JNIEnv<'a>,
        obj: JObject<'a>,
        last_done: u64,
        last_name: String,
    }
    impl Callback<'_> {
        fn call(&mut self, done: u64, total: u64, name: &str) {
            let name_changed = name != self.last_name;
            if !name_changed && done != total && done.saturating_sub(self.last_done) < 1_048_576 {
                return;
            }
            self.last_done = done;
            self.last_name = name.to_string();
            // SAFETY: el callback se invoca en el mismo hilo que llamó al
            // método nativo, mientras `env` sigue válido.
            let env = unsafe { &mut *self.env };
            let jname = match env.new_string(name) {
                Ok(s) => s,
                Err(_) => return,
            };
            let _ = env.call_method(
                &self.obj,
                "onProgress",
                "(JJLjava/lang/String;)V",
                &[
                    (done as i64).into(),
                    (total as i64).into(),
                    (&JObject::from(jname)).into(),
                ],
            );
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_davz1337_logitfiles_NativeCore_nativeCompress<'a>(
        mut env: JNIEnv<'a>,
        _class: JClass<'a>,
        paths: JObjectArray<'a>,
        output: JString<'a>,
        level: jint,
        callback: JObject<'a>,
    ) -> jstring {
        let mut inputs: Vec<PathBuf> = Vec::new();
        if let Ok(len) = env.get_array_length(&paths) {
            for i in 0..len {
                if let Ok(item) = env.get_object_array_element(&paths, i) {
                    let js = JString::from(item);
                    let text = env.get_string(&js).map(String::from);
                    if let Ok(text) = text {
                        inputs.push(PathBuf::from(text));
                    }
                }
            }
        }
        let output: String = match env.get_string(&output) {
            Ok(s) => String::from(s),
            Err(_) => return result_string(&mut env, Err("Ruta de salida no válida.".into())),
        };
        let mut cb = Callback { env: &mut env as *mut _, obj: callback, last_done: 0, last_name: String::new() };
        let r = compress(&inputs, Path::new(&output), level as i64, &mut |d, t, n| cb.call(d, t, n));
        result_string(&mut env, r)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_davz1337_logitfiles_NativeCore_nativeExtract<'a>(
        mut env: JNIEnv<'a>,
        _class: JClass<'a>,
        zip_path: JString<'a>,
        dest: JString<'a>,
        mode: jint,
        callback: JObject<'a>,
    ) -> jstring {
        let zip_path: String = match env.get_string(&zip_path) {
            Ok(s) => String::from(s),
            Err(_) => return result_string(&mut env, Err("Ruta del ZIP no válida.".into())),
        };
        let dest: String = match env.get_string(&dest) {
            Ok(s) => String::from(s),
            Err(_) => return result_string(&mut env, Err("Carpeta de destino no válida.".into())),
        };
        let mode = match mode {
            1 => Overwrite::Overwrite,
            2 => Overwrite::Rename,
            _ => Overwrite::Skip,
        };
        let mut cb = Callback { env: &mut env as *mut _, obj: callback, last_done: 0, last_name: String::new() };
        let r = extract(Path::new(&zip_path), Path::new(&dest), mode, &mut |d, t, n| cb.call(d, t, n));
        result_string(&mut env, r)
    }


    fn escape_field(text: &str) -> String {
        text.replace('%', "%25")
            .replace('\t', "%09")
            .replace('\n', "%0A")
            .replace('\r', "%0D")
    }

    /// Devuelve "OK" + una línea por entrada:
    /// nombre(escapado) TAB tamaño TAB comprimido TAB es_carpeta(0/1).
    /// O "ERROR|mensaje".
    #[no_mangle]
    pub extern "system" fn Java_com_davz1337_logitfiles_NativeCore_nativeListZip<'a>(
        mut env: JNIEnv<'a>,
        _class: JClass<'a>,
        zip_path: JString<'a>,
    ) -> jstring {
        let zip_path: String = match env.get_string(&zip_path) {
            Ok(s) => String::from(s),
            Err(_) => return result_string(&mut env, Err("Ruta del ZIP no válida.".into())),
        };
        let text = match list_zip(Path::new(&zip_path)) {
            Ok(entries) => {
                let mut out = String::with_capacity(3 + entries.len() * 48);
                out.push_str("OK");
                for e in &entries {
                    out.push('\n');
                    out.push_str(&escape_field(&e.name));
                    out.push('\t');
                    out.push_str(&e.size.to_string());
                    out.push('\t');
                    out.push_str(&e.compressed_size.to_string());
                    out.push('\t');
                    out.push(if e.is_dir { '1' } else { '0' });
                }
                out
            }
            Err(e) => format!("ERROR|{}", e.replace(['|', '\n'], " ")),
        };
        match env.new_string(text) {
            Ok(s) => s.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_davz1337_logitfiles_NativeCore_nativeExtractEntry<'a>(
        mut env: JNIEnv<'a>,
        _class: JClass<'a>,
        zip_path: JString<'a>,
        dest: JString<'a>,
        prefix: JString<'a>,
        mode: jint,
        callback: JObject<'a>,
    ) -> jstring {
        let zip_s = env.get_string(&zip_path).map(String::from);
        let dest_s = env.get_string(&dest).map(String::from);
        let prefix_s = env.get_string(&prefix).map(String::from);
        let (zip_path, dest, prefix) = match (zip_s, dest_s, prefix_s) {
            (Ok(a), Ok(b), Ok(c)) => (a, b, c),
            _ => return result_string(&mut env, Err("Ruta no válida.".into())),
        };
        let mode = match mode {
            1 => Overwrite::Overwrite,
            2 => Overwrite::Rename,
            _ => Overwrite::Skip,
        };
        let mut cb = Callback { env: &mut env as *mut _, obj: callback, last_done: 0, last_name: String::new() };
        let r = extract_prefix(Path::new(&zip_path), Path::new(&dest), &prefix, mode,
                               &mut |d, t, n| cb.call(d, t, n));
        result_string(&mut env, r)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_davz1337_logitfiles_NativeCore_nativeCancel(
        _env: JNIEnv,
        _class: JClass,
    ) {
        request_cancel();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("logitfiles-test-{}-{tag}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn roundtrip_archivos_y_subcarpetas() {
        let base = temp_dir("roundtrip");
        let src = base.join("origen");
        std::fs::create_dir_all(src.join("sub/inner")).unwrap();
        std::fs::write(src.join("hola.txt"), "hola mundo ".repeat(5000)).unwrap();
        let binary: Vec<u8> = (0..300_000u32).map(|i| (i * 31 % 251) as u8).collect();
        std::fs::write(src.join("sub/datos.bin"), &binary).unwrap();
        std::fs::write(src.join("sub/inner/vacio.txt"), "").unwrap();
        let suelto = base.join("suelto.txt");
        std::fs::write(&suelto, "archivo suelto").unwrap();

        let zip_path = base.join("salida.zip");
        let mut last = 0u64;
        let stats = compress(&[src.clone(), suelto], &zip_path, 6, &mut |d, _t, _n| last = d).unwrap();
        assert_eq!(stats.files, 4);
        assert!(last > 0);
        assert!(zip_path.exists());

        let dest = base.join("extraido");
        let stats = extract(&zip_path, &dest, Overwrite::Skip, &mut |_, _, _| {}).unwrap();
        assert_eq!(stats.files, 4);
        assert_eq!(
            std::fs::read(dest.join("origen/hola.txt")).unwrap(),
            std::fs::read(src.join("hola.txt")).unwrap()
        );
        assert_eq!(std::fs::read(dest.join("origen/sub/datos.bin")).unwrap(), binary);
        assert_eq!(std::fs::read(dest.join("suelto.txt")).unwrap(), b"archivo suelto");
        assert!(dest.join("origen/sub/inner/vacio.txt").exists());

        // Modo Skip: segunda extracción no sobrescribe nada.
        std::fs::write(dest.join("suelto.txt"), "tocado").unwrap();
        let stats = extract(&zip_path, &dest, Overwrite::Skip, &mut |_, _, _| {}).unwrap();
        assert_eq!(stats.files, 0);
        assert_eq!(std::fs::read(dest.join("suelto.txt")).unwrap(), b"tocado");
        // Modo Rename: crea copia con sufijo.
        let stats = extract(&zip_path, &dest, Overwrite::Rename, &mut |_, _, _| {}).unwrap();
        assert_eq!(stats.files, 4);
        assert!(dest.join("suelto (1).txt").exists());

        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn zip_slip_rechazado() {
        let base = temp_dir("zipslip");
        let zip_path = base.join("malo.zip");
        {
            let mut zip = ZipWriter::new(File::create(&zip_path).unwrap());
            let opts = SimpleFileOptions::default();
            zip.start_file("../evil.txt", opts).unwrap();
            zip.write_all(b"malo").unwrap();
            zip.start_file("/absoluto.txt", opts).unwrap();
            zip.write_all(b"malo").unwrap();
            zip.start_file("bueno.txt", opts).unwrap();
            zip.write_all(b"bueno").unwrap();
            zip.finish().unwrap();
        }
        let dest = base.join("destino");
        let stats = extract(&zip_path, &dest, Overwrite::Overwrite, &mut |_, _, _| {}).unwrap();
        assert_eq!(stats.files, 1);
        assert!(stats.skipped >= 2);
        assert!(!base.join("evil.txt").exists());
        assert_eq!(std::fs::read(dest.join("bueno.txt")).unwrap(), b"bueno");
        let _ = std::fs::remove_dir_all(&base);
    }
    #[test]
    fn listado_y_extraccion_de_una_parte() {
        let base = temp_dir("parcial");
        let zip_path = base.join("contenido.zip");
        {
            let mut zip = ZipWriter::new(File::create(&zip_path).unwrap());
            let opts = SimpleFileOptions::default();
            zip.add_directory("docs/", opts).unwrap();
            zip.start_file("docs/nota.txt", opts).unwrap();
            zip.write_all(b"nota").unwrap();
            zip.add_directory("docs/sub/", opts).unwrap();
            zip.start_file("docs/sub/foto.bin", opts).unwrap();
            zip.write_all(&[7u8; 1000]).unwrap();
            zip.start_file("raiz.txt", opts).unwrap();
            zip.write_all(b"raiz").unwrap();
            zip.finish().unwrap();
        }
        // Listado desde el directorio central, sin extraer.
        let entries = list_zip(&zip_path).unwrap();
        assert_eq!(entries.len(), 5);
        let nota = entries.iter().find(|e| e.name == "docs/nota.txt").unwrap();
        assert_eq!(nota.size, 4);
        assert!(!nota.is_dir);
        assert!(entries.iter().find(|e| e.name == "docs/").unwrap().is_dir);

        // Extraer un solo archivo: sale en destino sin sus carpetas padre.
        let dest = base.join("salida-archivo");
        let stats = extract_prefix(&zip_path, &dest, "docs/nota.txt",
                                   Overwrite::Skip, &mut |_, _, _| {}).unwrap();
        assert_eq!(stats.files, 1);
        assert_eq!(std::fs::read(dest.join("nota.txt")).unwrap(), b"nota");
        assert!(!dest.join("docs").exists());

        // Extraer una carpeta interna entera, con su estructura.
        let dest = base.join("salida-carpeta");
        let stats = extract_prefix(&zip_path, &dest, "docs/",
                                   Overwrite::Skip, &mut |_, _, _| {}).unwrap();
        assert_eq!(stats.files, 2);
        assert_eq!(std::fs::read(dest.join("docs/nota.txt")).unwrap(), b"nota");
        assert_eq!(std::fs::read(dest.join("docs/sub/foto.bin")).unwrap().len(), 1000);
        assert!(!dest.join("raiz.txt").exists());

        // Prefijo inexistente: cero archivos, sin error.
        let stats = extract_prefix(&zip_path, &base.join("nada"), "no/existe",
                                   Overwrite::Skip, &mut |_, _, _| {}).unwrap();
        assert_eq!(stats.files, 0);
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn zip_slip_en_extraccion_parcial() {
        let base = temp_dir("parcial-slip");
        let zip_path = base.join("malo.zip");
        {
            let mut zip = ZipWriter::new(File::create(&zip_path).unwrap());
            let opts = SimpleFileOptions::default();
            zip.start_file("../evil.txt", opts).unwrap();
            zip.write_all(b"malo").unwrap();
            zip.start_file("ok/bueno.txt", opts).unwrap();
            zip.write_all(b"bueno").unwrap();
            zip.finish().unwrap();
        }
        let dest = base.join("destino");
        let stats = extract_prefix(&zip_path, &dest, "../evil.txt",
                                   Overwrite::Overwrite, &mut |_, _, _| {}).unwrap();
        assert_eq!(stats.files, 0);
        assert!(!base.join("evil.txt").exists());
        let _ = std::fs::remove_dir_all(&base);
    }

    /// Benchmark: listar un ZIP de 5000 entradas debe tardar muy por
    /// debajo de 3 s (solo se lee el directorio central).
    #[test]
    #[ignore]
    fn benchmark_listado_5000() {
        let base = temp_dir("bench");
        let zip_path = base.join("grande.zip");
        {
            let mut zip = ZipWriter::new(std::io::BufWriter::new(
                File::create(&zip_path).unwrap()));
            let opts = SimpleFileOptions::default()
                .compression_method(CompressionMethod::Stored);
            for i in 0..5000 {
                zip.start_file(format!("carpeta{:02}/archivo{:04}.txt", i % 50, i), opts)
                    .unwrap();
                zip.write_all(b"contenido de prueba").unwrap();
            }
            zip.finish().unwrap();
        }
        let t0 = std::time::Instant::now();
        let entries = list_zip(&zip_path).unwrap();
        let elapsed = t0.elapsed();
        println!("BENCH list_zip 5000 entradas: {:?} ({} entradas)",
                 elapsed, entries.len());
        assert_eq!(entries.len(), 5000);
        assert!(elapsed.as_secs() < 3, "listado demasiado lento: {elapsed:?}");
        let _ = std::fs::remove_dir_all(&base);
    }
}
