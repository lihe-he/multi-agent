import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { file, request, seal, invoke, good, bad, evidence, canonical, sha } from './protocol-v2-fixture.mjs';

// Isolated protocol fixtures only. No CaptureService, live authority, DB or UI.
const source = () => file('src/value.ts', 'export const chosen = 1;\n');
const pkgFiles = () => [file('src/use.ts', 'import { chosen } from "pkg";\nexport const use = chosen();\n'),
  file('node_modules/pkg/types/api.d.ts', 'export declare function chosen(): number;\n'),
  file('node_modules/pkg/index.d.ts', 'export declare function decoy(): number;\n'),
  file('node_modules/pkg/package.json', '{"name":"pkg","exports":{".":{"types":"./types/api.d.ts"}},"scripts":{"postinstall":"must not execute"}}', 'RESOLUTION_METADATA')];
const useQuery = { operation: 'definition', path: 'src/use.ts', position: { line: 1, character: 20 } };

test('v2 binds the UUID snapshot separately from the recomputed analysis view and preserves three coverage views', async () => {
  const input = request([source()]);
  const result = good(await invoke(input), input);
  assert.match(result.snapshotId, /^[0-9a-f-]{36}$/); assert.match(result.analysisViewId, /^sha256:[0-9a-f]{64}$/);
  assert.equal(result.analyzerCoverage.sourceCount, 1); assert.equal(result.analyzerCoverage.completeSourceCount, 1);
  assert.equal(result.analyzerCoverage.capturedResolutionMetadataCount, 0);
  assert.deepEqual(result.groups[0].definition.location.range, { start: { line: 0, character: 13 }, end: { line: 0, character: 19 } });
  assert.equal(result.coverage.sourceSetComplete, true); assert.equal(result.coverage.dependencyClosureComplete, true);
});

test('v2 standard Bundler resolver consumes only captured package exports metadata and exact SOURCE declarations', async () => {
  const input = request(pkgFiles(), useQuery);
  const result = good(await invoke(input), input);
  assert.equal(result.groups.length, 1); assert.equal(result.groups[0].definition.location.path, 'node_modules/pkg/types/api.d.ts');
  assert.equal(result.groups[0].definition.location.kind, 'SOURCE');
  assert.deepEqual(result.groups[0].definition.location.range, { start: { line: 0, character: 24 }, end: { line: 0, character: 30 } });
  assert.equal(result.analyzerCoverage.sourceCount, 3); assert.equal(result.analyzerCoverage.capturedResolutionMetadataCount, 1);
  assert.ok(result.analyzerCoverage.files.every(value => !value.path.endsWith('package.json')));
});

test('v2 metadata is resolver data rather than a source symbol or executable project script', async () => {
  const input = request([source(), file('package.json', '{"name":"packageMetadataOnly","chosen":"export const metadataOnly = 9;","scripts":{"prepare":"must never run"}}', 'RESOLUTION_METADATA')],
    { operation: 'symbols', name: 'metadataOnly' });
  const result = good(await invoke(input), input);
  assert.equal(result.resultCount, 0); assert.equal(result.emptyMeaning, 'NO_MATCH_IN_COMPLETE_DECLARED_SCOPE');
  assert.equal(result.analyzerCoverage.sourceCount, 1); assert.equal(result.analyzerCoverage.capturedResolutionMetadataCount, 1);
});

test('v2 SOURCE and pinned LIB with the same relative path retain distinct namespaces and result roles', async () => {
  const files = [file('lib.es5.d.ts', 'export declare const projectOnly: number;\n'),
    file('main.ts', 'import { projectOnly } from "./lib.es5";\nexport const result: Array<number> = [];\n')];
  const imported = request(files, { operation: 'definition', path: 'main.ts', position: { line: 0, character: 11 } });
  const result = good(await invoke(imported), imported);
  assert.equal(result.groups[0].definition.location.path, 'lib.es5.d.ts'); assert.equal(result.groups[0].definition.location.kind, 'SOURCE');
  assert.equal(result.groups[0].definition.location.namespace, 'PROJECT');
  const array = request(files, { operation: 'definition', path: 'main.ts', position: { line: 1, character: 22 } });
  const library = good(await invoke(array), array);
  assert.ok(library.groups.some(group => group.definition.location.path === 'lib.es5.d.ts' && group.definition.location.kind === 'LIB'
    && group.definition.location.namespace === 'LIB'));
});

