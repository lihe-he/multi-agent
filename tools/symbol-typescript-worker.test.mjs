import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';
import { spawn } from 'node:child_process';

// These are protocol/engine fixture tests, not product publication or OS-isolation evidence.
// Definition and reference positions below are authored constants, not results of
// another compiler invocation. Run only in the parent's reserved execution window.
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const worker = path.join(root, 'core/src/main/resources/symbols/typescript-worker.cjs');
const typescript = path.join(root, 'web/node_modules/typescript/lib/typescript.js');
const expectedEngineSha256 = '9e2becd9f76b5b1048ff907b824c61cc164efcfbe1e3b34681c20b9adc912d3a';
const expectedLibraryManifestSha256 = 'b3db88f6ecaa17dd7766c30326204777f4e1bdc69255e289abd44b1a45d8d9ac';
const sha256 = value => createHash('sha256').update(value).digest('hex');
const compiler = fs.readFileSync(typescript);
assert.equal(sha256(compiler), expectedEngineSha256, 'The preobserved trusted TypeScript asset changed; do not silently repin.');
assert.equal(JSON.parse(fs.readFileSync(path.join(path.dirname(typescript), '../package.json'), 'utf8')).version, '5.7.2');
function canonical(value) {
  if (Array.isArray(value)) return '[' + value.map(canonical).join(',') + ']';
  if (value && typeof value === 'object') return '{' + Object.keys(value).sort().map(key => JSON.stringify(key) + ':' + canonical(value[key])).join(',') + '}';
  return JSON.stringify(value);
}
const libraryNames = fs.readdirSync(path.dirname(typescript)).filter(name => /^lib\.[a-z0-9.]+\.d\.ts$/.test(name)).sort();
const libraries = libraryNames.map((name, index) => {
  const content = fs.readFileSync(path.join(path.dirname(typescript), name), 'utf8');
  return { sourceId: `lib-${index}`, path: name, kind: 'LIB', version: '5.7.2', sha256: sha256(Buffer.from(content)), content };
});
const libraryManifestSha256 = sha256(Buffer.from(canonical(libraries.map(file => ({ path: file.path, sha256: file.sha256, byteLength: Buffer.byteLength(file.content) })))));
assert.equal(libraries.length, 95, 'The preobserved trusted library set changed.');
assert.equal(libraryManifestSha256, expectedLibraryManifestSha256, 'The preobserved trusted library bytes changed; do not silently repin.');
const options = { target: 'ES2022', module: 'ESNext', moduleResolution: 'Bundler', jsx: 'Preserve', strict: true };
function request(sources, query, extra = {}) {
  const files = Object.entries(sources).map(([name, content], index) => ({ sourceId: `source-${index}`, path: name, kind: 'SOURCE', version: 'fixture-1', sha256: sha256(Buffer.from(content)), content }));
  return { schemaVersion: 1, requestId: 'fixture-request', snapshotId: 'sha256:' + 'a'.repeat(64), generationId: 'fixture-generation', libraryManifestSha256,
    scope: { sourceSetDeclaredComplete: true, dependencyClosureComplete: true }, files: [...files, ...libraries], options: { ...options }, query: { ...query, limit: query.limit ?? 100 }, timeoutMs: 20_000, ...extra };
}
function invoke(payload, { cwd = root, enginePath = typescript, engineHash = expectedEngineSha256, libraryHash = expectedLibraryManifestSha256, raw = false } = {}) {
  return new Promise((resolve, reject) => {
    // The supervisor must sanitize loader preloads before process creation.
    const env = { ...process.env };
    delete env.NODE_OPTIONS; delete env.NODE_PATH; delete env.ELECTRON_RUN_AS_NODE;
    const child = spawn(process.execPath, ['--max-old-space-size=512', worker, '--typescript', enginePath, '--sha256', engineHash, '--library-sha256', libraryHash],
      { cwd, env, windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
    const stdout = [], stderr = []; let size = 0, settled = false;
    const timeout = setTimeout(() => { child.kill(); finish(new Error('Worker did not close within 35 seconds.')); }, 35_000);
    function finish(error, result) { if (settled) return; settled = true; clearTimeout(timeout); if (error) reject(error); else resolve(result); }
    child.once('error', error => finish(error));
    child.stdout.on('data', chunk => { size += chunk.length; if (size > 1024 * 1024) { child.kill(); finish(new Error('Worker output cap exceeded.')); } else stdout.push(chunk); });
    child.stderr.on('data', chunk => { if (Buffer.concat(stderr).length < 64 * 1024) stderr.push(chunk); });
    child.stdin.on('error', error => { if (error.code !== 'EPIPE') finish(error); });
    child.once('close', (code, signal) => {
      if (settled) return;
      try {
        const output = Buffer.concat(stdout).toString('utf8');
        assert.equal(output.split('\n').filter(Boolean).length, 1, 'Exactly one JSON response is required.');
        finish(null, { code, signal, result: JSON.parse(output), stderr: Buffer.concat(stderr).toString('utf8') });
      } catch (error) { finish(error); }
    });
    child.stdin.end(raw ? payload : JSON.stringify(payload));
  });
}
function location(row) { const range = row.location.range; return [row.location.path, range.start.line, range.start.character, range.end.line, range.end.character]; }
function definitions(result) { return result.groups.map(group => location(group.definition)).sort(); }
function references(result) { return result.groups.flatMap(group => group.references.map(location)).sort(); }
function good(response, expectedStatus = 'OK', expectedGeneration = 'fixture-generation') {
  assert.equal(response.code, 0, JSON.stringify(response)); assert.equal(response.signal, null);
  assert.equal(response.stderr, ''); assert.equal(response.result.status, expectedStatus, JSON.stringify(response.result.diagnostics));
  assert.equal(response.result.engine.version, '5.7.2'); assert.equal(response.result.engine.sha256, expectedEngineSha256);
  assert.equal(response.result.engine.libraryManifestSha256, libraryManifestSha256);
  assert.equal(response.result.snapshotId, 'sha256:' + 'a'.repeat(64)); assert.equal(response.result.generationId, expectedGeneration);
  return response.result;
}
const shadowing = { 'src/shadow.ts': 'export const value = 1;\nexport function read(value: number) {\n  return value;\n}\nexport const result = value;\n' };

test('a lexical parameter resolves to its declaration rather than the same-name module constant', async () => {
  const query = { operation: 'definition', path: 'src/shadow.ts', position: { line: 2, character: 10 } };
  const result = good(await invoke(request(shadowing, query)));
  assert.deepEqual(definitions(result), [['src/shadow.ts', 1, 21, 1, 26]]);
});

test('semantic references preserve lexical shadowing and includeDeclaration', async () => {
  const query = { operation: 'references', path: 'src/shadow.ts', position: { line: 1, character: 22 }, includeDeclaration: true };
  const result = good(await invoke(request(shadowing, query)));
  assert.deepEqual(definitions(result), [['src/shadow.ts', 1, 21, 1, 26]]);
  assert.deepEqual(references(result), [['src/shadow.ts', 1, 21, 1, 26], ['src/shadow.ts', 2, 9, 2, 14]]);
  const without = good(await invoke(request(shadowing, { ...query, includeDeclaration: false })));
  assert.deepEqual(references(without), [['src/shadow.ts', 2, 9, 2, 14]]);
});

test('module constant references do not absorb its parameter namesake', async () => {
  const result = good(await invoke(request(shadowing, { operation: 'references', path: 'src/shadow.ts', position: { line: 4, character: 23 }, includeDeclaration: true })));
  assert.deepEqual(definitions(result), [['src/shadow.ts', 0, 13, 0, 18]]);
  assert.deepEqual(references(result), [['src/shadow.ts', 0, 13, 0, 18], ['src/shadow.ts', 4, 22, 4, 27]]);
});

test('a binding header does not count as a reference when declarations are excluded', async () => {
  const payload = request({ 'src/lonely.ts': 'export const lonely = 1;\n' },
    { operation: 'references', path: 'src/lonely.ts', position: { line: 0, character: 14 }, includeDeclaration: false });
  const result = good(await invoke(payload));
  assert.deepEqual(references(result), []); assert.equal(result.resultCount, 0);
  assert.equal(result.emptyMeaning, 'NO_MATCH_IN_COMPLETE_DECLARED_SCOPE');
});

const aliased = { 'src/base.ts': 'export function original() { return 1; }\n',
  'src/use.ts': "import { original as alias } from './base';\nexport const result = alias();\n" };
test('an imported alias definition follows the actual cross-file declaration', async () => {
  const result = good(await invoke(request(aliased, { operation: 'definition', path: 'src/use.ts', position: { line: 1, character: 23 } })));
  assert.deepEqual(definitions(result), [['src/base.ts', 0, 16, 0, 24]]);
});

test('reference groups retain the original binding and its distinct imported alias', async () => {
  const result = good(await invoke(request(aliased, { operation: 'references', path: 'src/base.ts', position: { line: 0, character: 17 }, includeDeclaration: true })));
  assert.deepEqual(definitions(result), [['src/base.ts', 0, 16, 0, 24], ['src/use.ts', 0, 21, 0, 26]]);
  assert.deepEqual(references(result), [['src/base.ts', 0, 16, 0, 24], ['src/use.ts', 0, 9, 0, 17], ['src/use.ts', 0, 21, 0, 26], ['src/use.ts', 1, 22, 1, 27]].sort());
  assert.equal(new Set(result.groups.map(group => group.groupId)).size, 2);
  assert.equal(new Set(result.groups.map(group => group.symbolId)).size, 2);
});

const tsx = {
  'src/jsx.d.ts': 'declare namespace JSX { interface Element {} interface IntrinsicElements { div: { children?: unknown }; } }\n',
  'src/card.tsx': 'export function Card(props: { title: string }) { return <div>{props.title}</div>; }\n',
  'src/app.tsx': "import { Card as Tile } from './card';\nexport const view = <Tile title=\"hello\" />;\n",
};
test('TSX component aliases resolve using JSX syntax and checker identity', async () => {
  const result = good(await invoke(request(tsx, { operation: 'definition', path: 'src/app.tsx', position: { line: 1, character: 22 } })));
  assert.deepEqual(definitions(result), [['src/card.tsx', 0, 16, 0, 20]]);
});

test('symbols are semantic navigation declarations with generation-scoped IDs', async () => {
  const result = good(await invoke(request(aliased, { operation: 'symbols', name: 'original' })));
  assert.deepEqual(definitions(result), [['src/base.ts', 0, 16, 0, 24]]);
  assert.equal(result.groups[0].definition.matchKind, 'exact');
  assert.match(result.groups[0].symbolId, /^ts:[a-f0-9]{64}$/);
  const next = good(await invoke(request(aliased, { operation: 'symbols', name: 'original' }, { generationId: 'fixture-generation-2' })), 'OK', 'fixture-generation-2');
  assert.notEqual(next.groups[0].symbolId, result.groups[0].symbolId);
});

test('CRLF and supplementary characters keep UTF-16 half-open source ranges', async () => {
  const sources = { 'src/unicode.ts': "export const text = '😀'; export const value = 1;\r\nexport const answer = value;\r\n" };
  const result = good(await invoke(request(sources, { operation: 'definition', path: 'src/unicode.ts', position: { line: 1, character: 23 } })));
  assert.deepEqual(definitions(result), [['src/unicode.ts', 0, 39, 0, 44]]);
  const invalid = await invoke(request(sources, { operation: 'definition', path: 'src/unicode.ts', position: { line: 0, character: 22 } }));
  assert.equal(invalid.code, 1); assert.deepEqual(invalid.result.reasons, ['POSITION_SPLITS_SURROGATE']);
});

test('unresolved dependencies and declared incomplete capture cannot become complete empty success', async () => {
  const sources = { 'src/broken.ts': "import { absent } from './missing';\nexport const result = absent;\n" };
  const result = good(await invoke(request(sources, { operation: 'symbols', name: 'notPresent' })), 'PARTIAL');
  assert.equal(result.emptyMeaning, 'UNKNOWN_COVERAGE'); assert.deepEqual(result.groups, []);
  assert.ok(result.diagnostics.some(item => item.code === 2307 && item.path === 'src/broken.ts'));
  assert.equal(result.coverage.completeSourceCount, 0);
  const incomplete = good(await invoke(request(aliased, { operation: 'symbols', name: 'notPresent' }, { scope: { sourceSetDeclaredComplete: false, dependencyClosureComplete: false } })), 'PARTIAL');
  assert.deepEqual(incomplete.reasons, ['DEPENDENCY_CLOSURE_INCOMPLETE', 'SOURCE_SET_INCOMPLETE']);
});

test('an absent trusted standard-library distribution is unavailable rather than complete empty coverage', async () => {
  const emptyLibrariesHash = sha256(Buffer.from('[]'));
  const payload = request({ 'src/plain.ts': 'export const value = 1;\n' }, { operation: 'symbols', name: 'value' });
  payload.files = payload.files.filter(file => file.kind === 'SOURCE'); payload.libraryManifestSha256 = emptyLibrariesHash;
  const response = await invoke(payload);
  assert.equal(response.code, 1); assert.equal(response.result.status, 'UNAVAILABLE');
  assert.equal(response.result.semanticLevel, 'NONE'); assert.deepEqual(response.result.groups, []);
  assert.deepEqual(response.result.reasons, ['LIBRARY_DISTRIBUTION_MISMATCH']);
});

test('a self-consistently rehashed replacement library cannot override the supervisor distribution pin', async () => {
  const payload = request(aliased, { operation: 'symbols', name: 'original' });
  const index = payload.files.findIndex(file => file.kind === 'LIB');
  payload.files[index] = { ...payload.files[index], content: '// counterfeit library\n' };
  payload.files[index].sha256 = sha256(Buffer.from(payload.files[index].content));
  const manifest = payload.files.filter(file => file.kind === 'LIB').sort((a, b) => a.path < b.path ? -1 : a.path > b.path ? 1 : 0)
    .map(file => ({ path: file.path, sha256: file.sha256, byteLength: Buffer.byteLength(file.content) }));
  payload.libraryManifestSha256 = sha256(Buffer.from(canonical(manifest)));
  const response = await invoke(payload);
  assert.equal(response.code, 1); assert.equal(response.result.status, 'UNAVAILABLE');
  assert.deepEqual(response.result.reasons, ['LIBRARY_DISTRIBUTION_MISMATCH']);
});

test('captured path aliases resolve without tsconfig or a filesystem package loader', async () => {
  const sources = { 'src/base.ts': 'export const identity = 1;\n', 'src/use.ts': "import { identity } from '@app/base';\nexport const result = identity;\n" };
  const payload = request(sources, { operation: 'definition', path: 'src/use.ts', position: { line: 1, character: 23 } });
  payload.options.baseUrl = '.'; payload.options.paths = { '@app/*': ['src/*'] };
  const result = good(await invoke(payload));
  assert.deepEqual(definitions(result), [['src/base.ts', 0, 13, 0, 21]]);
});

test('the memory host neither reads cwd files nor runs source code or a project typescript package', async () => {
  const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'workbench-ts-memory-'));
  try {
    const marker = path.join(directory, 'executed.txt');
    fs.mkdirSync(path.join(directory, 'node_modules/typescript/lib'), { recursive: true });
    fs.writeFileSync(path.join(directory, 'node_modules/typescript/lib/typescript.js'), `require('node:fs').writeFileSync(${JSON.stringify(marker)}, 'package executed');`);
    fs.writeFileSync(path.join(directory, 'secret.d.ts'), 'declare const uncapturedSecretMustNotAppear: string;\n');
    const content = `/// <reference path="../secret.d.ts" />\ndeclare function require(name: string): any;\nrequire('node:fs').writeFileSync(${JSON.stringify(marker)}, 'source executed');\nexport const safe = 1;\n`;
    const response = await invoke(request({ 'src/trap.ts': content }, { operation: 'symbols', name: 'uncapturedSecretMustNotAppear' }), { cwd: directory });
    const result = good(response, 'PARTIAL');
    assert.deepEqual(result.groups, []); assert.ok(result.diagnostics.some(item => item.code === 6053));
    assert.equal(fs.existsSync(marker), false);
    assert.equal(JSON.stringify(result).includes('declare const uncapturedSecretMustNotAppear'), false);
  } finally { fs.rmSync(directory, { recursive: true, force: true }); }
});

