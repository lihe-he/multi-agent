import assert from 'node:assert/strict';
import test from 'node:test';
import { resolve } from 'node:path';
import { scoreQualityCase, sha256, summarizeQuality } from './retrieval-quality-metrics.mjs';
import { retrievalChildEnvironment } from './retrieval-quality-environment.mjs';

const source = { id: 'code', sourceKind: 'PROJECT_FILES', path: 'src/demo.ts', projectId: 'project', content: '// 😀\nneedle reference\n' };
const query = { projectId: 'project', status: 'COMPLETED', coverage: { query: { sourceSetComplete: true, resultLimitTruncated: false }, sources: { PROJECT_FILES: { snapshotId: 'snapshot' } } } };
const scenario = { query: 'needle', sourceKinds: ['PROJECT_FILES'], criticalEvidence: [{ source: 'code', line: 2 }] };
function candidate() {
  const line = 'needle reference';
  return { id: 'a'.repeat(64), ordinal: 1, snapshotId: 'snapshot', contentDigest: sha256(source.content), excerpt: line, excerptDigest: sha256(line), freshness: 'CAPTURED_OBSERVATION',
    attribution: { sourceKind: 'PROJECT_FILES', projectId: 'project' }, location: { relativePath: source.path, line: 2, lineSha256: sha256(line), startCharacter: 0, endCharacter: 6, startByte: 8, endByte: 14, matchedText: 'needle' } };
}

test('source and line gold uses independent corpus identity, UTF-8 offsets and content hashes', () => {
  const actual = scoreQualityCase(scenario, [candidate()], [source], query);
  assert.equal(actual.criticalRecall.value, 1); assert.equal(actual.sourceCorrectness.value, 1);
  assert.deepEqual(actual.integrityErrors, []); assert.deepEqual(actual.qualityGaps, []);
});

test('missing critical evidence stays in the denominator even when capability or coverage is limited', () => {
  const actual = scoreQualityCase(scenario, [], [source], { ...query, status: 'FAILED', coverage: {} });
  assert.deepEqual(actual.criticalRecall, { numerator: 0, denominator: 1, value: 0 });
  assert.equal(actual.coverageLimited, true); assert.equal(actual.sourceCorrectness.value, null);
  assert.equal(actual.qualityGaps[0].code, 'CRITICAL_EVIDENCE_MISSED');
});

test('correct provenance does not turn an irrelevant or obsolete result into a critical recall hit', () => {
  const obsolete = { ...source, id: 'old', obsolete: true };
  const expected = { ...source, id: 'expected', path: 'src/new.ts' };
  const actual = scoreQualityCase({ ...scenario, criticalEvidence: [{ source: 'expected', line: 2 }] }, [candidate()], [obsolete, expected], query);
  assert.equal(actual.sourceCorrectness.value, 1); assert.equal(actual.criticalRecall.value, 0);
  assert.equal(actual.obsoleteContentHits.count, 1); assert.equal(actual.qualityGaps.length, 2);
});

test('unknown source, wrong project, digest, snapshot, line and byte ranges cannot pass provenance', () => {
  const mutations = [
    row => { row.location.relativePath = 'other.ts'; }, row => { row.attribution.projectId = 'other'; },
    row => { row.contentDigest = 'b'.repeat(64); }, row => { row.snapshotId = 'other'; },
    row => { row.excerpt = 'forged'; }, row => { row.location.line = 1; },
    row => { row.location.startByte = 4; }, row => { row.location.matchedText = 'bad'; }
  ];
  for (const mutate of mutations) {
    const row = candidate(); mutate(row);
    const actual = scoreQualityCase(scenario, [row], [source], query);
    assert.equal(actual.sourceCorrectness.numerator, 0); assert.equal(actual.criticalRecall.numerator, 0);
    assert.equal(actual.integrityErrors.length, 1);
  }
});

test('STALE database candidates never count as current recall, even with the original ID and digest', () => {
  const memory = { id: 'memory', sourceKind: 'PROJECT_MEMORY', projectId: 'project', memoryId: 'memory-id', memoryVersion: 1, content: 'needle reference' };
  const row = candidate(); row.sourceKind = 'PROJECT_MEMORY'; row.attribution.sourceKind = 'PROJECT_MEMORY'; row.contentDigest = sha256(memory.content);
  row.location = { memoryId: 'memory-id', memoryVersion: 1 }; row.excerpt = ''; row.freshness = 'STALE';
  const actual = scoreQualityCase({ ...scenario, sourceKinds: ['PROJECT_MEMORY'], criticalEvidence: [{ source: 'memory', line: 1 }] }, [row], [memory], { ...query, coverage: { ...query.coverage, sources: { PROJECT_MEMORY: { snapshotId: 'snapshot' } } } });
  assert.equal(actual.criticalRecall.value, 0); assert.equal(actual.sourceCorrectness.value, 0); assert.equal(actual.integrityErrors.length, 1);
});

test('duplicate candidates and duplicate gold fail independently of returned result count', () => {
  assert.throws(() => scoreQualityCase({ ...scenario, criticalEvidence: [...scenario.criticalEvidence, ...scenario.criticalEvidence] }, [], [source], query), /Duplicate critical/);
  const actual = scoreQualityCase(scenario, [candidate(), candidate()], [source], query);
  assert.equal(actual.criticalRecall.numerator, 1); assert.equal(actual.integrityErrors.length, 1);
  const second = candidate(); second.id = 'b'.repeat(64); second.ordinal = 2;
  assert.ok(scoreQualityCase(scenario, [candidate(), second], [source], query).integrityErrors[0].reasons.includes('DUPLICATE_LOGICAL_SOURCE_LINE'));
});