test('v2 NodeNext forwards the actual import resolution mode and captured package type to the standard resolver', async () => {
  const files = [file('src/use.ts', 'import { chosen } from "pkg";\nexport const use = chosen();\n'),
    file('node_modules/pkg/esm.d.ts', 'export declare function chosen(): number;\n'),
    file('node_modules/pkg/cjs.d.ts', 'export declare function chosen(): number;\n'),
    file('node_modules/pkg/package.json', '{"exports":{".":{"import":{"types":"./esm.d.ts"},"require":{"types":"./cjs.d.ts"}}}}', 'RESOLUTION_METADATA'),
    file('package.json', '{"type":"module"}', 'RESOLUTION_METADATA')];
  const input = request(files, useQuery); input.options.module = 'NodeNext'; input.options.moduleResolution = 'NodeNext'; seal(input);
  const result = good(await invoke(input), input);
  assert.equal(result.groups[0].definition.location.path, 'node_modules/pkg/esm.d.ts');
  const cjs = request(files.filter(value => value.path !== 'package.json'), useQuery);
  cjs.options.module = 'NodeNext'; cjs.options.moduleResolution = 'NodeNext'; seal(cjs);
  const common = good(await invoke(cjs), cjs);
  assert.equal(common.groups[0].definition.location.path, 'node_modules/pkg/cjs.d.ts');
});

test('v2 Node10 uses captured typesVersions rather than a hand-written import approximation', async () => {
  const files = pkgFiles().filter(value => value.path !== 'node_modules/pkg/package.json');
  files.push(file('node_modules/pkg/package.json', '{"types":"index.d.ts","typesVersions":{"*":{"*": ["types/api.d.ts"]}}}', 'RESOLUTION_METADATA'));
  const input = request(files, useQuery); input.options.moduleResolution = 'Node10'; seal(input);
  const result = good(await invoke(input), input);
  assert.equal(result.groups[0].definition.location.path, 'node_modules/pkg/types/api.d.ts');
});

test('v2 no resolver fallback reads cwd packages, uncaptured workspace declarations or project code', async () => {
  const cwd = fs.mkdtempSync(path.join(evidence, 'tmp', 'uncaptured-cwd-'));
  fs.mkdirSync(path.join(cwd, 'node_modules/pkg'), { recursive: true });
  const marker = path.join(cwd, 'executed');
  fs.writeFileSync(path.join(cwd, 'node_modules/pkg/package.json'), '{"types":"index.d.ts"}');
  fs.writeFileSync(path.join(cwd, 'node_modules/pkg/index.d.ts'), 'export declare function chosen(): number;\n');
  fs.writeFileSync(path.join(cwd, 'tsconfig.json'), '{"compilerOptions":{"types":["pkg"]}}');
  const input = request([file('src/use.ts', 'import { chosen } from "pkg";\ndeclare function require(name: string): any;\nrequire("node:fs").writeFileSync(' + JSON.stringify(marker) + ', "executed");\n')],
    { operation: 'symbols', name: 'notThere' });
  const result = good(await invoke(input, { cwd }), input, 'PARTIAL');
  assert.equal(result.resultCount, 0); assert.equal(result.emptyMeaning, 'UNKNOWN_COVERAGE');
  assert.ok(result.diagnostics.some(value => value.code === 2307)); assert.equal(fs.existsSync(marker), false);
});