test('invalid filesystem paths, source roles and case collisions fail before compiler loading', async () => {
  for (const name of ['../escape.ts', '/tmp/escape.ts', 'C:/escape.ts', 'src\\escape.ts', 'src//escape.ts', 'src/./escape.ts']) {
    const payload = request({ [name]: 'export const value = 1;\n' }, { operation: 'symbols', name: 'value' });
    const response = await invoke(payload, { engineHash: '0'.repeat(64) });
    assert.equal(response.result.status, 'INVALID_REQUEST'); assert.equal(response.code, 1);
    assert.deepEqual(response.result.groups, []);
  }
  const collision = request({ 'src/A.ts': 'export const a = 1;', 'src/a.ts': 'export const b = 1;' }, { operation: 'symbols', name: 'a' });
  assert.deepEqual((await invoke(collision)).result.reasons, ['DUPLICATE_SOURCE_OR_PATH']);
  const wrongKind = request({ 'src/index.ts': 'export const a = 1;' }, { operation: 'symbols', name: 'a' }); wrongKind.files[0].kind = 'CONFIG';
  assert.deepEqual((await invoke(wrongKind)).result.reasons, ['INVALID_FILE_KIND']);
});

test('plugins, project extends, emit and automatic type acquisition are rejected options', async () => {
  for (const [key, value] of Object.entries({ plugins: [{ name: 'project-plugin' }], extends: './tsconfig.json', sourceMap: true, outDir: 'dist', types: ['node'], typeRoots: ['node_modules/@types'], allowJs: true })) {
    const payload = request(aliased, { operation: 'symbols', name: 'original' }); payload.options[key] = value;
    const response = await invoke(payload); assert.equal(response.code, 1); assert.equal(response.result.status, 'INVALID_REQUEST');
    assert.deepEqual(response.result.reasons, ['UNKNOWN_OR_MISSING_FIELD']);
  }
});

