use std::{
    fs::{File, OpenOptions},
    io::{self, Read, Seek, SeekFrom, Write},
    path::Path,
};

const WIDTH: usize = 64;

pub(super) fn matches(path: &Path, signature: &str) -> io::Result<bool> {
    let mut file = match File::open(path) {
        Ok(file) => file,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(false),
        Err(err) => return Err(err),
    };
    let mut header = [0; WIDTH];
    match file.read_exact(&mut header) {
        Ok(()) => Ok(signature.as_bytes() == header),
        Err(err) if err.kind() == io::ErrorKind::UnexpectedEof => Ok(false),
        Err(err) => Err(err),
    }
}

pub(super) struct Journal(File);
impl Journal {
    pub(super) fn open(path: &Path) -> io::Result<Self> {
        Ok(Self(OpenOptions::new().read(true).write(true).open(path)?))
    }

    fn position(&mut self, index: usize) -> io::Result<()> {
        let offset = u64::try_from(index)
            .ok()
            .and_then(|n| n.checked_add(1))
            .and_then(|n| n.checked_mul(WIDTH as u64))
            .ok_or(io::ErrorKind::InvalidInput)?;
        self.0.seek(SeekFrom::Start(offset))?;
        Ok(())
    }

    pub(super) fn get(&mut self, index: usize) -> io::Result<Option<String>> {
        self.position(index)?;
        let mut value = [0; WIDTH];
        match self.0.read_exact(&mut value) {
            Ok(()) if value.iter().all(u8::is_ascii_hexdigit) => {
                Ok(String::from_utf8(value.to_vec()).ok())
            }
            Ok(()) => Ok(None),
            Err(err) if err.kind() == io::ErrorKind::UnexpectedEof => Ok(None),
            Err(err) => Err(err),
        }
    }

    pub(super) fn record(&mut self, index: usize, digest: &str) -> io::Result<()> {
        if digest.len() != WIDTH || !digest.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        self.position(index)?;
        self.0.write_all(digest.as_bytes())?;
        self.0.sync_data()
    }
}