test('v2 a captured package pointing to absent bytes remains partial rather than importing real cwd bytes', async () => {
  const files = pkgFiles().filter(value => value.path !== 'node_modules/pkg/types/api.d.ts');
  const input = request(files, { operation: 'symbols', name: 'notPresent' });
  const result = good(await invoke(input), input, 'PARTIAL');
  assert.ok(result.diagnostics.some(value => value.code === 2307)); assert.equal(result.coverage.dependencyClosureComplete, false);
});

test('v2 capture omissions remain visible even when every analyzer source is complete', async () => {
  const input = request([source()], { operation: 'symbols', name: 'noMatch' });
  Object.assign(input.captureCoverage, { status: 'PARTIAL', candidateCount: input.files.length + 1, omissionCount: 1,
    sourceSetComplete: false, dependencyClosureComplete: false }); seal(input);
  const result = good(await invoke(input), input, 'PARTIAL');
  assert.equal(result.analyzerCoverage.completeSourceCount, 1); assert.equal(result.resultCount, 0);
  assert.equal(result.coverage.sourceSetComplete, false); assert.equal(result.coverage.dependencyClosureComplete, false);
  assert.equal(result.emptyMeaning, 'UNKNOWN_COVERAGE'); assert.ok(result.reasons.includes('CAPTURE_COVERAGE_PARTIAL'));
});

test('v2 dependency-only capture gaps do not invent an incomplete SOURCE set', async () => {
  const input = request([source()]);
  Object.assign(input.captureCoverage, { status: 'PARTIAL', omissionCount: 1, dependencyClosureComplete: false,
    gaps: [{ path: 'node_modules/absent', reason: 'DIRECTORY_UNREADABLE', impact: 'DEPENDENCY_CLOSURE' }] }); seal(input);
  const result = good(await invoke(input), input, 'PARTIAL');
  assert.equal(result.coverage.sourceSetComplete, true); assert.equal(result.coverage.dependencyClosureComplete, false);
});

test('v2 the explicit dependency-unproven policy gap downgrades capture even after successful analysis', async () => {
  const input = request([source()], { operation: 'symbols', name: 'notPresent' });
  Object.assign(input.captureCoverage, { status: 'PARTIAL', omissionCount: 1, dependencyClosureComplete: false,
    gaps: [{ path: 'capture-policy', reason: 'DEPENDENCY_CLOSURE_UNPROVEN', impact: 'DEPENDENCY_CLOSURE' }] }); seal(input);
  const result = good(await invoke(input), input, 'PARTIAL');
  assert.equal(result.analyzerCoverage.completeSourceCount, 1); assert.equal(result.emptyMeaning, 'UNKNOWN_COVERAGE');
  assert.equal(result.coverage.sourceSetComplete, true); assert.equal(result.coverage.dependencyClosureComplete, false);
  for (const gap of [{ ...input.captureCoverage.gaps[0], path: 'src' }, { ...input.captureCoverage.gaps[0], impact: 'BOTH' }]) {
    const invalid = structuredClone(input); invalid.captureCoverage.gaps = [gap]; seal(invalid);
    bad(await invoke(invalid), 'INVALID_CAPTURE_COVERAGE');
  }
});

test('v2 compiler diagnostics downgrade complete capture without rewriting original capture coverage', async () => {
  const input = request([file('src/value.ts', 'export const chosen: number = "wrong";\n')], { operation: 'symbols', name: 'noMatch' });
  const result = good(await invoke(input), input, 'PARTIAL');
  assert.equal(result.captureCoverage.status, 'COMPLETE'); assert.equal(result.analyzerCoverage.completeSourceCount, 0);
  assert.equal(result.coverage.sourceSetComplete, false); assert.equal(result.emptyMeaning, 'UNKNOWN_COVERAGE');
});

