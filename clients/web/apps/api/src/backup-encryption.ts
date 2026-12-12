// HPENC001 只包装已有 JSON 或 gzip 归档。头部绑定密钥类型、格式、盐和随机数，
// 解密并通过认证后才允许解析归档。自动备份仅能在持有原卷外密钥的实例中恢复。
import {createCipheriv,createDecipheriv,pbkdf2,randomBytes} from 'node:crypto';
import {promisify} from 'node:util';

const derive=promisify(pbkdf2);
const magic=Buffer.from('HPENC001');
const headerBytes=38;

export function encryptedBackup(bytes:Buffer){
  return bytes.subarray(0,magic.length).equals(magic);
}

// 口令按原始 UTF-8 字节处理，跨端不能 trim 或改写 Unicode。
async function material(secret:string|Buffer,salt:Buffer){
  if(Buffer.isBuffer(secret))return secret;
  if(!secret)throw Error('missing_backup_password');
  return derive(secret,salt,600000,32,'sha256');
}

export async function sealBackup(bytes:Buffer,format:'parkbak'|'json',secret:string|Buffer){
  const salt=randomBytes(16),iv=randomBytes(12);
  const header=Buffer.concat([magic,Buffer.from([typeof secret==='string'?1:2,format==='parkbak'?1:2]),salt,iv]);
  const cipher=createCipheriv('aes-256-gcm',await material(secret,salt),iv);
  cipher.setAAD(header);
  return Buffer.concat([header,cipher.update(bytes),cipher.final(),cipher.getAuthTag()]);
}

export async function openBackup(bytes:Buffer,password:unknown,localKey:Buffer){
  if(!encryptedBackup(bytes)||bytes.length<headerBytes+16||![1,2].includes(bytes[9]!))throw Error('invalid_backup');
  const header=bytes.subarray(0,headerBytes);
  const secret=bytes[8]===2?localKey:bytes[8]===1&&typeof password==='string'?password:'';
  const key=await material(secret,header.subarray(10,26));
  const decipher=createDecipheriv('aes-256-gcm',key,header.subarray(26));
  decipher.setAAD(header);
  decipher.setAuthTag(bytes.subarray(-16));
  return Buffer.concat([decipher.update(bytes.subarray(headerBytes,-16)),decipher.final()]);
}
