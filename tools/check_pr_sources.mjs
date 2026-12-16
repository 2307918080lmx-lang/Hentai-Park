import { execFileSync } from 'node:child_process';
import { isCommit, isSourceKey } from './publish_common.mjs';

function git(...args) {
  return execFileSync('git', ['--no-replace-objects', ...args], { encoding: 'utf8' });
}

const index = 'assets/sources/index.json';
function sourceKeys(revision) {
  const raw = git('cat-file', 'blob', `${revision}:${index}`);
  let sources;
  try {
    sources = JSON.parse(raw)?.sources;
  } catch {
    throw new Error(`${index} 不是有效的 JSON`);
  }
  if (!Array.isArray(sources)) throw new Error(`${index} 缺少 sources 数组`);
  const keys = new Set();
  for (const entry of sources) {
    if (!isSourceKey(entry?.key) || entry.file !== `${entry.key}.js`) {
      throw new Error(`${index} 中每个插件都必须保留有效的 key 和对应的 <key>.js 文件名`);
    }
    if (keys.has(entry.key)) throw new Error(`${index} 存在重复插件 ${entry.key}`);
    keys.add(entry.key);
  }
  return keys;
}

const [base, head] = process.argv.slice(2);
if (!isCommit(base) || !isCommit(head)) throw new Error('请传入目标分支和 PR 的完整提交 SHA');

// Compare only the PR's net changes, even if main gained or retired sites since the fork.
const start = git('merge-base', base, head).trim();
const changes = git('diff', '--no-renames', '--diff-filter=ADT', '--name-status', start, head, '--',
  index, ':(icase)assets/sources/*.js', ':(icase)assets/sources/*.[cm]js');
if (changes) {
  console.error('PR 只能修改已有站点插件，禁止新增、删除、移动、重命名或更换文件类型。');
  console.error(changes.trimEnd());
  process.exitCode = 1;
} else {
  const before = sourceKeys(start);
  const after = sourceKeys(head);
  for (const key of before) {
    if (!after.has(key)) {
      console.error(`PR 禁止从清单删除站点插件 ${key}`);
      process.exitCode = 1;
    }
  }
  for (const key of after) {
    if (!before.has(key)) {
      console.error(`PR 禁止向清单新增站点插件 ${key}`);
      process.exitCode = 1;
    }
  }
}