test('v2 namespace traversal cannot import trusted libraries as project modules or path references', async () => {
  const input = request([file('escape.ts', 'import type { Array } from "../__workbench_lib__/lib.es5";\nexport const chosen = 1;\n')], { operation: 'symbols', name: 'noMatch' });
  const result = good(await invoke(input), input, 'PARTIAL');
  assert.ok(result.diagnostics.some(value => value.code === 2307));
  const reference = request([file('escape.ts', '/// <reference path="../__workbench_lib__/lib.es5.d.ts" />\nexport const chosen = 1;\n')]);
  bad(await invoke(reference), 'VIRTUAL_NAMESPACE_ESCAPE');
});

test('v2 UUID/hash identity formats never silently fall back to v1', async () => {
  for (const value of ['sha256:' + 'a'.repeat(64), 'FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF', '1-1-1-1-1']) {
    const input = request([source()]); input.snapshotId = value; seal(input); bad(await invoke(input), 'INVALID_SNAPSHOT_ID');
  }
  const input = request([source()]); input.analysisViewId = '00000000-0000-0000-0000-000000000001';
  bad(await invoke(input), 'INVALID_ANALYSIS_VIEW_ID');
});

test('v2 view digest binds content, roles, options, coverage and snapshot while excluding query', async () => {
  for (const mutate of [input => { input.options.strict = false; }, input => { input.files[0].sourceId = 'changed-source'; },
    input => { input.captureCoverage.scopeDigest = 'd'.repeat(64); }, input => { input.snapshotId = '00000000-0000-0000-0000-000000000003'; }]) {
    const input = request([source()]); mutate(input); bad(await invoke(input), 'ANALYSIS_VIEW_ID_MISMATCH');
  }
  const input = request([source()]); const identity = input.analysisViewId; input.query.name = 'noMatch';
  good(await invoke(input), input); assert.equal(input.analysisViewId, identity);
});

test('v2 generation-scoped symbol identities also bind the distinct analysis view', async () => {
  const first = request([source()]); const a = good(await invoke(first), first);
  const second = request([source()]); second.options.strict = false; seal(second); const b = good(await invoke(second), second);
  assert.notEqual(a.analysisViewId, b.analysisViewId); assert.notEqual(a.groups[0].symbolId, b.groups[0].symbolId);
});

test('v2 duplicate SOURCE paths, case collisions and SOURCE IDs are rejected before compiler load', async () => {
  for (const added of [file('src/value.ts', 'export const other = 2;\n', 'SOURCE', 'duplicate-path'),
    file('SRC/VALUE.ts', 'export const other = 2;\n', 'SOURCE', 'case-collision'), file('other.ts', '', 'SOURCE', source().sourceId)]) {
    const input = request([source(), added]); bad(await invoke(input), 'DUPLICATE_SOURCE_OR_PATH');
  }
});

test('v2 source metadata and library roles cannot be forged by changing kind or extension', async () => {
  for (const added of [file('package.json', '{}', 'SOURCE'), file('project.ts', 'export const chosen = 1;', 'RESOLUTION_METADATA'),
    file('package.json', '{}', 'LIB'), file('extra.json', '{}', 'RESOLUTION_METADATA')]) {
    const input = request([added]); bad(await invoke(input), 'UNSUPPORTED_SOURCE_PATH');
  }
  const input = request([file('package.json', 'export const chosen = 1;', 'RESOLUTION_METADATA')]);
  bad(await invoke(input), 'INVALID_JSON');
});

test('v2 namespace labels cannot promote SOURCE or metadata bytes into trusted LIB', async () => {
  for (const namespace of ['LIB', 'SOURCE', 'PROJECT_ROOT']) {
    const input = request([source()]); input.files[0].namespace = namespace; seal(input);
    bad(await invoke(input), 'INVALID_NAMESPACE_ROLE');
  }
  const input = request([source()]); input.files.find(value => value.kind === 'LIB').namespace = 'PROJECT'; seal(input);
  bad(await invoke(input), 'INVALID_NAMESPACE_ROLE');
});

