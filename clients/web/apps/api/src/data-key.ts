// Web 私密状态的读写边界。启动先核验卷外密钥，再迁移文件和数据库。
// 主密钥只在进程内使用，密文绑定用途及站点，认证失败时不尝试按明文读取。
import {createCipheriv,createDecipheriv,randomBytes,randomUUID,hkdfSync} from 'node:crypto';
import {homedir} from 'node:os';
import {createHash} from 'node:crypto';
import {mkdir,open,readFile,realpath,stat,writeFile,rename,unlink,readdir} from 'node:fs/promises';
import {join,resolve,relative,isAbsolute,sep} from 'node:path';
import {DatabaseSync} from 'node:sqlite';

import {
  // 只解析包含退役字段规则的站点状态。
  retiredStoreFields,
  // 清理历史记录以及尚未更新的插件写入的字段。
  stripRetiredFields,
} from '@hentai-park/source-contract';

const prefix='hp1:';
const bindings=new WeakMap<DatabaseSync,VolumeKey>();

function missing(error:unknown){return (error as NodeJS.ErrnoException).code==='ENOENT';}

// 通过同一数据库连接取得对应卷的密钥，多个实例互不共享。
export function volumeKey(db:DatabaseSync){
  let key=bindings.get(db);
  if(!key){
    if(db.prepare('PRAGMA database_list').all().some(row=>row.name==='main'&&row.file)) throw Error('WEB_DATA_KEY_REQUIRED');
    // 纯内存数据库没有持久化卷。
    key=new VolumeKey(randomBytes(32));
    key.bind(db);
  }
  return key;
}

// 旧库待恢复账号和宿主文件都使用 data 保存插件状态。
function sanitized(purpose:string,value:string){
  const source=/^(?:host|account_json):(.+)$/.exec(purpose)?.[1];
  if(!source||!Object.hasOwn(retiredStoreFields,source))return value;
  const state=JSON.parse(value);
  return stripRetiredFields(source,state?.data)?JSON.stringify(state):value;
}

export class VolumeKey {
  constructor(private readonly master:Buffer){}
  bind(db:DatabaseSync){bindings.set(db,this);}
  backupKey(){return Buffer.from(hkdfSync('sha256',this.master,'','park-web-automatic-backup',32));}

  seal(purpose:string,value:string){
    const iv=randomBytes(12);
    const cipher=createCipheriv('aes-256-gcm',this.master,iv);
    cipher.setAAD(Buffer.from(purpose));
    const bytes=Buffer.concat([iv,cipher.update(sanitized(purpose,value),'utf8'),cipher.final(),cipher.getAuthTag()]);
    return prefix+bytes.toString('base64');
  }

  open(purpose:string,encoded:string){
    if(!encoded.startsWith(prefix)) throw Error('WEB_DATA_KEY_FORMAT');
    const bytes=Buffer.from(encoded.slice(prefix.length),'base64');
    if(bytes.length<28) throw Error('WEB_DATA_KEY_FORMAT');
    const cipher=createDecipheriv('aes-256-gcm',this.master,bytes.subarray(0,12));
    cipher.setAAD(Buffer.from(purpose));
    cipher.setAuthTag(bytes.subarray(-16));
    return Buffer.concat([cipher.update(bytes.subarray(12,-16)),cipher.final()]).toString('utf8');
  }
}

// 迁移前识别漏复制验证文件的加密卷，不能用本次输入的密钥重新绑定旧数据。
async function alreadyEncrypted(root:string,database:string){
  for(const subdir of ['automatic-backups','private']){
    const dir=join(root,subdir);
    const files=await readdir(dir).catch(e=>{if(missing(e))return [];throw e;});
    if(subdir==='automatic-backups'){
      if(files.some(name=>name.endsWith('.hpenc')))return true;
      continue;
    }
    for(const name of files.filter(name=>name.endsWith('.json'))){
      const handle=await open(join(dir,name),'r');
      try{
        const head=Buffer.alloc(prefix.length);
        await handle.read(head,0,head.length,0);
        if(head.toString()===prefix)return true;
      }finally{await handle.close();}
    }
  }
  if(!await stat(database).catch(e=>{if(missing(e))return;throw e;}))return false;
  const db=new DatabaseSync(database,{readOnly:true});
  try{
    for(const [table,field] of [['source_accounts','account_json'],['source_settings','settings_json'],['tavern_connections','secret_cipher']]){
      if(db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?").get(table)&&
        db.prepare(`SELECT 1 FROM ${table} WHERE ${field} LIKE 'hp1:%' LIMIT 1`).get())return true;
    }
    return false;
  }finally{db.close();}
}

