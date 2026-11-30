import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';
import { spawn } from 'node:child_process';

export const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const temporary = path.join(root, '.runtime'); fs.mkdirSync(temporary, { recursive: true });
export const evidence = fs.mkdtempSync(path.join(temporary, 'symbols-v2-'));
fs.mkdirSync(path.join(evidence, 'tmp'));
export const worker = path.join(root, 'core/src/main/resources/symbols/typescript-worker.cjs');
export const compiler = path.join(root, 'web/node_modules/typescript/lib/typescript.js');
export const compilerHash = '9e2becd9f76b5b1048ff907b824c61cc164efcfbe1e3b34681c20b9adc912d3a';
export const libraryHash = 'b3db88f6ecaa17dd7766c30326204777f4e1bdc69255e289abd44b1a45d8d9ac';
export const sha = bytes => createHash('sha256').update(bytes).digest('hex');
export const canonical = value => Array.isArray(value) ? '[' + value.map(canonical).join(',') + ']'
  : value && typeof value === 'object' ? '{' + Object.keys(value).sort().map(key => JSON.stringify(key) + ':' + canonical(value[key])).join(',') + '}' : JSON.stringify(value);
assert.equal(sha(fs.readFileSync(compiler)), compilerHash);
assert.equal(JSON.parse(fs.readFileSync(path.join(path.dirname(compiler), '../package.json'))).version, '5.7.2');
export const libraries = fs.readdirSync(path.dirname(compiler)).filter(name => /^lib\.[a-z0-9.]+\.d\.ts$/.test(name)).sort().map((name, index) => {
  const content = fs.readFileSync(path.join(path.dirname(compiler), name), 'utf8');
  return { sourceId: `lib-${index}`, path: name, kind: 'LIB', version: '5.7.2', sha256: sha(Buffer.from(content)), content };
});
assert.equal(libraries.length, 95);
assert.equal(sha(Buffer.from(canonical(libraries.map(file => ({ path: file.path, sha256: file.sha256, byteLength: Buffer.byteLength(file.content) }))))), libraryHash);
export function file(name, content, kind = 'SOURCE', sourceId = `${kind.toLowerCase()}-${name.replaceAll(/[^A-Za-z0-9]/g, '-')}`) {
  const hash = sha(Buffer.from(content));
  return { sourceId, namespace: kind === 'LIB' ? 'LIB' : 'PROJECT', path: name, kind, version: 'sha256:' + hash, sha256: hash, content };
}
export function seal(input) {
  const identity = { schemaVersion: 2, snapshotId: input.snapshotId, libraryManifestSha256: input.libraryManifestSha256,
    files: input.files.map(file => ({ sourceId: file.sourceId, namespace: file.namespace, path: file.path, role: file.kind, contentVersion: file.version,
      sha256: file.sha256, byteLength: Buffer.byteLength(file.content) })).sort((a, b) => a.namespace < b.namespace ? -1 : a.namespace > b.namespace ? 1 : a.path < b.path ? -1 : a.path > b.path ? 1 : 0),
    options: input.options, captureCoverage: input.captureCoverage };
  input.analysisViewId = 'sha256:' + sha(Buffer.from(canonical(identity)));
  return input;
}
export function request(files, query = { operation: 'symbols', name: 'chosen', limit: 100 }) {
  const input = { schemaVersion: 2, requestId: 'v2-request', snapshotId: '00000000-0000-0000-0000-000000000002',
    analysisViewId: '', generationId: 'v2-generation', libraryManifestSha256: libraryHash,
    files: [...files, ...libraries.map(file => ({ ...file, namespace: 'LIB', version: 'sha256:' + file.sha256 }))],
    options: { target: 'ES2022', module: 'ESNext', moduleResolution: 'Bundler', jsx: 'Preserve', strict: true },
    query: { ...query, limit: query.limit ?? 100 }, timeoutMs: 20_000,
    captureCoverage: { schemaVersion: 1, status: 'COMPLETE', universe: 'EFFECTIVE_AUTHORIZED_SCOPE', scopeDigest: 'c'.repeat(64),
      candidateCount: files.length + libraries.length, capturedCount: files.length + libraries.length, omissionCount: 0,
      enumerationComplete: true, sourceSetComplete: true, dependencyClosureComplete: true, gaps: [] } };
  return seal(input);
}
export function invoke(input, { cwd = root, raw = false, engineHash = compilerHash } = {}) {
  return new Promise((resolve, reject) => {
    const env = { ...process.env };
    delete env.NODE_OPTIONS; delete env.NODE_PATH; delete env.ELECTRON_RUN_AS_NODE;
    const child = spawn(process.execPath, ['--max-old-space-size=512', worker, '--typescript', compiler, '--sha256', engineHash, '--library-sha256', libraryHash],
      { cwd, env, windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
    const output = [], errors = []; let size = 0, settled = false;
    const timer = setTimeout(() => { child.kill(); finish(new Error('Worker did not close within the unchanged 35-second fixture deadline.')); }, 35_000);
    function finish(error, value) { if (settled) return; settled = true; clearTimeout(timer); if (error) reject(error); else resolve(value); }
    child.once('error', error => finish(error));
    child.stdout.on('data', bytes => { size += bytes.length; if (size > 1024 * 1024) { child.kill(); finish(new Error('Output byte limit exceeded')); } else output.push(bytes); });
    child.stderr.on('data', bytes => { if (Buffer.concat(errors).length < 64 * 1024) errors.push(bytes); });
    child.stdin.on('error', error => { if (error.code !== 'EPIPE') finish(error); });
    child.once('close', (code, signal) => {
      if (settled) return;
      try {
        const stdout = Buffer.concat(output).toString('utf8');
        assert.equal(stdout.split('\n').filter(Boolean).length, 1);
        finish(null, { code, signal, stderr: Buffer.concat(errors).toString('utf8'), result: JSON.parse(stdout) });
      } catch (error) { finish(error); }
    });
    child.stdin.end(raw ? input : JSON.stringify(input));
  });
}
export function good(reply, input, status = 'OK') {
  assert.equal(reply.code, 0, JSON.stringify(reply)); assert.equal(reply.signal, null); assert.equal(reply.stderr, '');
  const result = reply.result;
  assert.equal(result.schemaVersion, 2); assert.equal(result.snapshotId, input.snapshotId); assert.equal(result.analysisViewId, input.analysisViewId);
  assert.equal(result.generationId, input.generationId); assert.equal(result.status, status, JSON.stringify(result));
  assert.equal(result.engine.sha256, compilerHash); assert.equal(result.engine.libraryManifestSha256, libraryHash);
  assert.deepEqual(result.captureCoverage, input.captureCoverage);
  assert.equal(result.coverage.status, status === 'OK' ? 'COMPLETE' : 'PARTIAL');
  return result;
}
export function bad(reply, reason) {
  assert.equal(reply.code, 1, JSON.stringify(reply)); assert.equal(reply.signal, null); assert.equal(reply.stderr, '');
  assert.equal(reply.result.semanticLevel, 'NONE'); assert.equal(reply.result.emptyMeaning, 'NOT_EVALUATED');
  assert.equal(reply.result.resultCount, 0); assert.deepEqual(reply.result.groups, []); assert.deepEqual(reply.result.reasons, [reason]);
  return reply.result;
}
