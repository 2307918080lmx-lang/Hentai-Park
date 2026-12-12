// 由宿主写入和备份恢复共用清理规则，旧插件也不能重新保存退役字段。
// 站点与两级字段路径来自应用内置清单。
import {retiredStoreFields} from './public-contract.js';
export * from './types.js';
export * from './public-contract.js';
export * from './validation.js';
export * from './diagnostics.js';

// 只修改传入的私有副本，返回是否需要重写已持久化的旧数据。
export function stripRetiredFields(source:string,data:unknown):boolean {
  if(!Object.hasOwn(retiredStoreFields,source)||!data||typeof data!=='object')return false;
  const [group,field]=retiredStoreFields[source]!;
  const entry=(data as Record<string,unknown>)[group];
  if(!entry||typeof entry!=='object'||!Object.hasOwn(entry,field))return false;
  delete (entry as Record<string,unknown>)[field];
  return true;
}
