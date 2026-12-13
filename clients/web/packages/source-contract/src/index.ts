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
  const store=data as Record<string,unknown>;
  let changed=false;
  for(const path of retiredStoreFields[source]!){
    const parent=path.length===2?store[path[0]]:store;
    const field=path.length===2?path[1]:path[0];
    if(!parent||typeof parent!=='object'||!Object.hasOwn(parent,field))continue;
    delete (parent as Record<string,unknown>)[field];
    changed=true;
  }
  return changed;
}