test('source and trusted engine bytes must match their independently supplied identities', async () => {
  const payload = request(aliased, { operation: 'symbols', name: 'original' }); payload.files[0].content += ' ';
  assert.deepEqual((await invoke(payload)).result.reasons, ['SOURCE_HASH_MISMATCH']);
  const response = await invoke(request(aliased, { operation: 'symbols', name: 'original' }), { engineHash: '0'.repeat(64) });
  assert.equal(response.code, 1); assert.equal(response.result.status, 'UNAVAILABLE');
  assert.deepEqual(response.result.reasons, ['ENGINE_HASH_MISMATCH']);
});

test('a correctly hashed asset of another engine version is still unavailable', async () => {
  const directory = fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(), 'workbench-ts-version-')));
  try {
    const enginePath = path.join(directory, 'wrong-version.cjs');
    const bytes = Buffer.from('var ts = { version: "5.7.3", createLanguageService() {}, ScriptSnapshot: { fromString() {} } };');
    fs.writeFileSync(enginePath, bytes);
    const response = await invoke(request(aliased, { operation: 'symbols', name: 'original' }), { enginePath, engineHash: sha256(bytes) });
    assert.equal(response.code, 1); assert.equal(response.result.status, 'UNAVAILABLE');
    assert.deepEqual(response.result.reasons, ['ENGINE_VERSION_MISMATCH']);
  } finally { fs.rmSync(directory, { recursive: true, force: true }); }
});

