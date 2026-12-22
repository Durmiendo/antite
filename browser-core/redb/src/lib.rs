use redb::{Database, Durability, ReadableDatabase, ReadableTable, TableDefinition};
use std::ffi::{CStr, c_char};
use std::path::Path;
use std::sync::Mutex;

static LOCK: Mutex<()> = Mutex::new(());
const TABS: TableDefinition<&str, &[u8]> = TableDefinition::new("sealed_tabs_v1");
type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;

fn name(bytes: &[u8]) -> Result<&str> {
    if !(1..=64).contains(&bytes.len())
        || !bytes
            .iter()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
    {
        return Err("invalid category".into());
    }
    Ok(std::str::from_utf8(bytes)?)
}

fn run(path: &Path, request: &[u8]) -> Result<Vec<u8>> {
    let (&op, mut data) = request.split_first().ok_or("missing operation")?;
    let _guard = LOCK.lock().map_err(|_| "unavailable")?;
    let mut builder = Database::builder();
    builder.set_cache_size(2 << 20);
    if op <= 1 {
        let read = |tx: redb::ReadTransaction| -> Result<Vec<u8>> {
            let mut output = Vec::new();
            let table = tx.open_table(TABS)?;
            if op == 0 {
                if let Some(row) = table.get(name(data)?)? {
                    output.extend_from_slice(row.value());
                }
            } else {
                for entry in table.iter()? {
                    let (key, _) = entry?;
                    output.extend_from_slice(name(key.value().as_bytes())?.as_bytes());
                    output.push(b'\n');
                }
            }
            Ok(output)
        };
        return match builder.open_read_only(path) {
            Ok(reader) => read(reader.begin_read()?),
            Err(redb::DatabaseError::RepairAborted) => {
                let db = builder.open(path)?;
                read(db.begin_read()?)
            }
            Err(error) => Err(error.into()),
        };
    }
    let db = if op == 3 && !path.try_exists()? {
        builder.create(path)?
    } else {
        builder.open(path)?
    };
    let mut tx = db.begin_write()?;
    tx.set_durability(Durability::Immediate)?;
    {
        let mut table = tx.open_table(TABS)?;
        match op {
            2 => {
                table.remove(name(data)?)?;
            }
            3 if !data.is_empty() => {
                while !data.is_empty() {
                    let (&len, rest) = data.split_first().ok_or("missing key")?;
                    let (key, rest) = rest.split_at_checked(len as usize).ok_or("short key")?;
                    let (length, rest) = rest.split_at_checked(4).ok_or("short length")?;
                    let size = u32::from_be_bytes(length.try_into()?) as usize;
                    let (value, rest) = rest.split_at_checked(size).ok_or("short box")?;
                    if size < 41 {
                        return Err("invalid box".into());
                    }
                    table.insert(name(key)?, value)?;
                    data = rest;
                }
            }
            _ => return Err("invalid operation".into()),
        }
    }
    tx.commit()?;
    Ok(Vec::new())
}

#[repr(C)]
pub struct TabResult {
    data: *mut u8,
    size: usize,
}

#[unsafe(no_mangle)]
unsafe extern "C" fn tabs_call(
    path: *const c_char,
    request: *const u8,
    size: usize,
    result: *mut TabResult,
) -> i32 {
    let attempt = std::panic::catch_unwind(|| -> Result<()> {
        let path = unsafe { CStr::from_ptr(path) }.to_str()?;
        let bytes = unsafe { std::slice::from_raw_parts(request, size) };
        let mut value = run(Path::new(path), bytes)?.into_boxed_slice();
        unsafe {
            result.write(TabResult {
                data: value.as_mut_ptr(),
                size: value.len(),
            })
        };
        std::mem::forget(value);
        Ok(())
    });
    if matches!(attempt, Ok(Ok(()))) { 0 } else { -1 }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn tabs_free(result: *mut TabResult) {
    unsafe {
        let buf = result.read();
        drop(Box::from_raw(std::ptr::slice_from_raw_parts_mut(
            buf.data, buf.size,
        )));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(key: u8, value: u8) -> Vec<u8> {
        let mut bytes = vec![1, key, 0, 0, 0, 64];
        bytes.extend([value; 64]);
        bytes
    }

    fn test_path(id: u128) -> Result<std::path::PathBuf> {
        let dir = std::env::current_dir()?.join("../../build/redb-tests");
        std::fs::create_dir_all(&dir)?;
        Ok(dir.join(format!("{id}.redb")))
    }

    fn unique_id() -> u128 {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    }

    #[test]
    fn interrupted_writer() -> Result<()> {
        if let Ok(id) = std::env::var("ANTITE_TAB_CRASH_ID") {
            let db = Database::open(test_path(id.parse()?)?)?;
            let mut tx = db.begin_write()?;
            tx.set_durability(Durability::Immediate)?;
            tx.open_table(TABS)?.insert("a", &[9; 64][..])?;
            std::process::exit(23);
        }
        let id = unique_id();
        let file = test_path(id)?;
        assert!(!file.exists());
        run(&file, &[vec![3], row(b'a', 8)].concat())?;
        let status = std::process::Command::new(std::env::current_exe()?)
            .args(["--exact", "tests::interrupted_writer"])
            .env("ANTITE_TAB_CRASH_ID", id.to_string())
            .status()?;
        assert_eq!(status.code(), Some(23));
        assert_eq!(run(&file, &[0, b'a'])?, [8; 64]);
        std::fs::remove_file(file)?;
        Ok(())
    }

    #[test]
    fn failed_batch_never_publishes_a_prefix() -> Result<()> {
        let file = test_path(unique_id())?;
        assert!(!file.exists());
        run(&file, &[vec![3], row(b'a', 8)].concat())?;
        let mut batch = [vec![3], row(b'a', 9), row(b'b', 10)].concat();
        batch.pop();
        assert!(run(&file, &batch).is_err());
        assert_eq!(run(&file, &[0, b'a'])?, [8; 64]);
        assert!(run(&file, &[0, b'b'])?.is_empty());
        assert!(run(&file, &[2, b'.', b'.']).is_err());
        std::fs::remove_file(file)?;
        Ok(())
    }
}
