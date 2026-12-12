// 模型密钥使用卷外密钥加密，绑定连接和服务地址，避免跨连接复用。
// 取得当前实例的加密能力，不再在数据卷中创建密钥。
import {volumeKey} from './data-key.js';
import {randomUUID} from 'node:crypto';
import type {DatabaseSync} from 'node:sqlite';
import {contentError,contentObject,contentText} from './content-model.js';
import {tavernSettings} from './tavern-prompt.js';
type Row=Record<string,unknown>;
export function normalizeConnectionEndpoint(value:unknown){let url:URL;try{url=new URL(contentText(value,2048).trim());}catch{throw contentError('BAD_REQUEST',400);}const local=['localhost','127.0.0.1','[::1]'].includes(url.hostname.toLowerCase());if(!url.hostname||url.username||url.password||url.search||url.hash||url.protocol!=='https:'&&!(url.protocol==='http:'&&local))throw contentError('BAD_REQUEST',400);return url.href.replace(/\/+$/,'');}
function secret(value:unknown){const key=contentText(value,4096,true);if(/[\u0000-\u001f\u007f]/.test(key))throw contentError('BAD_REQUEST',400);return key;}
export function validateConnectionSecrets(input:unknown){if(!Array.isArray(input)||input.length>1000)throw contentError('BAD_REQUEST',400);const ids=new Set<string>();return input.map(value=>{const row=contentObject(value),id=contentText(row.connection_id,128),key=secret(row.api_key),endpoint=key?normalizeConnectionEndpoint(row.key_endpoint):row.key_endpoint===''?'':normalizeConnectionEndpoint(row.key_endpoint);if(ids.has(id)||key&&!endpoint.startsWith('https:')||!Number.isSafeInteger(row.version)||Number(row.version)<1||typeof row.updated_at!=='string'||!Number.isFinite(Date.parse(row.updated_at)))throw contentError('BAD_REQUEST',400);ids.add(id);return {connection_id:id,api_key:key,key_endpoint:endpoint,updated_at:row.updated_at,version:Number(row.version)};});}
/** One independent encrypted credential store; plugin accounts and ordinary settings never hold model keys. */
export class TavernConnections{
 constructor(private readonly db:DatabaseSync,private readonly allowLoopback=false){}
 async ready(){volumeKey(this.db);}
 private async encrypt(id:string,endpoint:string,value:string){
   return value?volumeKey(this.db).seal('model:'+JSON.stringify([id,endpoint]),value):'';
 }
 private async decrypt(id:string,endpoint:string,encoded:string){
   if(!encoded)return '';
   try{return secret(volumeKey(this.db).open('model:'+JSON.stringify([id,endpoint]),encoded));}
   catch{throw contentError('CONFIG',500);}
 }
 private row(id:string){const row=this.db.prepare('SELECT * FROM tavern_connections WHERE connection_id=?').get(id);if(!row)throw contentError('NOT_FOUND',404);return row;}
 private present(row:Row){return {connectionId:row.connection_id,endpoint:row.endpoint,model:row.model,temperature:row.temperature,maxTokens:row.max_tokens,contextTokens:row.context_tokens,systemPrompt:String(row.system_prompt??''),hasKey:!!row.secret_cipher&&row.key_endpoint===row.endpoint,usable:this.allowLoopback||!String(row.endpoint).startsWith('http:'),updatedAt:row.updated_at,version:row.version};}
 list(){return this.db.prepare('SELECT * FROM tavern_connections ORDER BY updated_at DESC').all().map(row=>this.present(row));}
 get(id:string){return this.present(this.row(id));}
 async save(input:Row){
  const id=input.connectionId===undefined?randomUUID():contentText(input.connectionId,128),prior=this.db.prepare('SELECT * FROM tavern_connections WHERE connection_id=?').get(id),endpoint=normalizeConnectionEndpoint(input.endpoint),model=contentText(input.model,200).trim(),settings=tavernSettings(input);if(!model||prior&&Number(input.version)!==Number(prior.version))throw contentError('CONFLICT',409);if(endpoint.startsWith('http:')&&!this.allowLoopback)throw contentError('LOCAL_AI_DISABLED',403);
  let encoded=String(prior?.secret_cipher??''),binding=String(prior?.key_endpoint??'');if(prior?.endpoint!==endpoint||input.clearKey===true){encoded='';binding='';}if(input.apiKey!==undefined&&secret(input.apiKey)){if(endpoint.startsWith('http:'))throw contentError('INSECURE_KEY',400);binding=endpoint;encoded=await this.encrypt(id,binding,secret(input.apiKey));}const now=new Date().toISOString();
  const sysPrompt=settings.systemPrompt!==undefined?String(settings.systemPrompt):String(prior?.system_prompt??'');
  const hasSysCol=this.db.prepare('PRAGMA table_info(tavern_connections)').all().some(col=>(col as {name?:string}).name==='system_prompt');
  const write=hasSysCol?this.db.prepare('INSERT INTO tavern_connections(connection_id,endpoint,model,temperature,max_tokens,context_tokens,secret_cipher,key_endpoint,system_prompt,updated_at,version) VALUES(?,?,?,?,?,?,?,?,?,?,1) ON CONFLICT(connection_id) DO UPDATE SET endpoint=excluded.endpoint,model=excluded.model,temperature=excluded.temperature,max_tokens=excluded.max_tokens,context_tokens=excluded.context_tokens,secret_cipher=excluded.secret_cipher,key_endpoint=excluded.key_endpoint,system_prompt=excluded.system_prompt,updated_at=excluded.updated_at,version=tavern_connections.version+1 WHERE tavern_connections.version=?'):this.db.prepare('INSERT INTO tavern_connections(connection_id,endpoint,model,temperature,max_tokens,context_tokens,secret_cipher,key_endpoint,updated_at,version) VALUES(?,?,?,?,?,?,?,?,?,1) ON CONFLICT(connection_id) DO UPDATE SET endpoint=excluded.endpoint,model=excluded.model,temperature=excluded.temperature,max_tokens=excluded.max_tokens,context_tokens=excluded.context_tokens,secret_cipher=excluded.secret_cipher,key_endpoint=excluded.key_endpoint,updated_at=excluded.updated_at,version=tavern_connections.version+1 WHERE tavern_connections.version=?');
  const result=hasSysCol?write.run(id,endpoint,model,Number(settings.temperature??.8),Number(settings.maxTokens??1024),Number(settings.contextTokens??32768),encoded,binding,sysPrompt,now,Number(input.version??0)):write.run(id,endpoint,model,Number(settings.temperature??.8),Number(settings.maxTokens??1024),Number(settings.contextTokens??32768),encoded,binding,now,Number(input.version??0));if(result.changes!==1)throw contentError('CONFLICT',409);return this.get(id);
 }
 remove(id:string,version:number){const result=this.db.prepare('DELETE FROM tavern_connections WHERE connection_id=? AND version=?').run(id,version);if(result.changes!==1)throw contentError('CONFLICT',409);return {deleted:true};}
 async credentials(id:string){const row=this.row(id);if(String(row.endpoint).startsWith('http:')&&!this.allowLoopback)throw contentError('LOCAL_AI_DISABLED',403);const apiKey=row.key_endpoint===row.endpoint?await this.decrypt(id,String(row.key_endpoint),String(row.secret_cipher)):'';return {...this.present(row),apiKey};}
 async exportSecrets(){const result=[];for(const row of this.db.prepare('SELECT * FROM tavern_connections ORDER BY connection_id').all())result.push({connection_id:String(row.connection_id),api_key:await this.decrypt(String(row.connection_id),String(row.key_endpoint),String(row.secret_cipher)),key_endpoint:String(row.key_endpoint),updated_at:String(row.updated_at),version:Number(row.version)});return result;}
 async prepareEncryptedSecrets(input:unknown){const rows=validateConnectionSecrets(input),result=[];for(const row of rows)result.push({connection_id:row.connection_id,secret_cipher:await this.encrypt(row.connection_id,row.key_endpoint,row.api_key),key_endpoint:row.key_endpoint,updated_at:row.updated_at,version:row.version});return result;}
}