test('duplicate decoded JSON fields and concatenated requests are rejected', async () => {
  const duplicate = await invoke('{"schemaVersion":1,"schema\\u0056ersion":1}', { raw: true });
  assert.deepEqual(duplicate.result.reasons, ['DUPLICATE_JSON_MEMBER']);
  const concatenated = await invoke('{}\n{}', { raw: true });
  assert.deepEqual(concatenated.result.reasons, ['TRAILING_JSON_CONTENT']);
});

test('bounded result overflow is unevaluated and cannot be mistaken for complete zero matches', async () => {
  const result = await invoke(request(shadowing, { operation: 'references', path: 'src/shadow.ts', position: { line: 1, character: 22 }, includeDeclaration: true, limit: 1 }));
  assert.equal(result.code, 1); assert.equal(result.result.status, 'LIMIT_REACHED');
  assert.equal(result.result.semanticLevel, 'NONE'); assert.equal(result.result.emptyMeaning, 'NOT_EVALUATED');
  assert.deepEqual(result.result.groups, []); assert.deepEqual(result.result.reasons, ['RESULT_LIMIT_REACHED']);
});

test('the byte limit applies to captured UTF-8 rather than JavaScript string length', async () => {
  const payload = request({ 'src/large.ts': 'é'.repeat(1024 * 1024 + 1) }, { operation: 'symbols', name: 'value' });
  const response = await invoke(payload);
  assert.equal(response.code, 1); assert.equal(response.result.status, 'LIMIT_REACHED');
  assert.deepEqual(response.result.reasons, ['SOURCE_BYTE_LIMIT']); assert.deepEqual(response.result.groups, []);
});

