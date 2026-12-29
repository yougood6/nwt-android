// Build-time helper: verify that every `id` referenced from Java via R.id.*
// actually exists in res/values/ids.xml (or any generated layout id).
// Usage: node android/tools/check-res-ids.mjs
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');

function walk(dir, filter, out = []) {
  for (const name of readdirSync(dir)) {
    const full = join(dir, name);
    if (statSync(full).isDirectory()) walk(full, filter, out);
    else if (filter(full)) out.push(full);
  }
  return out;
}

const defined = new Set();
for (const file of walk(join(root, 'res'), (f) => f.endsWith('.xml'))) {
  const text = readFileSync(file, 'utf8');
  for (const m of text.matchAll(/@\+id\/([A-Za-z0-9_]+)/g)) defined.add(m[1]);
}

const used = new Map();
for (const file of walk(join(root, 'java'), (f) => f.endsWith('.java'))) {
  const text = readFileSync(file, 'utf8');
  for (const m of text.matchAll(/R\.id\.([A-Za-z0-9_]+)/g)) {
    if (!used.has(m[1])) used.set(m[1], new Set());
    used.get(m[1]).add(file.replace(root + '/', ''));
  }
}

const missing = [...used.keys()].filter((id) => !defined.has(id)).sort();
if (missing.length === 0) {
  console.log(`OK: ${used.size} referenced ids, all defined (${defined.size} defined total).`);
  process.exit(0);
}
console.error('Missing R.id declarations:', missing.join(', '));
for (const id of missing) console.error('  ', id, '<-', [...used.get(id)].join(', '));
process.exit(1);