test('v2 pinned library bytes cannot be replaced even with self-consistent input hashes', async () => {
  const input = request([source()]); const library = input.files.find(value => value.kind === 'LIB');
  library.content = '// counterfeit\n'; library.sha256 = sha(Buffer.from(library.content)); library.version = 'sha256:' + library.sha256;
  const distribution = input.files.filter(value => value.kind === 'LIB').sort((a, b) => a.path < b.path ? -1 : a.path > b.path ? 1 : 0)
    .map(value => ({ path: value.path, sha256: value.sha256, byteLength: Buffer.byteLength(value.content) }));
  input.libraryManifestSha256 = sha(Buffer.from(canonical(distribution)));
  seal(input); const result = bad(await invoke(input), 'LIBRARY_DISTRIBUTION_MISMATCH'); assert.equal(result.status, 'UNAVAILABLE');
});

test('v2 malformed coverage counts, status, reasons and duplicate gaps cannot upgrade completeness', async () => {
  for (const mutate of [value => { value.capturedCount++; }, value => { value.candidateCount++; }, value => { value.status = 'PARTIAL'; },
    value => { value.enumerationComplete = false; }, value => { value.gaps = [{ path: 'src', reason: 'SILENT_SKIP', impact: 'BOTH' }]; value.omissionCount = 1; }]) {
    const input = request([source()]); mutate(input.captureCoverage); seal(input); bad(await invoke(input), 'INVALID_CAPTURE_COVERAGE');
  }
});

test('v2 does not accept legacy scope or silently drop unknown fields', async () => {
  const input = request([source()]); input.scope = { sourceSetDeclaredComplete: true, dependencyClosureComplete: true };
  bad(await invoke(input), 'UNKNOWN_OR_MISSING_FIELD');
  const unknown = request([source()]); unknown.schemaVersion = 3; bad(await invoke(unknown), 'UNSUPPORTED_PROTOCOL');
  const legacy = request([source()]); legacy.schemaVersion = 1; legacy.snapshotId = 'sha256:' + 'a'.repeat(64);
  bad(await invoke(legacy), 'UNKNOWN_OR_MISSING_FIELD');
});

test('v2 metadata cannot be queried as SOURCE and strict decoded JSON duplicates are rejected', async () => {
  const input = request([source(), file('package.json', '{}', 'RESOLUTION_METADATA')], { operation: 'definition', path: 'package.json', position: { line: 0, character: 0 } });
  bad(await invoke(input), 'POSITION_SOURCE_NOT_CAPTURED');
  const duplicate = request([file('package.json', '{"types":"a.d.ts","ty\\u0070es":"b.d.ts"}', 'RESOLUTION_METADATA')]);
  bad(await invoke(duplicate), 'DUPLICATE_JSON_MEMBER');
});

test('v2 strict paths reject git, traversal and blank components before engine loading', async () => {
  for (const name of ['.GIT/config.ts', '../outside.ts', 'a/ /b.ts', 'a\\b.ts', '/tmp/a.ts']) {
    const input = request([file(name, '')]); bad(await invoke(input), 'INVALID_PATH');
  }
});

test('v2 invalid metadata hashes and result limits remain fail-closed rather than empty success', async () => {
  const input = request([source(), file('package.json', '{}', 'RESOLUTION_METADATA')]);
  input.files[1].content = '{"types":"changed.d.ts"}'; seal(input); bad(await invoke(input), 'SOURCE_HASH_MISMATCH');
  const limited = request([file('many.ts', 'export const chosenA = 1; export const chosenB = 2;\n')], { operation: 'symbols', name: 'chosen', limit: 1 });
  const result = bad(await invoke(limited), 'RESULT_LIMIT_REACHED'); assert.equal(result.status, 'LIMIT_REACHED');
});

test('v2 content versions are exact content hash identities rather than caller-selected edit counters', async () => {
  const input = request([source()]); input.files[0].version = 'edit-42'; seal(input);
  bad(await invoke(input), 'CONTENT_VERSION_MISMATCH');
});