// Added after the preserved first run: NavigateToItem.textSpan covers the
// declaration. These fixed name ranges must not be widened to the statement.
const navigationNames = {
  'src/names.ts': 'export const constant = 1;\nexport let mutable = 2;\nexport class Box {\n  field = constant;\n  method(value: number) { return value; }\n}\nexport function overloaded(value: string): string;\nexport function overloaded(value: number): number;\nexport function overloaded(value: string | number) { return value; }\n',
};

test('symbol navigation maps const and let declarations to their exact bound names', async () => {
  const constant = good(await invoke(request(navigationNames, { operation: 'symbols', name: 'constant' })));
  assert.deepEqual(definitions(constant), [['src/names.ts', 0, 13, 0, 21]]);
  const mutable = good(await invoke(request(navigationNames, { operation: 'symbols', name: 'mutable' })));
  assert.deepEqual(definitions(mutable), [['src/names.ts', 1, 11, 1, 18]]);
});

test('symbol navigation maps a class declaration to its name rather than its members', async () => {
  const result = good(await invoke(request(navigationNames, { operation: 'symbols', name: 'Box' })));
  assert.deepEqual(definitions(result), [['src/names.ts', 2, 13, 2, 16]]);
});

test('symbol navigation maps a property declaration to its exact name', async () => {
  const result = good(await invoke(request(navigationNames, { operation: 'symbols', name: 'field' })));
  assert.deepEqual(definitions(result), [['src/names.ts', 3, 2, 3, 7]]);
});

