import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { accessSync, appendFileSync, constants, copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, statSync, writeFileSync } from 'node:fs';
import { basename, delimiter, dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = realpathSync.native(resolve(dirname(fileURLToPath(import.meta.url)), '..'));
const runtime = join(root, '.runtime'); mkdirSync(runtime, { recursive: true });
const operation = realpathSync.native(mkdtempSync(join(realpathSync.native(runtime), 'ci-language-analysis-')));
const testClass = 'dev.agentworkbench.LanguageAnalysisSupervisorTest';
const testMethod = 'explicitlyRequiredPinnedTypeScriptPerformsARealSupervisorRoundtrip';
const pins = Object.freeze({
  version: '5.7.2', libraryCount: 95,
  workerSha256: '7b12599325efc982b6da84f091e09dd33a98b1931d905c0a6fbfb7e4e9c00a4a',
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
save('start.json', { recordedAt: now(), root, operation, testClass, testMethod,
  scope: 'Explicit CI fixture using already provisioned Node and Maven; this does not establish production Node supply-chain trust.' });
const result = { status: 'FAILED', startedAt: now(), operation, testClass, testMethod };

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
  for (const key of Object.keys(env)) if (injections.has(key.toUpperCase()) || key.toUpperCase().startsWith('WORKBENCH_ANALYSIS_TYPESCRIPT_')) delete env[key];
  Object.assign(env, {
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
    '-Dworkbench.analysis.typescript.real.required=true', `-Dtest=LanguageAnalysisSupervisorTest#${testMethod}`,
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
  const outcome = await invoke(command, commandArgs, env);
  result.command = outcome;
  const expectedReport = join(root, 'core/target/surefire-reports', `TEST-${testClass}-${suffix}.xml`);
  let reportBytes;
  if (existsSync(expectedReport)) {
    const reportPath = realpathSync.native(expectedReport);
    copyFileSync(reportPath, join(operation, 'surefire.xml'), constants.COPYFILE_EXCL);
    reportBytes = readFileSync(reportPath);
    result.report = { source: reportPath, savedAs: 'surefire.xml', sha256: sha256(reportBytes) };
  }
  assert.equal(outcome.failure, null, 'Maven launch failed');
  assert.equal(outcome.code, 0, 'Required real TypeScript Maven fixture failed');
  assert.equal(outcome.signal, null, 'Required Maven fixture was interrupted');
  const exit = JSON.parse(readFileSync(join(operation, 'exit.json'), 'utf8'));
  assert.equal(exit.observed, true); assert.equal(exit.code, 0); assert.equal(exit.signal, null);
  assert.ok(reportBytes, 'Required unique Surefire report is missing');
  const xml = reportBytes.toString('utf8');
  const suite = xml.match(/<testsuite\b([^>]*)>/);
  assert.ok(suite, 'Required Surefire testsuite report is missing');
  for (const [name, expected] of Object.entries({ tests: '1', errors: '0', failures: '0', skipped: '0' })) assert.equal(attribute(suite[1], name), expected, `Required fixture ${name} mismatch`);
  assert.equal(attribute(suite[1], 'name'), `${testClass}(${suffix})`, 'Unexpected Surefire suite');
  const cases = [...xml.matchAll(/<testcase\b([^>]*)>/g)];
  assert.equal(cases.length, 1, 'Exactly the requested fixture must execute');
  assert.equal(attribute(cases[0][1], 'name'), testMethod, 'Wrong real fixture executed');
  assert.equal(attribute(cases[0][1], 'classname'), testClass, 'Unexpected fixture class');
  assert.ok(!/<(?:skipped|failure|error)\b/.test(xml), 'Required fixture was skipped or failed');
  Object.assign(result.report, { tests: 1, errors: 0, failures: 0, skipped: 0 });
  result.status = 'REQUIRED_REAL_TYPESCRIPT_FIXTURE_PASSED';
} catch (error) {
  result.failure = { name: error.name, code: error.code ?? null, message: error.message };
  process.exitCode = 1;
} finally {
  for (const name of ['exit', 'close']) if (!existsSync(join(operation, `${name}.json`))) save(`${name}.json`, { observed: false, recordedAt: now() });
  result.logs = Object.entries(logs).map(([stream, path]) => { const bytes = readFileSync(path); return { stream, file: basename(path), byteLength: bytes.length, sha256: sha256(bytes) }; });
  result.finishedAt = now(); save('result.json', result);
  console.log(`Private TypeScript fixture: ${result.status}; evidence: ${operation}`);
}