// Compose mounts a separate persistent directory. Never replace a missing key on a bound volume.
async function volumeKeyFile(root:string,downloads:string,database:string,local:boolean){
  if(process.env.WEB_DATA_KEY_FILE) return process.env.WEB_DATA_KEY_FILE;
  const id=createHash('sha256').update(resolve(root)).digest('hex');
  const dir=process.env.WEB_DATA_KEY_DIR || (local ? join(homedir(),'.hentai-park','web-keys',id) : '');
  if(!dir) throw Error('WEB_DATA_KEY_REQUIRED');
  const path=join(dir,'instance.key');
  if(await stat(path).catch(e=>{if(!missing(e))throw e;})) return path;
  if(await stat(join(root,'.park-key-check')).catch(e=>{if(!missing(e))throw e;}) ||
     await alreadyEncrypted(root,database)) throw Error('WEB_DATA_KEY_REQUIRED');
  await mkdir(dir,{recursive:true,mode:0o700});
  const target=await realpath(dir);
  for(const base of [root,downloads]){
    const canonical=await realpath(base).catch(e=>{if(missing(e))return resolve(base);throw e;});
    const rel=relative(canonical,target);
    if(!isAbsolute(rel)&&rel!=='..'&&!rel.startsWith('..'+sep)) throw Error('WEB_DATA_KEY_INVALID');
  }
  try {await writeFile(path,randomBytes(32),{mode:0o600,flag:'wx',flush:true});}
  catch(e){if((e as NodeJS.ErrnoException).code!=='EEXIST')throw e;}
  return path;
}

export async function loadVolumeKey(root:string,downloads:string,database:string,local:boolean){
  const path=await volumeKeyFile(root,downloads,database,local);
  let key:VolumeKey;
  try{
    const file=await realpath(path);
    const info=await stat(file);
    if(!info.isFile()||info.size!==32||info.nlink!==1) throw Error();
    for(const dir of [root,downloads]){
      const canonical=await realpath(dir).catch(error=>{if(missing(error))return resolve(dir);throw error;});
      const rel=relative(canonical,file);
      if(!isAbsolute(rel)&&rel!=='..'&&!rel.startsWith('..'+sep)) throw Error();
    }
    const bytes=await readFile(file);
    if(bytes.length!==32) throw Error();
    key=new VolumeKey(bytes);
  }catch{throw Error('WEB_DATA_KEY_INVALID');}
  const marker=join(root,'.park-key-check');

  // 旧库迁移中断后仍要清除空闲页，直至回收和 WAL 截断都成功才替换标记。
  const finish=async()=>{
    const temp=marker+'.'+randomUUID()+'.tmp';
    try{
      await writeFile(temp,key.seal('volume','park-web'),{flag:'wx',mode:0o600,flush:true});
      await rename(temp,marker);
    }catch(error){await unlink(temp).catch(()=>{});throw error;}
  };
  try{
    const proof=key.open('volume',await readFile(marker,'utf8'));
    if(proof==='park-web-migrating')return {key,finish};
    if(proof!=='park-web')throw Error();
  }catch(error){
    if(!missing(error)) throw Error('WEB_DATA_KEY_MISMATCH');
    if(await alreadyEncrypted(root,database))throw Error('WEB_DATA_KEY_MARKER_MISSING');
    const legacy=await stat(database).then(info=>info.size>0).catch(e=>{if(missing(e))return false;throw e;});
    const proof=key.seal('volume',legacy?'park-web-migrating':'park-web');
    return {key,initialize:async()=>writeFile(marker,proof,{flag:'wx',mode:0o600,flush:true}),finish:legacy?finish:undefined};
  }
  return {key};
}

