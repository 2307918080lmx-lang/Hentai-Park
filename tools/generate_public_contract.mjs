// 从公共契约生成 Web 领域模型及插件协议常量，避免多处维护仓库地址。
import {readFile,writeFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
import {join} from 'node:path';

const root=fileURLToPath(new URL('..',import.meta.url));
const contract=JSON.parse(await readFile(join(root,'assets/public-contract.json'),'utf8'));
// 持久化清理规则只随应用构建更新，运行时不接受远程清单覆盖。
const {retiredStoreFields}=JSON.parse(await readFile(join(root,'assets/sources/index.json'),'utf8'));
const q=value=>JSON.stringify(value);
const ts=`/** Generated from ../../../assets/public-contract.json. Do not edit values here. */\nexport const sourceProtocol = ${JSON.stringify(contract.sourceProtocol)} as const;\nexport const domainOrder: readonly string[] = ${JSON.stringify(contract.domains.order)};\nexport const domainDimension = ${JSON.stringify(contract.domains.dimension)} as const;\nexport const domainMedia = ${JSON.stringify(contract.domains.media)} as const;\nexport const languages = ${JSON.stringify(Object.fromEntries(contract.languages.map(item=>[item.id,{name:item.name,translationId:item.translationId}])))} as const;\nexport const officialRepositories = ${JSON.stringify(contract.officialRepositories)} as const;\nexport type PublicLanguage = keyof typeof languages;\nexport type PublicMediaKind = typeof sourceProtocol.mediaKinds[number];\nexport type PublicCategory = typeof sourceProtocol.categories[number];\n`;
await writeFile(join(root,'clients/web/packages/domain-model/src/public-contract.ts'),ts,'utf8');
await writeFile(join(root,'clients/web/packages/source-contract/src/public-contract.ts'),`/** Generated from assets/public-contract.json and assets/sources/index.json. */\nexport const retiredStoreFields: Readonly<Record<string,readonly (readonly [string] | readonly [string,string])[]>> = ${JSON.stringify(retiredStoreFields)};\nexport const sourceContract = ${JSON.stringify(contract.sourceProtocol)} as const;\n`,'utf8');
