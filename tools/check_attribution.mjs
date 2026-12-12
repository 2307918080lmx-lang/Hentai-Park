import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';

function git(...args) {
  return execFileSync('git', ['--no-replace-objects', ...args], {
    encoding: 'utf8',
    maxBuffer: 64 * 1024 * 1024,
  });
}

const githubBots = new Map([
  ['github-actions[bot]', '41898282'],
  ['dependabot[bot]', '49699333'],
]);

const agentNames = new Set([
  'claude', 'claudecode', 'anthropic', 'codex', 'openai', 'chatgpt', 'gpt', 'dot', 'dots',
  'copilot', 'githubcopilot', 'cursor', 'cursoragent', 'devin', 'devinai', 'cognition',
  'gemini', 'geminicli', 'jules', 'antigravity', 'googlejules', 'amazonq', 'kiro',
  'windsurf', 'codeium', 'cascade', 'aider', 'cline', 'roocode', 'opencode', 'openhands',
  'allhands', 'augment', 'augmentcode', 'coderabbit', 'qwen', 'qwencode', 'trae', 'amp',
  'ampcode', 'kilo', 'kilocode', 'factorydroid', 'deepseek', 'replitagent', 'tabnine',
  'ai', 'llm', 'agent', 'assistant', 'bot', 'bots', 'robot', 'automation', 'automated',
  'dependabot', 'githubactions', 'renovate', 'mergify', 'snykbot', 'autofix', 'gptbot',
  'sweagent', 'swebench', 'autogpt', 'openclaw', 'clawdbot', 'moltbot', 'manus', 'grok',
]);

function normalize(value) {
  return value.normalize('NFKC').replace(/\p{Default_Ignorable_Code_Point}/gu, '').toLowerCase();
}

function automated(value) {
  const words = normalize(value).split(/[^a-z0-9]+/).filter(Boolean);
  const joined = words.join('');
  return words.some(word => agentNames.has(word.replace(/\d+$/, '')))
    || agentNames.has(joined)
    || /(?:bot|bots|agent|assistant|automation)\d*$/.test(joined)
    || /^(?:claude|codex|copilot|chatgpt|gemini|cursor|dots?)(?:ai|cli|code|bot|agent|assistant|\d)/.test(joined)
    || /机器人|智能体|人工智能|🤖/u.test(value);
}

function reject(label, role, reason) {
  console.error(label + ': ' + role + ' ' + reason);
  process.exitCode = 1;
}

function identity(label, role, raw) {
  const match = /^([^<>]+)<([^<>\s@]+@[^<>\s@]+)>(?: \d+ [+-]\d{4})?$/.exec(raw.trim());
  if (!match || !match[1].trim()) {
    reject(label, role, 'requires a name and email.');
    return;
  }
  const name = match[1].trim();
  const email = match[2].toLowerCase();
  const botId = githubBots.get(name);
  const service = (botId && email === botId + '+' + name + '@users.noreply.github.com')
    || (role === 'committer' && name === 'GitHub' && email === 'noreply@github.com');
  const [local, domain] = email.split('@');
  if (!service && (automated(name) || automated(local) || automated(domain.replace(/\.[^.]+$/, ''))
      || email === 'noreply@github.com' || domain === 'all-hands.dev'
      || /^(?:41898282|49699333|175728472|198982749|267193182|158243242|185244137)\+/.test(local)
        && domain === 'users.noreply.github.com')) {
    reject(label, role, 'uses a reserved or automated identity.');
  }
  return { role, email, service };
}

function check(label, author, committer, message) {
  const authors = [identity(label, 'author', author)];
  const trailer = /^[ \t]*co[-_ ]?authored[-_ ]?by[ \t]*:[ \t]*(.*)$/gm;
  for (const match of normalize(message).matchAll(trailer)) {
    authors.push(identity(label, 'co-author', match[1]));
  }
  return { label, authors, committer: identity(label, 'committer', committer) };
}