test('symbol navigation maps a method declaration to its exact name', async () => {
  const result = good(await invoke(request(navigationNames, { operation: 'symbols', name: 'method' })));
  assert.deepEqual(definitions(result), [['src/names.ts', 4, 2, 4, 8]]);
});

test('symbol navigation preserves the engine-selected overload implementation and maps only its name', async () => {
  const result = good(await invoke(request(navigationNames, { operation: 'symbols', name: 'overloaded' })));
  assert.deepEqual(definitions(result), [['src/names.ts', 8, 16, 8, 26]]);
});

test('symbol navigation maps an import alias through its own bound declaration', async () => {
  const result = good(await invoke(request(aliased, { operation: 'symbols', name: 'alias' })));
  assert.deepEqual(definitions(result), [['src/use.ts', 0, 21, 0, 26]]);
});

test('symbol navigation maps a destructured binding rather than its source property name', async () => {
  const sources = { 'src/destructure.ts': 'export const { source: renamed } = { source: 1 };\n' };
  const result = good(await invoke(request(sources, { operation: 'symbols', name: 'renamed' })));
  assert.deepEqual(definitions(result), [['src/destructure.ts', 0, 23, 0, 30]]);
});

test('a navigation declaration without a supported exact semantic name mapping fails explicitly', async () => {
  const sources = { 'src/computed.ts': 'export class Iter {\n  [Symbol.iterator]() { return 1; }\n}\n' };
  const response = await invoke(request(sources, { operation: 'symbols', name: 'iterator' }));
  assert.equal(response.code, 1); assert.equal(response.result.status, 'FAILED');
  assert.deepEqual(response.result.reasons, ['NAVIGATION_DECLARATION_NAME_UNRESOLVED']);
  assert.equal(response.result.semanticLevel, 'NONE'); assert.equal(response.result.emptyMeaning, 'NOT_EVALUATED');
  assert.deepEqual(response.result.groups, []);
});