// 每个文件独立原子替换。已完成的文件在中断重启后只做认证。
export async function migrateHostFiles(root:string,key:VolumeKey){
  const dir=join(root,'private');
  const entries=await readdir(dir,{withFileTypes:true}).catch(error=>{if(missing(error))return [];throw error;});
  for(const entry of entries){
    if(!/^[A-Za-z0-9_-]+\.json$/.test(entry.name))continue;
    if(!entry.isFile())throw Error('invalid_private_file');
    const file=join(dir,entry.name),purpose='host:'+entry.name.slice(0,-5);
    const body=await readFile(file,'utf8');
    const plain=body.startsWith(prefix)?key.open(purpose,body):body;
    if(plain!==body&&sanitized(purpose,plain)===plain)continue;
    const parsed=JSON.parse(plain);
    if(!parsed?.cookies)throw Error('invalid_private_state');
    if(!parsed.settingsUpdatedAt)parsed.settingsUpdatedAt=(await stat(file)).mtime.toISOString();
    const temp=file+'.'+randomUUID()+'.tmp';
    try{
      await writeFile(temp,key.seal(purpose,JSON.stringify(parsed)),{mode:0o600,flag:'wx',flush:true});
      await rename(temp,file);
    }catch(error){await unlink(temp).catch(()=>{});throw error;}
  }
}

// 旧卷内模型密钥仅用于一次性解密。事务提交后再清理旧密钥，支持断点重启。
export async function migrateDatabase(db:DatabaseSync,root:string,key:VolumeKey){
  key.bind(db);
  const path=join(root,'tavern-private','key');
  const legacy=await readFile(path).catch(error=>{if(missing(error))return;throw error;});
  db.exec('BEGIN IMMEDIATE');
  try{
    for(const row of db.prepare("SELECT connection_id,key_endpoint,secret_cipher FROM tavern_connections WHERE secret_cipher<>''").all()){
      const aad=JSON.stringify([row.connection_id,row.key_endpoint]),purpose='model:'+aad;
      const stored=String(row.secret_cipher);
      if(stored.startsWith(prefix)){key.open(purpose,stored);continue;}
      if(!legacy||legacy.length!==32)throw Error('missing_legacy_model_key');
      const record=JSON.parse(stored);
      const iv=Buffer.from(record.iv,'base64'),tag=Buffer.from(record.tag,'base64');
      if(iv.length!==12||tag.length!==16)throw Error('invalid_legacy_model_key');
      const decipher=createDecipheriv('aes-256-gcm',legacy,iv);
      decipher.setAAD(Buffer.from(aad));
      decipher.setAuthTag(tag);
      const value=Buffer.concat([decipher.update(Buffer.from(record.data,'base64')),decipher.final()]).toString('utf8');
      const encrypted=key.seal(purpose,value);
      if(key.open(purpose,encrypted)!==value)throw Error('model_key_migration_failed');
      db.prepare('UPDATE tavern_connections SET secret_cipher=? WHERE connection_id=?').run(encrypted,row.connection_id!);
    }
    for(const [table,field] of [['source_accounts','account_json'],['source_settings','settings_json']] as const){
      for(const row of db.prepare(`SELECT source,${field} FROM ${table}`).all()){
        const body=String(row[field]),purpose=field+':'+row.source;
        const plain=body.startsWith(prefix)?key.open(purpose,body):body;
        if(plain!==body&&sanitized(purpose,plain)===plain)continue;
        JSON.parse(plain);
        db.prepare(`UPDATE ${table} SET ${field}=? WHERE source=?`).run(key.seal(purpose,plain),row.source!);
      }
    }
    db.exec('COMMIT');
  }catch(error){db.exec('ROLLBACK');throw error;}
  if(legacy)await unlink(path);
}