function verifyAccount(label, identity, actor, signature) {
  if (identity.service) {
    if (identity.email === 'noreply@github.com' && !(signature?.isValid && signature.wasSignedByGitHub)) {
      reject(label, identity.role, 'requires a verified GitHub web signature.');
    }
    return;
  }
  const login = actor?.user?.login;
  if (!login || automated(login)) {
    reject(label, identity.role, 'must link to a personal GitHub account.');
  }
}

function verifyAccounts(commits) {
  if (process.env.GITHUB_EVENT_NAME === 'pull_request_target') {
    const { user } = JSON.parse(readFileSync(process.env.GITHUB_EVENT_PATH, 'utf8')).pull_request;
    const officialBot = user.type === 'Bot' && githubBots.get(user.login) === String(user.id);
    if (!officialBot && (user.type !== 'User' || automated(user.login))) {
      reject('PR', 'author', 'must be a personal account or approved GitHub bot.');
    }
  }
  // Only query immutable commit IDs. Never include names or messages in the query.
  for (let start = 0; start < commits.length; start += 20) {
    const batch = commits.slice(start, start + 20);
    const fields = batch.map(({ label }, i) => `
      c${i}: object(oid: "${label}") {
        ... on Commit {
          authors(first: 100) { nodes { email user { login } } pageInfo { hasNextPage } }
          committer { user { login } }
          signature { isValid wasSignedByGitHub }
        }
      }`).join('\n');
    const query = 'query($owner:String!, $name:String!) { repository(owner:$owner, name:$name) {' + fields + '} }';
    const [owner, name] = process.env.GITHUB_REPOSITORY.split('/');
    const output = execFileSync('gh', ['api', 'graphql', '--input', '-'], {
      input: JSON.stringify({ query, variables: { owner, name } }), encoding: 'utf8',
    });
    const { data, errors } = JSON.parse(output);
    if (errors || !data?.repository) throw new Error('GitHub account lookup failed.');
    batch.forEach(({ label, authors, committer }, i) => {
      const commit = data.repository['c' + i];
      if (!commit || commit.authors.pageInfo.hasNextPage) {
        throw new Error('Incomplete GitHub attribution for ' + label);
      }
      const actors = new Map(commit.authors.nodes.map(actor => [actor.email.toLowerCase(), actor]));
      for (const author of authors) {
        verifyAccount(label, author, actors.get(author.email));
      }
      const emails = new Set(authors.map(author => author.email));
      if (Array.from(actors.keys()).some(email => !emails.has(email))) {
        reject(label, 'co-author', 'has inconsistent GitHub metadata.');
      }
      verifyAccount(label, committer, commit.committer, commit.signature);
    });
  }
}

const [mode, target, base] = process.argv.slice(2);
if (mode === 'commit-msg') {
  check('Commit', git('var', 'GIT_AUTHOR_IDENT'), git('var', 'GIT_COMMITTER_IDENT'),
    readFileSync(target, 'utf8'));
} else if (mode === 'history' && /^[a-f0-9]{40}$/.test(target)) {
  if (git('rev-parse', '--is-shallow-repository').trim() === 'true') {
    throw new Error('Full commit history is required for attribution checks.');
  }
  const revisions = [target];
  if (base !== undefined) {
    if (!/^[a-f0-9]{40}$/.test(base)) throw new Error('Invalid base SHA.');
    revisions.push('^' + base);
  }
  const log = git('log', '--no-show-signature', '-z', '--format=%H%x00%an <%ae>%x00%cn <%ce>%x00%B', ...revisions, '--');
  const fields = log.split('\0');
  const commits = [];
  for (let i = 0; i < fields.length - 1; i += 4) {
    commits.push(check(fields[i], fields[i + 1], fields[i + 2], fields[i + 3]));
  }
  if (base && !process.exitCode) verifyAccounts(commits);
} else {
  throw new Error('Expected commit-msg <file> or history <full commit SHA>.');
}
