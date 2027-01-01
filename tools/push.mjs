// Pushes the working tree to GitHub using the Git Data API, so the build can
// run on GitHub Actions without a local git installation.
//
//   GH_TOKEN=... node tools/push.mjs [--message "msg"] [--repo tuberl]

import { readdirSync, readFileSync, statSync } from 'node:fs';
import { join, relative, sep } from 'node:path';

const token = process.env.GH_TOKEN;
if (!token) {
  console.error('GH_TOKEN is required');
  process.exit(2);
}

const args = process.argv.slice(2);
const getArg = (name, fallback) => {
  const i = args.indexOf(name);
  return i >= 0 && args[i + 1] ? args[i + 1] : fallback;
};

const repoName = getArg('--repo', 'tuberl');
const message = getArg('--message', 'tuberl: TCP <-> UDP/KCP tunnel and Fabric client');
const root = join(import.meta.dirname, '..');

const IGNORED_DIRS = new Set(['.git', 'build', '.gradle', 'out', 'run', 'logs', 'dist', 'node_modules', '.idea']);
const IGNORED_FILES = new Set(['.DS_Store']);

function walk(dir, out = []) {
  for (const entry of readdirSync(dir)) {
    const full = join(dir, entry);
    const stat = statSync(full);
    if (stat.isDirectory()) {
      if (IGNORED_DIRS.has(entry)) continue;
      walk(full, out);
    } else {
      if (IGNORED_FILES.has(entry)) continue;
      out.push(full);
    }
  }
  return out;
}

async function api(path, options = {}) {
  const response = await fetch(`https://api.github.com${path}`, {
    ...options,
    headers: {
      Authorization: `token ${token}`,
      Accept: 'application/vnd.github+json',
      'User-Agent': 'tuberl-push',
      ...(options.headers || {}),
    },
  });
  const text = await response.text();
  const body = text ? JSON.parse(text) : null;
  if (!response.ok) {
    const error = new Error(`${options.method || 'GET'} ${path} -> ${response.status}: ${text.slice(0, 400)}`);
    error.status = response.status;
    throw error;
  }
  return body;
}

const user = await api('/user');
const owner = user.login;
console.log(`user: ${owner}`);

try {
  await api('/user/repos', {
    method: 'POST',
    body: JSON.stringify({
      name: repoName,
      description: 'Minecraft Java TCP <-> UDP/KCP P2P tunnel and Fabric client mod',
      private: false,
      has_issues: false,
      has_wiki: false,
      has_projects: false,
    }),
  });
  console.log(`created repository ${owner}/${repoName}`);
} catch (e) {
  if (e.status !== 422) throw e;
  console.log(`repository ${owner}/${repoName} already exists`);
}

const base = `/repos/${owner}/${repoName}`;

// The Git Data API refuses to create blobs in a repository that has no commit
// yet, so bootstrap it with one tiny file through the contents API first.
const repoInfo = await api(base);
let branch = repoInfo.default_branch || 'main';
let parents = [];
try {
  const ref = await api(`${base}/git/ref/heads/${branch}`);
  parents = [ref.object.sha];
} catch (e) {
  // an empty repository answers 409 instead of 404 for a missing ref
  if (e.status !== 404 && e.status !== 409) throw e;
  await api(`${base}/contents/.bootstrap`, {
    method: 'PUT',
    body: JSON.stringify({
      message: 'initialise repository',
      content: Buffer.from('tuberl\n').toString('base64'),
    }),
  });
  const ref = await api(`${base}/git/ref/heads/${branch}`);
  parents = [ref.object.sha];
  console.log('bootstrapped empty repository');
}

const files = walk(root).sort();

const tree = [];
for (const file of files) {
  const rel = relative(root, file).split(sep).join('/');
  const content = readFileSync(file);
  const blob = await api(`${base}/git/blobs`, {
    method: 'POST',
    body: JSON.stringify({ content: content.toString('base64'), encoding: 'base64' }),
  });
  tree.push({ path: rel, mode: '100644', type: 'blob', sha: blob.sha });
  console.log(`  blob ${rel} (${content.length} bytes)`);
}

const newTree = await api(`${base}/git/trees`, {
  method: 'POST',
  body: JSON.stringify({ tree }),
});

const commit = await api(`${base}/git/commits`, {
  method: 'POST',
  body: JSON.stringify({ message, tree: newTree.sha, parents }),
});
console.log(`commit ${commit.sha}`);

if (parents.length === 0) {
  await api(`${base}/git/refs`, {
    method: 'POST',
    body: JSON.stringify({ ref: `refs/heads/${branch}`, sha: commit.sha }),
  });
} else {
  await api(`${base}/git/refs/heads/${branch}`, {
    method: 'PATCH',
    body: JSON.stringify({ sha: commit.sha, force: false }),
  });
}

console.log(`pushed: https://github.com/${owner}/${repoName}`);
