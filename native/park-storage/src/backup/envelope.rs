//! 对原有 gzip 归档做一次完整认证。手动备份使用用户口令或显式明文，自动备份使用本机密钥。
//! 仅接受 parkbak 类型。头部、密文和标签全部验证成功后才交给旧版解码及事务恢复流程。

// 备份错误映射、作用域和返回值沿用存储模块的公开约定。
use super::{Error, Result, Scope};
// 复用本机 AES-GCM 与系统随机源，不为自动备份另存可移植密钥。
use crate::privacy;
use ring::pbkdf2;
use std::{
    fs::File,
    io::{self, BufRead, BufReader, Read, Write},
    num::NonZeroU32,
    path::Path,
};

const MAGIC: &[u8; 8] = b"HPENC001";
const PASSWORD: u8 = 1;
const LOCAL: u8 = 2;
const PARKBAK: u8 = 1;
// 魔数 8、模式和内容类型各 1、盐 16、随机数 12，整个头部作为认证附加数据。
const HEADER: usize = 38;
// 整体认证必须暂存压缩数据。与 Web 文件上限一致，在分配前同时限制读写。
const MAX_FILE: usize = 128 * 1024 * 1024;
struct Packed(Vec<u8>);
impl Write for Packed {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if bytes.len() > MAX_FILE - HEADER - 16 - self.0.len() {
            return Err(io::Error::other("encrypted_backup_too_large"));
        }
        self.0.try_reserve(bytes.len()).map_err(io::Error::other)?;
        self.0.extend_from_slice(bytes);
        Ok(bytes.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn key(header: &[u8; HEADER], password: Option<&str>) -> Result<[u8; 32]> {
    match header[8] {
        LOCAL => Ok(*privacy::device_key()?),
        PASSWORD => {
            let text = password.filter(|s| !s.is_empty()).ok_or(Error::Invalid)?;
            let mut key = [0; 32];
            pbkdf2::derive(
                pbkdf2::PBKDF2_HMAC_SHA256,
                NonZeroU32::new(600_000).unwrap(),
                &header[10..26],
                text.as_bytes(),
                &mut key,
            );
            Ok(key)
        }
        _ => Err(Error::Invalid),
    }
}

/// 先压缩再加密，避免明文中间文件。未选口令且含凭据时直接拒绝。
pub(super) fn write(
    dest: &mut dyn Write,
    scope: Scope,
    password: Option<&str>,
    encode: impl FnOnce(&mut dyn Write) -> Result<()>,
) -> Result<()> {
    if scope == Scope::Manual && password.is_none() {
        return encode(dest);
    }
    let mut header = [0u8; HEADER];
    header[..8].copy_from_slice(MAGIC);
    header[8] = if scope == Scope::Automatic {
        LOCAL
    } else {
        PASSWORD
    };
    header[9] = PARKBAK;
    privacy::random(&mut header[10..])?;
    let secret = key(&header, password)?;
    let mut output = Packed(Vec::new());
    encode(&mut output)?;
    let mut packed = output.0;
    privacy::crypt(&secret, &header[26..], &header, &mut packed, true)?;
    dest.write_all(&header)?;
    dest.write_all(&packed)?;
    Ok(())
}

/// 旧 gzip 保留流式读取。加密备份先认证再解析，未知格式、口令错误或本机密钥不符均拒绝。
pub(super) fn open(
    path: &Path,
    password: Option<&str>,
    cancelled: &impl Fn() -> bool,
) -> Result<Box<dyn Read>> {
    let mut file = BufReader::new(File::open(path)?);
    if file.fill_buf()?.starts_with(&[0x1f, 0x8b]) {
        return Ok(Box::new(file));
    }
    if file.get_ref().metadata()?.len() > MAX_FILE as u64 {
        return Err(Error::Invalid);
    }
    let mut header = [0u8; HEADER];
    file.read_exact(&mut header).map_err(|e| {
        if e.kind() == io::ErrorKind::UnexpectedEof {
            Error::Invalid
        } else {
            e.into()
        }
    })?;
    if &header[..8] != MAGIC || header[9] != PARKBAK {
        return Err(Error::Invalid);
    }
    let secret = key(&header, password)?;
    let mut packed = Vec::new();
    loop {
        if cancelled() {
            return Err(Error::Cancelled);
        }
        let bytes = file.fill_buf()?;
        if bytes.is_empty() {
            break;
        }
        let len = bytes.len();
        if len > MAX_FILE - HEADER - packed.len() {
            return Err(Error::Invalid);
        }
        packed.try_reserve(len).map_err(|_| Error::Invalid)?;
        packed.extend_from_slice(bytes);
        file.consume(len);
    }
    privacy::crypt(&secret, &header[26..], &header, &mut packed, false)
        .map_err(|_| Error::Invalid)?;
    Ok(Box::new(io::Cursor::new(packed)))
}
