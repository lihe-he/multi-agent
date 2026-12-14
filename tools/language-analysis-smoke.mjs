import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { accessSync, appendFileSync, constants, copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, statSync, writeFileSync } from 'node:fs';
import { basename, delimiter, dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const flags = process.argv.slice(2);
assert.ok(flags.length === 0 || (flags.length === 1 && ['--source', '--public-symbols'].includes(flags[0])), 'Only --source, --public-symbols or no arguments are supported');
const sourceMode = flags[0] === '--source';
const publicMode = flags[0] === '--public-symbols';
const root = realpathSync.native(resolve(dirname(fileURLToPath(import.meta.url)), '..'));
const runtime = join(root, '.runtime'); mkdirSync(runtime, { recursive: true });
const operation = realpathSync.native(mkdtempSync(join(realpathSync.native(runtime), publicMode ? 'ci-language-analysis-public-' : sourceMode ? 'ci-language-analysis-source-' : 'ci-language-analysis-')));
const temporary = join(operation, 'tmp'); mkdirSync(temporary);
const testClass = publicMode ? 'dev.agentworkbench.PublicSymbolModelRoundtrip' : sourceMode ? 'dev.agentworkbench.SourceEngineRoundtrip' : 'dev.agentworkbench.LanguageAnalysisSupervisorTest';
const testMethod = sourceMode || publicMode ? null : 'explicitlyRequiredPinnedTypeScriptPerformsARealSupervisorRoundtrip';
const expectedMethods = Object.freeze(publicMode ? [
  'actualPublicSymbolSelectionBindsTheFirstModelRequestAndChangedDependencyPreventsAllCalls(boolean)[1]',
  'actualPublicSymbolSelectionBindsTheFirstModelRequestAndChangedDependencyPreventsAllCalls(boolean)[2]'
] : sourceMode ? [
  'registeredSourceRoundtripUsesOriginalWorkerAndReleasesTheOnlyProcessSlot(boolean)[1]',
  'registeredSourceRoundtripUsesOriginalWorkerAndReleasesTheOnlyProcessSlot(boolean)[2]',
  'registeredLocationQueriesBindTheirActualWorkerResultToTheNextHttpRequest(String)[1]',
  'registeredLocationQueriesBindTheirActualWorkerResultToTheNextHttpRequest(String)[2]',
  'absentExplicitRuntimeKeepsTheActualModelFlowAndReportsUnavailable'
] : [testMethod]);
const captureWindowsMethod = 'windowsJunctionIsActuallyCreatedAndCannotExposeExternalSource';
const captureMethods = Object.freeze([
  'projectMetadataAndPinnedLibrariesProduceStrictNamespacedManifest2',
  'projectLibraryNamedSourceDoesNotCollideWithTrustedLibraryRoot',
  ...Array.from({ length: 11 }, (_, index) => `sensitivePathsAreNeverOpened(String)[${index + 1}]`),
  'invalidUtf8IsOmittedAndValidUtf8IsPreservedWithoutNormalization',
  'fileByteTotalByteAndCountLimitsKeepExplicitOmissions',
  'modificationAfterReadIsOmittedBeforeObjectPublication',
  'deniedScopesAndGitPathsAreNotOpenedOrAddedToManifest',
  'unsupportedFilesAndExcludedDirectoriesCannotClaimCompleteSourceSet',
  'depthLimitIsAnExplicitDirectoryGap',
  'directoryReadFailureProducesExplicitGapWithoutOpeningProjectFiles',
  'hardLinksAreActuallyCreatedAndRejectedBeforeReading',
  captureWindowsMethod,
  'invalidIdsLocksAndUntrustedLibrariesFailBeforeWriterReservation',
  'registeredObjectReadDoesNotFallBackToLaterWorkspaceBytes'
]);
const fixtures = Object.freeze([
  Object.freeze({ testClass, expectedMethods, skippedMethods: Object.freeze([]) }),
  ...(publicMode ? [Object.freeze({ testClass: 'dev.agentworkbench.PublicSymbolTaskRoundtrip', expectedMethods: Object.freeze([
    'realTaskEngineBindsReadyWorkspaceScopeOwnershipPagesReplayAndRevocation',
    'delayedRealNativeLaunchReceiptKeepsTaskUnknownAndBlocksFurtherAnalysisAcrossReopen'
  ]), skippedMethods: Object.freeze([]) })] : []),
  ...(sourceMode ? [
    Object.freeze({ testClass: 'dev.agentworkbench.SourceSnapshotCaptureRoundtrip', expectedMethods: captureMethods,
      skippedMethods: Object.freeze(process.platform === 'win32' ? [] : [captureWindowsMethod]) }),
    Object.freeze({ testClass: 'dev.agentworkbench.NativeRootSourceRoundtrip', expectedMethods: Object.freeze([
      ...Array.from({ length: 3 }, (_, index) => `nativeWorkerUsesOnlyTheAuthorizedRegisteredView(String, int)[${index + 1}]`),
      ...Array.from({ length: 2 }, (_, index) => `singleReadOrSearchPermissionNeverStartsACapture(String)[${index + 1}]`),
      ...Array.from({ length: 4 }, (_, index) => `registeredViewRejectsRereadsAfterRevocation(String)[${index + 1}]`)
    ]), skippedMethods: Object.freeze([]) }),
    Object.freeze({ testClass: 'dev.agentworkbench.NativeRootSourceRepairRoundtrip', expectedMethods: Object.freeze([
      'pipelineRepairCapturesImplementedSourcesAndKeepsEachStageInputFixed(String)[1]',
      'pipelineRepairCapturesImplementedSourcesAndKeepsEachStageInputFixed(String)[2]',
      'pipelineRepairSurvivesBudgetExhaustionAndRestart(String)[1]',
      'pipelineRepairSurvivesBudgetExhaustionAndRestart(String)[2]',
      'pipelineRepairSurvivesPauseAndRestart(String)[1]',
      'pipelineRepairSurvivesPauseAndRestart(String)[2]'
    ]), skippedMethods: Object.freeze([]) })
  ] : [])
]);
const pins = Object.freeze({
  version: '5.7.2', libraryCount: 95,
  workerSha256: '43e5f4584bdfdbf1adfb293aaa0b4d32aec1fada7b6d4ed02b6e1a50e9b0b195',
  compilerSha256: '9e2becd9f76b5b1048ff907b824c61cc164efcfbe1e3b34681c20b9adc912d3a',
  libraryManifestSha256: 'b3db88f6ecaa17dd7766c30326204777f4e1bdc69255e289abd44b1a45d8d9ac'
});
const now = () => new Date().toISOString();
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
const save = (name, value) => writeFileSync(join(operation, name), JSON.stringify(value, null, 2) + '\n', { flag: 'wx' });
const driverPath = realpathSync.native(fileURLToPath(import.meta.url));
const driverBytes = readFileSync(driverPath);
writeFileSync(join(operation, 'driver-source.mjs'), driverBytes, { flag: 'wx' });
save('driver-source.json', { recordedAt: now(), path: driverPath, savedAs: 'driver-source.mjs', byteLength: driverBytes.length, sha256: sha256(driverBytes) });
const logs = Object.fromEntries(['stdout', 'stderr'].map(name => [name, join(operation, `${name}.log`)]));
for (const path of Object.values(logs)) writeFileSync(path, '', { flag: 'wx' });
save('start.json', { recordedAt: now(), root, operation, sourceMode, publicMode, testClass, testMethod, expectedMethods, fixtures,
  scope: 'Explicit CI fixture using already provisioned Node and Maven; this does not establish production Node supply-chain trust.' });
const result = { status: 'FAILED', startedAt: now(), operation, sourceMode, publicMode, testClass, testMethod, expectedMethods, fixtures, reports: [] };

function executable(name, env) {
  const searchPath = Object.entries(env).find(([key]) => key.toUpperCase() === 'PATH')?.[1];
  assert.ok(searchPath, 'Provisioned PATH is required');
  for (const entry of searchPath.split(delimiter).filter(Boolean)) {
    try {
      const path = realpathSync.native(join(entry.replace(/^"(.*)"$/, '$1'), name));
      if (!statSync(path).isFile()) continue;
      accessSync(path, process.platform === 'win32' ? constants.F_OK : constants.X_OK);
      return path;
    } catch (error) {
      if (!['ENOENT', 'ENOTDIR', 'EACCES'].includes(error.code)) throw error;
    }
  }
  throw new Error(`Provisioned ${name} was not found`);
}

async function invoke(command, args, env) {
  save('command.json', { recordedAt: now(), command, args, cwd: root });
  return await new Promise(resolveCommand => {
    const child = spawn(command, args, { cwd: root, env, shell: false, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
    let failure = null;
    child.once('spawn', () => save('spawn.json', { recordedAt: now(), pid: child.pid }));
    child.once('error', error => {
      failure = { name: error.name, code: error.code ?? null };
      save('command-error.json', { recordedAt: now(), ...failure });
    });
    child.once('exit', (code, signal) => save('exit.json', { observed: true, recordedAt: now(), pid: child.pid, code, signal }));
    for (const name of ['stdout', 'stderr']) child[name].on('data', bytes => appendFileSync(logs[name], bytes));
    child.once('close', (code, signal) => {
      save('close.json', { observed: true, recordedAt: now(), pid: child.pid ?? null, code, signal });
      resolveCommand({ code, signal, failure });
    });
  });
}

function attribute(text, name) {
  const match = text.match(new RegExp(`\\b${name}="([^"]*)"`));
  assert.ok(match, `Missing Surefire ${name} attribute`);
  return match[1];
}

try {
  const node = realpathSync.native(process.execPath);
  const worker = realpathSync.native(join(root, 'core/src/main/resources/symbols/typescript-worker.cjs'));
  const compiler = realpathSync.native(join(root, 'web/node_modules/typescript/lib/typescript.js'));
  const libraryDirectory = realpathSync.native(dirname(compiler));
  const nodeSha256 = sha256(readFileSync(node));
  assert.equal(sha256(readFileSync(worker)), pins.workerSha256, 'Pinned worker bytes changed');
  assert.equal(sha256(readFileSync(compiler)), pins.compilerSha256, 'Pinned TypeScript compiler bytes changed');
  const libraries = readdirSync(libraryDirectory).filter(name => /^lib\.[a-z0-9.]+\.d\.ts$/.test(name)).sort().map(name => {
    const path = realpathSync.native(join(libraryDirectory, name));
    assert.equal(dirname(path), libraryDirectory, 'Pinned library resolved outside its provisioned directory');
    const bytes = readFileSync(path);
    return { byteLength: bytes.length, path: name, sha256: sha256(bytes) };
  });
  assert.equal(libraries.length, pins.libraryCount, 'Pinned TypeScript library count changed');
  assert.equal(sha256(JSON.stringify(libraries)), pins.libraryManifestSha256, 'Pinned TypeScript library manifest changed');

  const env = { ...process.env };
  const injections = new Set(['JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'JDK_JAVAC_OPTIONS', 'CLASSPATH', 'MAVEN_OPTS', 'MAVEN_ARGS']);
  for (const key of Object.keys(env)) if (injections.has(key.toUpperCase()) || ['TEMP', 'TMP'].includes(key.toUpperCase()) || key.toUpperCase().startsWith('WORKBENCH_ANALYSIS_TYPESCRIPT_')) delete env[key];
  Object.assign(env, {
    TEMP: temporary,
    TMP: temporary,
    WORKBENCH_SHARED_CAPACITY_DIR: join(operation, 'shared-model-capacity'),
    WORKBENCH_ANALYSIS_TYPESCRIPT_NODE: node,
    WORKBENCH_ANALYSIS_TYPESCRIPT_NODE_SHA256: nodeSha256,
    WORKBENCH_ANALYSIS_TYPESCRIPT_WORKER: worker,
    WORKBENCH_ANALYSIS_TYPESCRIPT_WORKER_SHA256: pins.workerSha256,
    WORKBENCH_ANALYSIS_TYPESCRIPT_COMPILER: compiler,
    WORKBENCH_ANALYSIS_TYPESCRIPT_COMPILER_SHA256: pins.compilerSha256,
    WORKBENCH_ANALYSIS_TYPESCRIPT_LIBRARY_DIRECTORY: libraryDirectory,
    WORKBENCH_ANALYSIS_TYPESCRIPT_LIBRARY_MANIFEST_SHA256: pins.libraryManifestSha256
  });
  const maven = executable(process.platform === 'win32' ? 'mvn.cmd' : 'mvn', env);
  const suffix = basename(operation);
  const args = ['-B', '-ntp', '-f', realpathSync.native(join(root, 'core/pom.xml')),
    `-Djava.io.tmpdir=${temporary}`,
    '-Dworkbench.analysis.typescript.real.required=true', `-Dtest=${sourceMode || publicMode ? fixtures.map(fixture => fixture.testClass.split('.').at(-1)).join(',') : `LanguageAnalysisSupervisorTest#${testMethod}`}`,
    ...(sourceMode || publicMode ? [`-Dworkbench.source.test.node=${node}`, `-Dworkbench.source.test.compiler=${compiler}`, `-Dworkbench.capture.trustedLibraries=${libraryDirectory}`] : []),
    ...(publicMode ? [`-Dworkbench.publicsymbol.test.evidence=${operation}`, `-Dworkbench.public.symbol.task.evidence=${operation}`, `-Dworkbench.public.symbol.task.worker=${worker}`] : []),
    '-DfailIfNoTests=true', '-Dsurefire.failIfNoSpecifiedTests=true', `-Dsurefire.reportNameSuffix=${suffix}`, 'test'];
  save('inputs.json', { recordedAt: now(), node: { path: node, version: process.version, sha256: nodeSha256 },
    worker, compiler, libraryDirectory, pins, libraries, maven, args,
    configuredNames: Object.keys(env).filter(key => key.startsWith('WORKBENCH_ANALYSIS_TYPESCRIPT_')).sort() });
  let command = maven, commandArgs = args;
  if (process.platform === 'win32') {
    const systemRoot = Object.entries(env).find(([key]) => key.toUpperCase() === 'SYSTEMROOT')?.[1];
    assert.ok(systemRoot, 'Provisioned Windows SystemRoot is required');
    command = realpathSync.native(join(systemRoot, 'System32/WindowsPowerShell/v1.0/powershell.exe'));
    const quote = value => `'${value.replaceAll("'", "''")}'`;
    const script = `$ErrorActionPreference = 'Stop'; & ${[maven, ...args].map(quote).join(' ')}; if ($null -eq $LASTEXITCODE) { exit 1 }; exit $LASTEXITCODE`;
    commandArgs = ['-NoLogo', '-NoProfile', '-NonInteractive', '-EncodedCommand', Buffer.from(script, 'utf16le').toString('base64')];
  }
  const expectedReports = fixtures.map(fixture => ({ fixture,
    path: join(root, 'core/target/surefire-reports', `TEST-${fixture.testClass}-${suffix}.xml`),
    savedAs: sourceMode || publicMode ? `surefire-${fixture.testClass.split('.').at(-1)}.xml` : 'surefire.xml'
  }));
  for (const report of expectedReports) assert.equal(existsSync(report.path), false, 'Required unique Surefire report already exists before execution');
  const outcome = await invoke(command, commandArgs, env);
  result.command = outcome;
  for (const report of expectedReports) {
    if (!existsSync(report.path)) continue;
    const reportPath = realpathSync.native(report.path);
    copyFileSync(reportPath, join(operation, report.savedAs), constants.COPYFILE_EXCL);
    report.bytes = readFileSync(reportPath);
    report.receipt = { testClass: report.fixture.testClass, source: reportPath, savedAs: report.savedAs, sha256: sha256(report.bytes) };
    result.reports.push(report.receipt);
  }
  result.report = result.reports[0];
  assert.equal(outcome.failure, null, 'Maven launch failed');
  assert.equal(outcome.code, 0, 'Required real TypeScript Maven fixture failed');
  assert.equal(outcome.signal, null, 'Required Maven fixture was interrupted');
  for (const name of ['exit', 'close']) {
    const observation = JSON.parse(readFileSync(join(operation, `${name}.json`), 'utf8'));
    assert.equal(observation.observed, true); assert.equal(observation.code, 0); assert.equal(observation.signal, null);
  }
  const observedReports = readdirSync(join(root, 'core/target/surefire-reports')).filter(name => name.startsWith('TEST-') && name.endsWith(`-${suffix}.xml`)).sort();
  assert.deepEqual(observedReports, expectedReports.map(report => basename(report.path)).sort(), 'Unexpected unique Surefire report set');
  for (const report of expectedReports) {
    assert.ok(report.bytes, `Required unique Surefire report is missing: ${report.fixture.testClass}`);
    const xml = report.bytes.toString('utf8');
    const suites = [...xml.matchAll(/<testsuite\b([^>]*)>/g)];
    assert.equal(suites.length, 1, 'Exactly one Surefire testsuite per report is required');
    const fixture = report.fixture;
    for (const [name, expected] of Object.entries({ tests: String(fixture.expectedMethods.length), errors: '0', failures: '0', skipped: String(fixture.skippedMethods.length) })) {
      assert.equal(attribute(suites[0][1], name), expected, `Required fixture ${fixture.testClass} ${name} mismatch`);
    }
    assert.equal(attribute(suites[0][1], 'name'), `${fixture.testClass}(${suffix})`, 'Unexpected Surefire suite');
    const cases = [...xml.matchAll(/<testcase\b([^>]*?)(?:\/>|>([\s\S]*?)<\/testcase>)/g)];
    assert.equal(cases.length, fixture.expectedMethods.length, 'Exactly the requested fixtures must execute');
    assert.deepEqual(cases.map(item => attribute(item[1], 'name')).sort(), [...fixture.expectedMethods].sort(), 'Wrong real fixtures executed');
    for (const item of cases) assert.equal(attribute(item[1], 'classname'), fixture.testClass, 'Unexpected fixture class');
    assert.ok(!/<(?:failure|error)\b/.test(xml), 'Required fixture failed');
    const skippedMethods = cases.filter(item => /<skipped\b/.test(item[2] ?? '')).map(item => attribute(item[1], 'name')).sort();
    assert.deepEqual(skippedMethods, [...fixture.skippedMethods].sort(), 'Only the existing Windows junction test may skip on a non-Windows platform');
    assert.equal([...xml.matchAll(/<skipped\b/g)].length, fixture.skippedMethods.length, 'Unexpected skipped fixture count');
    Object.assign(report.receipt, { tests: fixture.expectedMethods.length, passed: fixture.expectedMethods.length - fixture.skippedMethods.length,
      errors: 0, failures: 0, skipped: fixture.skippedMethods.length, methods: [...fixture.expectedMethods], skippedMethods });
  }
  result.status = publicMode ? 'REQUIRED_PUBLIC_SYMBOL_MODEL_AND_TASK_FIXTURES_PASSED' : sourceMode ? 'REQUIRED_SOURCE_ENGINE_AND_CAPTURE_FIXTURES_PASSED' : 'REQUIRED_REAL_TYPESCRIPT_FIXTURE_PASSED';
} catch (error) {
  result.failure = { name: error.name, code: error.code ?? null, message: error.message };
  process.exitCode = 1;
} finally {
  for (const name of ['exit', 'close']) if (!existsSync(join(operation, `${name}.json`))) save(`${name}.json`, { observed: false, recordedAt: now() });
  result.logs = Object.entries(logs).map(([stream, path]) => { const bytes = readFileSync(path); return { stream, file: basename(path), byteLength: bytes.length, sha256: sha256(bytes) }; });
  result.finishedAt = now(); save('result.json', result);
  if (result.failure) console.error(`Fixture verification failure: ${JSON.stringify(result.failure)}`);
  console.log(`${publicMode ? 'Public symbols' : sourceMode ? 'SOURCE Engine' : 'Private TypeScript'} fixture: ${result.status}; evidence: ${operation}`);
}
