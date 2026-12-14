// SPDX-License-Identifier: MIT
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { setTimeout as wait } from 'node:timers/promises';

const slug = 'jsmacros-rust';
const source = `https://github.com/grepsedawk/${slug}`;
const host = 'XcnNwheM';
const gameVersions = ['26.1', '26.1.1', '26.1.2', '26.2', '26.3', '26.4'];

function digest(dir) {
  const hash = createHash('sha256');
  for (const name of readdirSync(dir, { recursive: true }).sort()) {
    const file = join(dir, name);
    if (!statSync(file).isFile()) continue;
    const entry = createHash('sha256').update(readFileSync(file)).digest('hex');
    hash.update(`${name}\0${entry}\n`);
  }
  return hash.digest('hex');
}

async function api(path, method = 'GET', body, allowMissing = false) {
  const headers = { Authorization: process.env.MODRINTH_TOKEN, 'User-Agent': `${slug}/release (${source})` };
  if (body && !(body instanceof FormData)) {
    headers['Content-Type'] = 'application/json';
    body = JSON.stringify(body);
  }
  const response = await fetch(`https://api.modrinth.com/v2/${path}`, { method, headers, body, redirect: 'error' });
  if (allowMissing && response.status === 404) return null;
  const text = await response.text();
  if (!response.ok) throw new Error(`${method} ${path}: ${response.status} ${text.slice(0, 1200)}`);
  return text ? JSON.parse(text) : null;
}

function upload(data, filename, bytes) {
  const form = new FormData();
  form.append('data', JSON.stringify(data));
  if (data.initial_versions) {
    const icon = readFileSync('src/main/resources/assets/jsmacros_rust/icon.png');
    form.append('icon', new Blob([icon], { type: 'image/png' }), 'icon.png');
  }
  form.append('file', new Blob([bytes], { type: 'application/java-archive' }), filename);
  return form;
}

async function publish() {
  assert(process.env.MODRINTH_TOKEN, 'Missing MODRINTH_TOKEN');
  const mod = JSON.parse(readFileSync('unpacked/fabric.mod.json', 'utf8'));
  assert.equal(mod.id, 'jsmacros_rust');
  const filename = `${slug}-${mod.version}.jar`;
  const bytes = readFileSync(join('release', filename));
  const sha512 = createHash('sha512').update(bytes).digest('hex');
  const body = readFileSync('README.md', 'utf8').replace(/\r\n/g, '\n').replace(/^<p align="center">[\s\S]*?<\/p>\n+/, '');
  assert(body.startsWith('# JsMacros Rust\n\n'));
  const description = body.split(/\r?\n\r?\n/)[1].replace(/\s+/g, ' ');
  assert(description.length >= 3 && description.length <= 255);
  const version = {
    version_number: mod.version, name: `${mod.name} ${mod.version}`, version_type: 'release',
    file_parts: ['file'], primary_file: 'file', featured: true, loaders: ['fabric'], game_versions: gameVersions,
    dependencies: [{ project_id: host, dependency_type: 'required' }], environment: 'client_only',
  };
  let project = await api(`project/${slug}`, 'GET', undefined, true);
  if (!project) {
    project = await api('project', 'POST', upload({
      slug, title: mod.name, project_type: 'mod', client_side: 'required', server_side: 'unsupported',
      categories: ['library', 'utility'], license_id: 'MIT', source_url: source, issues_url: `${source}/issues`,
      description, body, is_draft: true, initial_versions: [version],
    }, filename, bytes));
  }
  assert.equal(project.slug, slug);
  assert.equal(project.project_type, 'mod');
  assert.equal(project.source_url?.toLowerCase(), source.toLowerCase());
  assert.notEqual(project.id, host);
  assert.match(project.id, /^[A-Za-z0-9]+$/);
  const path = `project/${project.id}`;
  console.log(`Project ${project.id}: ${project.status}`);
  let published = (await api(`${path}/version`)).find(v => v.version_number === mod.version);
  if (!published) {
    assert.equal(project.versions.length, 0, 'Check existing project versions before retrying');
    published = await api('version', 'POST', upload({ ...version, project_id: project.id }, filename, bytes));
  }
  const stored = await api(`version/${published.id}`);
  assert.equal(stored.project_id, project.id);
  assert.equal(stored.version_number, mod.version);
  assert.equal(stored.files.find(f => f.primary)?.hashes.sha512, sha512);
  assert.deepEqual(stored.game_versions.toSorted(), gameVersions.toSorted());
  assert(stored.loaders.includes('fabric'));
  assert(stored.dependencies.some(d => d.project_id === host && d.dependency_type === 'required'));
  console.log(`Verified version ${stored.id}: ${filename} SHA-512 ${sha512}`);
  if (project.status === 'draft') await api(path, 'PATCH', { status: 'processing' });
  for (let i = 0; i < 5; i++) {
    project = await api(path);
    console.log(`https://modrinth.com/mod/${slug}: ${project.status}`);
    if (['approved', 'processing'].includes(project.status)) return;
    await wait(2000);
  }
  throw new Error('Review submission not confirmed');
}

switch (process.argv[2]) {
  case 'verify': {
    const value = digest(process.argv[3] ?? 'unpacked');
    console.log(`Contents SHA-256: ${value}`);
    if (process.env.TESTED_DIGEST) assert.equal(value, process.env.TESTED_DIGEST);
    break;
  }
  case 'publish': await publish(); break;
  default: throw new Error('Expected verify or publish');
}