test('empty gold remains a distinct negative observation with an undefined recall ratio', () => {
  assert.throws(() => scoreQualityCase({ ...scenario, criticalEvidence: [] }, [], [source], query), /nonempty fixed gold/);
  const actual = scoreQualityCase({ ...scenario, expectation: 'NEGATIVE', criticalEvidence: [] }, [], [source], query);
  assert.equal(actual.criticalRecall.value, null); assert.equal(actual.criticalRecall.denominator, 0);
  assert.deepEqual(actual.qualityGaps, []);
  assert.equal(scoreQualityCase({ ...scenario, expectation: 'NEGATIVE', criticalEvidence: [] }, [candidate()], [source], query).qualityGaps[0].code, 'NEGATIVE_QUERY_RETURNED_CANDIDATES');
});

test('summary aggregates integer denominators and reports small-sample timings without excluding misses', () => {
  const one = scoreQualityCase(scenario, [candidate()], [source], query), missed = scoreQualityCase(scenario, [], [source], query);
  const actual = summarizeQuality([{ metrics: one, httpAndPaginationMillis: 12 }, { metrics: missed, httpAndPaginationMillis: 8 }]);
  assert.deepEqual(actual.criticalRecallMicro, { numerator: 1, denominator: 2, value: 0.5 });
  assert.equal(actual.httpAndPaginationMillis.median, 8); assert.equal(actual.httpAndPaginationMillis.p95, 12);
  assert.equal(actual.qualityGapCount, 1);
});

test('isolated core environment removes inherited Spring overrides, analyzer settings, secrets and runtime injections', () => {
  const parent = { PATH: 'runtime-path', SystemRoot: 'windows', HOME: 'user-home',
    SPRING_APPLICATION_JSON: '{"workbench":{"data-dir":"unrelated-data"}}', spring_config_additional_location: 'unrelated-config',
    SERVER_PORT: '9999', LOGGING_CONFIG: 'unrelated-logging', MANAGEMENT_SERVER_PORT: '8888',
    WORKBENCH_DATA_DIR: 'unrelated-data', WORKBENCH_SHARED_CAPACITY_DIR: 'user-shared-capacity', WORKBENCH_ANALYSIS_TYPESCRIPT_NODE: 'unrelated-node', WORKBENCH_TOKEN: 'inherited-token',
    JAVA_TOOL_OPTIONS: '-Dworkbench.data-dir=unrelated-data', _JAVA_OPTIONS: '-agentlib:unknown', JDK_JAVA_OPTIONS: 'unknown', CLASSPATH: 'unknown', NODE_OPTIONS: '--require=unknown',
    OPENAI_API_KEY: 'secret', GITHUB_TOKEN: 'secret', npm_config_password: 'secret', GIT_CONFIG_COUNT: '1', GIT_CONFIG_KEY_0: 'core.hooksPath', GIT_CONFIG_VALUE_0: 'unknown' };
  const expected = { PATH: parent.PATH, SystemRoot: parent.SystemRoot, HOME: parent.HOME, WORKBENCH_PORT: '1234', WORKBENCH_DATA_DIR: 'isolated-data', WORKBENCH_TOKEN: 'local-token',
    WORKBENCH_SHARED_CAPACITY_DIR: resolve('isolated-data', 'shared-model-capacity') };
  assert.deepEqual(retrievalChildEnvironment(parent, 'isolated-data', 1234, 'local-token'), expected);
  assert.equal(parent.WORKBENCH_DATA_DIR, 'unrelated-data', 'Parent environment must remain untouched');
  assert.equal(parent.WORKBENCH_SHARED_CAPACITY_DIR, 'user-shared-capacity', 'User shared capacity must remain untouched');
});

test('core and fixture Git receive only current-run configuration pins, including XDG attributes override', () => {
  const parent = { PATH: 'runtime-path', XDG_CONFIG_HOME: 'hostile-xdg', GIT_CONFIG_COUNT: '99',
    GIT_CONFIG_GLOBAL: 'hostile-global', GIT_CONFIG_KEY_0: 'credential.helper', GIT_CONFIG_VALUE_0: 'hostile-helper', GIT_CONFIG_KEY_98: 'unrelated' };
  const actual = retrievalChildEnvironment(parent, 'isolated-data', 1234, 'local-token', { configPath: 'run/empty-config', hooksPath: 'run/empty-hooks' });
  assert.equal(actual.XDG_CONFIG_HOME, 'hostile-xdg', 'Explicit attributesFile must supersede the XDG default');
  assert.deepEqual(Object.fromEntries(Object.entries(actual).filter(([key]) => key.startsWith('GIT_'))), {
    GIT_CONFIG_GLOBAL: 'run/empty-config', GIT_CONFIG_SYSTEM: 'run/empty-config', GIT_CONFIG_NOSYSTEM: '1', GIT_ATTR_NOSYSTEM: '1',
    GIT_CONFIG_COUNT: '3', GIT_CONFIG_KEY_0: 'core.attributesFile', GIT_CONFIG_VALUE_0: 'run/empty-config',
    GIT_CONFIG_KEY_1: 'core.hooksPath', GIT_CONFIG_VALUE_1: 'run/empty-hooks',
    GIT_CONFIG_KEY_2: 'core.excludesFile', GIT_CONFIG_VALUE_2: 'run/empty-config'
  });
  assert.throws(() => retrievalChildEnvironment(parent, 'isolated-data', 1234, 'local-token', { configPath: '', hooksPath: '' }), /isolation paths/);
});
