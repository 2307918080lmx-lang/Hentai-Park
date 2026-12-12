//! 本机凭据保护。宿主先从系统保险库加载 32 字节随机密钥，再打开书库。
//! 只处理站点状态、Cookie 与含会话数据的恢复记录。逻辑路径参与认证，阻止跨站交换密文。
//! 旧 JSON 在已有恢复锁下逐文件原子替换，未成功解密的文件绝不重写。

use ring::{
    aead,
    rand::{SecureRandom, SystemRandom},
};
use std::{
    fs,
    io::{self, Write},
    path::{Path, PathBuf},
    sync::OnceLock,
};

// 固定版本前缀与随机数将私有文件和可携带备份分开。
const MAGIC: &[u8; 8] = b"HPSEC001";
static KEY: OnceLock<[u8; 32]> = OnceLock::new();

fn invalid() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "private_storage_unavailable")
}

/// 同一应用进程只能使用同一设备密钥，多窗口重复初始化必须一致。
pub fn install(bytes: Vec<u8>) -> io::Result<()> {
    let key: [u8; 32] = bytes.try_into().map_err(|_| invalid())?;
    if KEY.get_or_init(|| key) != &key {
        return Err(invalid());
    }
    Ok(())
}

pub(crate) fn device_key() -> io::Result<&'static [u8; 32]> {
    KEY.get().ok_or_else(invalid)
}

pub(crate) fn random(bytes: &mut [u8]) -> io::Result<()> {
    SystemRandom::new().fill(bytes).map_err(|_| invalid())
}

/// 调用者提供完整认证头及每次独立的随机数，认证通过后才返回明文。
pub(crate) fn crypt(
    key: &[u8; 32],
    nonce: &[u8],
    aad: &[u8],
    bytes: &mut Vec<u8>,
    encrypt: bool,
) -> io::Result<()> {
    let unbound = aead::UnboundKey::new(&aead::AES_256_GCM, key).map_err(|_| invalid())?;
    let key = aead::LessSafeKey::new(unbound);
    let nonce = aead::Nonce::try_assume_unique_for_key(nonce).map_err(|_| invalid())?;
    if encrypt {
        key.seal_in_place_append_tag(nonce, aead::Aad::from(aad), bytes)
            .map_err(|_| invalid())?;
    } else {
        let plaintext = key
            .open_in_place(nonce, aead::Aad::from(aad), bytes)
            .map_err(|_| invalid())?;
        let length = plaintext.len();
        bytes.truncate(length);
    }
    Ok(())
}

// 绑定站点与文件身份，应用目录移动和安装暂存不会改变认证信息。
fn context(path: &Path) -> Option<String> {
    let file = path.file_name()?.to_str()?;
    let parent = path.parent()?;
    // 卸载事务在提交后更名，仍需使用安装日志的身份解密。
    if let Some(key) = file
        .strip_prefix("source_withdraw_")
        .and_then(|s| s.strip_suffix(".done"))
    {
        return Some(format!("source_install_{key}.json"));
    }
    if matches!(file, "backup_restore.json" | "source_install.json")
        || (file.ends_with(".json")
            && (file.starts_with("source_state_") || file.starts_with("source_install_")))
    {
        return Some(file.to_owned());
    }
    let dir = parent.file_name()?.to_str()?;
    if matches!(dir, "source_state" | "cookies") && file.ends_with(".json") {
        return Some(format!("{dir}/{file}"));
    }
    if dir == "ie0_ps1" {
        let partition = parent.parent()?.file_name()?.to_str()?;
        return Some(format!("{partition}/{dir}/{file}"));
    }
    (file == "pending_cookies.json").then(|| format!("{dir}/{file}"))
}

pub fn encode(path: &Path, data: &[u8]) -> io::Result<Vec<u8>> {
    let Some(aad) = context(path) else {
        return Ok(data.to_vec());
    };
    let mut nonce = [0u8; 12];
    random(&mut nonce)?;
    let mut body = data.to_vec();
    crypt(device_key()?, &nonce, aad.as_bytes(), &mut body, true)?;
    Ok([MAGIC.as_slice(), &nonce, &body].concat())
}

pub fn decode(path: &Path, mut data: Vec<u8>) -> io::Result<Vec<u8>> {
    if !data.starts_with(MAGIC) {
        return Ok(data);
    }
    let aad = context(path).ok_or_else(invalid)?;
    if data.len() < 36 {
        return Err(invalid());
    }
    let mut body = data.split_off(20);
    crypt(device_key()?, &data[8..], aad.as_bytes(), &mut body, false)?;
    Ok(body)
}

pub fn read(path: &Path) -> io::Result<Vec<u8>> {
    decode(path, fs::read(path)?)
}

pub fn read_text(path: &Path) -> io::Result<String> {
    String::from_utf8(read(path)?).map_err(|_| invalid())
}

// 仅枚举已知私有目录，不跟随符号链接，也不访问书库和下载。
fn collect(dir: &Path, files: &mut Vec<PathBuf>, depth: usize) -> io::Result<()> {
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let path = entry.path();
        let kind = entry.file_type()?;
        if kind.is_file() && context(&path).is_some() {
            files.push(path);
        } else if kind.is_dir() {
            let name = entry.file_name();
            let name = name.to_str().unwrap_or("");
            let descend = match depth {
                0 => matches!(name, "cookie_jars" | "source_state" | "cookies"),
                1 => dir.ends_with("cookie_jars") && name.bytes().all(|b| b.is_ascii_hexdigit()),
                2 => name == "ie0_ps1",
                _ => false,
            };
            if descend {
                collect(&path, files, depth + 1)?;
            }
        }
    }
    Ok(())
}

/// 调用方已完成旧事务恢复并持有文件锁。先认证全部已有密文，避免丢失密钥后混入新密钥。
pub fn migrate(root: &Path) -> io::Result<()> {
    static MIGRATED: OnceLock<PathBuf> = OnceLock::new();
    if MIGRATED.get().is_some_and(|path| path == root) {
        return Ok(());
    }
    device_key()?;
    let mut files = Vec::new();
    collect(root, &mut files, 0)?;
    let mut legacy = Vec::new();
    for path in files {
        let raw = fs::read(&path)?;
        if raw.starts_with(MAGIC) {
            decode(&path, raw)?;
        } else {
            serde_json::from_slice::<serde::de::IgnoredAny>(&raw).map_err(|_| invalid())?;
            legacy.push(path);
        }
    }
    for path in legacy {
        // 临时文件放在根目录，进程意外中止时不会被 Cookie 解析器当作站点文件。
        let mut tmp = tempfile::NamedTempFile::new_in(root)?;
        tmp.write_all(&encode(&path, &fs::read(&path)?)?)?;
        tmp.as_file().sync_all()?;
        tmp.persist(&path)?;
        // 同步目标目录，确保原子替换已持久化。
        crate::recovery::sync_directory(path.parent().ok_or_else(invalid)?)
            .map_err(|_| invalid())?;
    }
    let _ = MIGRATED.set(root.to_owned());
    Ok(())
}