test('symbol navigation includes explicitly captured SOURCE files inside node_modules', async () => {
  const sources = { 'node_modules/local-package/index.ts': 'export const captured = 1;\n' };
  const result = good(await invoke(request(sources, { operation: 'symbols', name: 'captured' })));
  assert.equal(result.coverage.completeSourceCount, 1);
  assert.deepEqual(definitions(result), [['node_modules/local-package/index.ts', 0, 13, 0, 21]]);
});

test('symbol navigation includes explicitly captured declaration SOURCE files inside node_modules', async () => {
  const sources = { 'node_modules/local-package/index.d.ts': 'export declare const capturedType: number;\n' };
  const result = good(await invoke(request(sources, { operation: 'symbols', name: 'capturedType' })));
  assert.deepEqual(definitions(result), [['node_modules/local-package/index.d.ts', 0, 21, 0, 33]]);
});

test('trusted LIB navigation matches do not consume the declared SOURCE result quota', async () => {
  const sources = { 'src/value.ts': 'export const value = 1;\n' };
  const result = good(await invoke(request(sources, { operation: 'symbols', name: 'value', limit: 1 })));
  assert.equal(result.resultCount, 1);
  assert.deepEqual(definitions(result), [['src/value.ts', 0, 13, 0, 18]]);
});

const mergedDeclarations = { 'src/merged.ts': 'export interface Merge { a: number }\nexport interface Merge { b: number }\nexport const value: Merge = { a: 1, b: 2 };\n' };

test('references queried at a use omit every merged declaration when includeDeclaration is false', async () => {
  const result = good(await invoke(request(mergedDeclarations, {
    operation: 'references', path: 'src/merged.ts', position: { line: 2, character: 21 }, includeDeclaration: false,
  })));
  assert.deepEqual(references(result), [['src/merged.ts', 2, 20, 2, 25]]);
});

test('references queried at a use identify all merged declarations as definitions', async () => {
  const result = good(await invoke(request(mergedDeclarations, {
    operation: 'references', path: 'src/merged.ts', position: { line: 2, character: 21 }, includeDeclaration: true,
  })));
  assert.deepEqual(result.groups.flatMap(group => group.references.map(row => [...location(row), row.role])).sort(), [
    ['src/merged.ts', 0, 17, 0, 22, 'DEFINITION'],
    ['src/merged.ts', 1, 17, 1, 22, 'DEFINITION'],
    ['src/merged.ts', 2, 20, 2, 25, 'REFERENCE'],
  ]);
});

test('references queried at an overload call omit every signature and implementation declaration', async () => {
  const sources = { 'src/overloads.ts': 'export function choose(value: string): string;\nexport function choose(value: number): number;\nexport function choose(value: string | number) { return value; }\nexport const result = choose(1);\n' };
  const result = good(await invoke(request(sources, {
    operation: 'references', path: 'src/overloads.ts', position: { line: 3, character: 23 }, includeDeclaration: false,
  })));
  assert.deepEqual(references(result), [['src/overloads.ts', 3, 22, 3, 28]]);
});

test('a shorthand property preserves its reference to a distinct lexical binding', async () => {
  const sources = { 'src/shorthand.ts': 'export const value = 1;\nexport const object = { value };\n' };
  const result = good(await invoke(request(sources, {
    operation: 'references', path: 'src/shorthand.ts', position: { line: 1, character: 25 }, includeDeclaration: false,
  })));
  assert.deepEqual(references(result), [['src/shorthand.ts', 1, 24, 1, 29]]);
});

test('merged declarations in distinct captured files are omitted from a use-site reference query', async () => {
  const sources = { 'src/left.ts': 'interface Cross { a: number }\n', 'src/right.ts': 'interface Cross { b: number }\n',
    'src/use.ts': 'const value: Cross = { a: 1, b: 2 };\n' };
  const result = good(await invoke(request(sources, {
    operation: 'references', path: 'src/use.ts', position: { line: 0, character: 14 }, includeDeclaration: false,
  })));
  assert.deepEqual(references(result), [['src/use.ts', 0, 13, 0, 18]]);
});
