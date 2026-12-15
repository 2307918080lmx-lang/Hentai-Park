mod access_units;
mod fetch;
mod payload;
pub use fetch::HlsClient;
mod live;
mod local;
mod playback;
mod playlist;
pub mod recording;
pub mod remux;
mod windows;
use crate::Error;
pub use payload::{decode, unwrap, Kind};
pub use playlist::{parse, Encryption, MediaList, Playlist, Segment, Variant};

pub const MANIFEST_LIMIT: usize = 2 * 1024 * 1024;
pub const SEGMENT_LIMIT: usize = 32 * 1024 * 1024;
type Result<T> = std::result::Result<T, Error>;
