// 校验卷外密钥必须先于数据库初始化、私密数据迁移和备份导入。
import {
  // 仅读取并验证配置和现有卷标记。
  loadVolumeKey,
  // 在同一事务中迁移模型密钥和待恢复的账号。
  migrateDatabase,
  // 原子迁移每个站点的 Cookie 和私有设置。
  migrateHostFiles,
} from './data-key.js';
import {createHash} from 'node:crypto';
import {mkdir, open, opendir, stat} from 'node:fs/promises';
import {join, resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {validatePrivateState} from '@hentai-park/source-host';
import {AppDatabase} from './database.js';
import {importBackup, preparePrivateBackup} from './backup.js';
import {TavernConnections} from './tavern-connections.js';

async function containsData(path: string): Promise<boolean> {
    try {
        const info = await stat(path);
        if (!info.isDirectory()) return info.size > 0;
        const dir = await opendir(path);
        try { return (await dir.read()) !== null; }
        finally { await dir.close(); }
    } catch (error) {
        if ((error as NodeJS.ErrnoException).code === 'ENOENT') return false;
        throw error;
    }
}

async function readBackup(path: string) {
    const handle = await open(path, 'r');
    try {
        const info = await handle.stat();
        if (!info.isFile() || info.size > 128 * 1024 * 1024) throw new Error('invalid_backup_size');
        const bytes = Buffer.alloc(info.size);
        let offset = 0;
        while (offset < bytes.length) {
            const {bytesRead} = await handle.read(bytes, offset, bytes.length - offset);
            if (!bytesRead) throw new Error('backup_changed');
            offset += bytesRead;
        }
        if ((await handle.read(Buffer.alloc(1))).bytesRead) throw new Error('backup_changed');
        return {source: JSON.parse(bytes.toString('utf8')), digest: createHash('sha256').update(bytes).digest('hex')};
    } finally {
        await handle.close();
    }
}

export async function prepareWebVolume(root: string, file: string, downloads: string, backup?: string, local = (process.env.WEB_SESSION_MODE ?? 'local') === 'local') {
    const {key,initialize,finish}=await loadVolumeKey(root,downloads,file,local);
    const input = backup === undefined ? undefined : await readBackup(backup);
    if (!input && !await containsData(file)) {
        const assets = [downloads, ...['game-state', 'tavern-private', 'plugins', 'private', 'automatic-backups', 'plugin-management',
            'instance.key', 'source-registry.json', 'source-installations.json'].map(name => join(root, name)),
            file + '-wal', file + '-shm', file + '-journal'];
        for (const path of assets) {
            if (await containsData(path)) throw new Error('missing_web_database');
        }
    }
    await mkdir(root,{recursive:true});
    await initialize?.();
    const database = new AppDatabase(file);
    try {
        await migrateDatabase(database.db,root,key);
        await migrateHostFiles(root,key);
        if(finish){
            // 旧版队列曾经写入明文，普通 UPDATE 无法回收已删除记录占用的页面。
            database.db.exec('VACUUM');
            if(database.db.prepare('PRAGMA wal_checkpoint(TRUNCATE)').get()?.busy!==0)throw Error('WEB_DATA_KEY_MIGRATION_BUSY');
            await finish();
        }
        if (!input) return key;
        const {source, digest} = input;
        const db = database.db;
        db.exec('BEGIN IMMEDIATE');
        try {
            db.exec('CREATE TABLE IF NOT EXISTS web_backup_imports(digest TEXT PRIMARY KEY)');
            if (!db.prepare('SELECT 1 FROM web_backup_imports WHERE digest=?').get(digest)) {
                await preparePrivateBackup(db, source, validatePrivateState);
                const secrets = source.tavernConnectionSecrets === undefined ? undefined :
                    await new TavernConnections(db).prepareEncryptedSecrets(source.tavernConnectionSecrets);
                importBackup(db, source, secrets);
                db.prepare('INSERT INTO web_backup_imports VALUES(?)').run(digest);
                if (db.prepare("SELECT 1 FROM sqlite_schema WHERE type='table' AND name='park_progress_events'").get()) {
                    db.exec("INSERT INTO park_progress_events(payload) VALUES('null'); DELETE FROM park_progress_events WHERE revision<=(SELECT max(revision)-256 FROM park_progress_events)");
                }
            }
            db.exec('COMMIT');
        } catch (error) {
            db.exec('ROLLBACK');
            throw error;
        }
    } finally {
        database.close();
    }
    return key;
}

async function main() {
    const root = resolve(process.env.DATA_DIR ?? 'data');
    const file = resolve(process.env.WEB_DB_PATH ?? join(root, 'web.sqlite'));
    const downloads = resolve(process.env.DOWNLOAD_DIR ?? join(root, 'downloads'));
    if (process.argv.length > 3) throw new Error('invalid_arguments');
    await prepareWebVolume(root, file, downloads, process.argv[2]);
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
    main().catch(error => {
        const code = error instanceof Error && /^WEB_DATA_KEY_[A-Z_]+$/.test(error.message) ? error.message : error instanceof Error && error.message === 'missing_web_database' ? 'missing_web_database' : 'import_failed';
        process.stderr.write('event=web_volume code=' + code + '\n');
        process.exitCode = 1;
    });
}
