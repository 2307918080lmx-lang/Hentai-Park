pub mod backup;
pub mod cookies;
pub mod desktop;
pub mod dictionaries;
pub mod downloads;
pub mod game_downloads;
pub mod library;
pub mod plugins;
pub mod progress;
pub mod recordings;
pub mod recovery;
pub mod subscriptions;
pub mod tavern;
pub mod web;
pub const SCHEMA: &str = include_str!("schema.sql");
// 站点状态及恢复日志在进入文件系统前统一认证加密。
pub mod privacy;
