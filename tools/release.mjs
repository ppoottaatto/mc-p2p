// Creates a GitHub release and uploads the build outputs as assets.
//
//   GH_TOKEN=... node tools/release.mjs --tag v1.0.0 --notes docs/RELEASE-v1.0.0.md

import { readFileSync, statSync, existsSync } from 'node:fs';
import { join, basename } from 'node:path';

const token = process.env.GH_TOKEN;
if (!token) {
  console.error('GH_TOKEN is required');
  process.exit(2);
}

const args = process.argv.slice(2);
const arg = (name, fallback) => {
  const i = args.indexOf(name);
  return i >= 0 && args[i + 1] ? args[i + 1] : fallback;
};

const owner = 'ppoottaatto';
const repo = 'tuberl';
const tag = arg('--tag', 'v1.0.0');
const version = tag.replace(/^v/, '');
const notesPath = arg('--notes', 'docs/RELEASE-v1.0.0.md');
const replace = args.includes('--replace');
const root = join(import.meta.dirname, '..');
// The mod jar carries the Minecraft version too, e.g. 1.0.1+mc26.3.
const props = readFileSync(join(root, 'gradle.properties'), 'utf8');
const prop = (name) => new RegExp('^' + name + '=(.+)$', 'm').exec(props)[1].trim();
const modVersion = prop('mod_version');
const modVersion12111 = prop('mod_version_12111');
const notes = readFileSync(join(root, notesPath), 'utf8');

const headers = {
  Authorization: `token ${token}`,
  'User-Agent': 'tuberl-release',
  Accept: 'application/vnd.github+json',
};

async function api(url, options = {}) {
  const response = await fetch(url, { ...options, headers: { ...headers, ...(options.headers || {}) } });
  const text = await response.text();
  if (!response.ok) {
    throw new Error(`${options.method || 'GET'} ${url} -> ${response.status}: ${text.slice(0, 500)}`);
  }
  return text ? JSON.parse(text) : null;
}

// Reuse an existing release for the tag, otherwise create it.
let release = null;
try {
  release = await api(`https://api.github.com/repos/${owner}/${repo}/releases/tags/${tag}`);
  console.log(`release ${tag} already exists (id ${release.id})`);
} catch (e) {
  if (!String(e.message).includes('404')) throw e;
  release = await api(`https://api.github.com/repos/${owner}/${repo}/releases`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      tag_name: tag,
      name: `tuberl ${tag}`,
      body: notes,
      draft: false,
      prerelease: false,
    }),
  });
  console.log(`created release ${tag} (id ${release.id})`);
}

// The release carries only the forwarder and the mod.
const assets = [
  `tuberl-${modVersion}.jar`,
  `tuberl-${modVersion12111}.jar`,
  'tuberld-windows-amd64.exe',
  'tuberld-windows-arm64.exe',
  'tuberld-linux-amd64',
  'tuberld-linux-arm64',
    'tuberl-tools-windows-amd64.zip',
    'tuberl-tools-windows-arm64.zip',
    'tuberl-tools-linux-amd64.zip',
    'tuberl-tools-linux-arm64.zip',
];

let currentAssets = await api(
  `https://api.github.com/repos/${owner}/${repo}/releases/${release.id}/assets`,
);

if (replace) {
  // Refresh the description and drop everything that is no longer shipped.
  await api(`https://api.github.com/repos/${owner}/${repo}/releases/${release.id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ body: notes }),
  });
  for (const asset of currentAssets) {
    await api(`https://api.github.com/repos/${owner}/${repo}/releases/assets/${asset.id}`, {
      method: 'DELETE',
    });
    console.log(`  removed ${asset.name}`);
  }
  currentAssets = [];
}

const existing = new Set(currentAssets.map((a) => a.name));

for (const name of assets) {
  const path = join(root, 'dist', name);
  if (!existsSync(path)) {
    console.warn(`  skip ${name} (not built)`);
    continue;
  }
  if (existing.has(name)) {
    console.log(`  ${name} already uploaded`);
    continue;
  }
  const data = readFileSync(path);
  const uploaded = await api(
    `https://uploads.github.com/repos/${owner}/${repo}/releases/${release.id}/assets?name=${encodeURIComponent(name)}`,
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: data,
    },
  );
  console.log(`  uploaded ${name} (${statSync(path).size} bytes, asset id ${uploaded.id})`);
}

console.log(`done: https://github.com/${owner}/${repo}/releases/tag/${tag}`);
