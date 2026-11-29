import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, mkdir, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { compilerProbeEnvironment, packagedJavaModules, preparePackagedJavaRuntime, runtimeImageInventory } from './packaged-java-runtime.mjs';

const exe = name => process.platform === 'win32' ? `${name}.exe` : name;

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'workbench-runtime-lifecycle-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const home = join(root, 'jdk');
  await mkdir(join(home, 'bin'), { recursive: true }); await mkdir(join(home, 'jmods'));
  await writeFile(join(home, 'release'), 'JAVA_VERSION="21.0.13"\n');
  for (const name of ['java', 'javac', 'jlink']) await writeFile(join(home, 'bin', exe(name)), `fixed-${name}`);
  for (const name of ['java.base', 'jdk.compiler', 'jdk.zipfs']) await writeFile(join(home, 'jmods', `${name}.jmod`), `fixed-${name}`);
  const calls = [];
  const runImpl = async (command, args, options) => {
    calls.push({ command, args, options });
    if (command.endsWith(exe('jlink'))) {
      assert.ok(args.includes('java.se,jdk.unsupported,jdk.crypto.ec,jdk.charsets,jdk.compiler,jdk.zipfs'));
      const output = args[args.indexOf('--output') + 1];
      await mkdir(join(output, 'bin'), { recursive: true }); await mkdir(join(output, 'lib'));
      await writeFile(join(output, 'bin', exe('java')), 'fixed-image-java');
      await writeFile(join(output, 'lib', 'modules'), 'fixed-image-modules');
    }
    return { code: 0, signal: null, stdout: command.endsWith(exe('java')) ? 'WORKBENCH_JAVA21_COMPILER_PROBE_OK\n' : '', stderr: '' };
  };
  return { root, home, calls, runImpl };
}

async function operations(root) {
  const parent = join(root, '.runtime', 'java-runtime-preparation');
  return (await readdir(parent)).map(name => join(parent, name));
}

test('compiler probe removes JVM and compiler injection variables case insensitively', () => {
  const env = compilerProbeEnvironment('fixed-home', { PATH: 'fixed-path', JAVA_TOOL_OPTIONS: '-javaagent:project', jdk_java_options: 'project', JDK_JAVAC_OPTIONS: '@project', _JAVA_OPTIONS: 'project', ClassPath: 'project', KEEP: 'value' });
  assert.deepEqual(env, { PATH: 'fixed-path', KEEP: 'value', JAVA_HOME: 'fixed-home' });
  assert.ok(packagedJavaModules.includes('jdk.compiler')); assert.ok(packagedJavaModules.includes('jdk.zipfs'));
});

test('unverified existing runtime is preserved and replaced only after compiler probe', async t => {
  const f = await fixture(t), image = join(f.root, '.runtime', 'jre');
  await mkdir(image, { recursive: true }); await writeFile(join(image, 'old-image'), 'preserve-original');
  const result = await preparePackagedJavaRuntime({ root: f.root, javaHome: f.home }, { runImpl: f.runImpl });
  assert.equal(result.reused, false); assert.equal(result.status, 'VERIFIED');
  assert.equal(await readFile(join(result.archivedImagePath, 'old-image'), 'utf8'), 'preserve-original');
  assert.equal(result.imageSha256, (await runtimeImageInventory(image)).sha256);
  assert.deepEqual(f.calls.map(call => call.command.split(/[\\/]/).at(-1)), [exe('javac'), exe('jlink'), exe('java')]);
  assert.ok(f.calls[2].command.includes('java-runtime-preparation'));
  await assert.rejects(readFile(join(f.root, '.runtime', 'jre-preparation.lock')), { code: 'ENOENT' });
});

test('verified image is re-probed; changed image bytes trigger a fresh preserved replacement', async t => {
  const f = await fixture(t), options = { root: f.root, javaHome: f.home };
  const first = await preparePackagedJavaRuntime(options, { runImpl: f.runImpl });
  const second = await preparePackagedJavaRuntime(options, { runImpl: f.runImpl });
  assert.equal(second.reused, true); assert.equal(second.imageSha256, first.imageSha256);
  assert.equal(f.calls.filter(call => call.command.endsWith(exe('jlink'))).length, 1);
  assert.equal(f.calls.filter(call => call.command.endsWith(exe('java'))).length, 2);
  await writeFile(join(first.imagePath, 'lib', 'modules'), 'changed-image-modules');
  const third = await preparePackagedJavaRuntime(options, { runImpl: f.runImpl });
  assert.equal(third.reused, false);
  assert.equal(await readFile(join(third.archivedImagePath, 'lib', 'modules'), 'utf8'), 'changed-image-modules');
});

test('changed source JDK identity rebuilds even if the previous runtime has a marker', async t => {
  const f = await fixture(t), options = { root: f.root, javaHome: f.home };
  const first = await preparePackagedJavaRuntime(options, { runImpl: f.runImpl });
  await writeFile(join(f.home, 'jmods', 'jdk.compiler.jmod'), 'changed-compiler-input');
  const next = await preparePackagedJavaRuntime(options, { runImpl: f.runImpl });
  assert.equal(next.reused, false); assert.notEqual(next.input.source.sha256, first.input.source.sha256);
});

test('compiler probe failure preserves original runtime and failed candidate', async t => {
  const f = await fixture(t), image = join(f.root, '.runtime', 'jre');
  await mkdir(image, { recursive: true }); await writeFile(join(image, 'old-image'), 'original');
  const failure = new Error('fixed probe failure');
  const runImpl = async (...args) => { if (args[0].endsWith(exe('java'))) throw failure; return f.runImpl(...args); };
  await assert.rejects(preparePackagedJavaRuntime({ root: f.root, javaHome: f.home }, { runImpl }), error => error === failure);
  assert.equal(await readFile(join(image, 'old-image'), 'utf8'), 'original');
  const [operation] = await operations(f.root), receipt = JSON.parse(await readFile(join(operation, 'failed.json'), 'utf8'));
  assert.equal(receipt.error, 'fixed probe failure'); assert.equal(receipt.candidatePublished, false);
  assert.equal(await readFile(join(receipt.candidate, 'lib', 'modules'), 'utf8'), 'fixed-image-modules');
});

test('false probe output and source drift cannot publish a candidate', async t => {
  const f = await fixture(t), options = { root: f.root, javaHome: f.home };
  const wrongOutput = async (...args) => { const result = await f.runImpl(...args); return args[0].endsWith(exe('java')) ? { ...result, stdout: 'NOT_CONFIRMED\n' } : result; };
  await assert.rejects(preparePackagedJavaRuntime(options, { runImpl: wrongOutput }), /exact compiler probe receipt/);
  const sourceDrift = async (...args) => { const result = await f.runImpl(...args); if (args[0].endsWith(exe('java'))) await writeFile(join(f.home, 'jmods', 'jdk.compiler.jmod'), 'drift'); return result; };
  await assert.rejects(preparePackagedJavaRuntime(options, { runImpl: sourceDrift }), /Source JDK changed/);
  await assert.rejects(readFile(join(f.root, '.runtime', 'jre', 'bin', exe('java'))), { code: 'ENOENT' });
});

test('concurrent preparation lock is preserved rather than guessed stale', async t => {
  const f = await fixture(t), runtime = join(f.root, '.runtime');
  await mkdir(runtime); await writeFile(join(runtime, 'jre-preparation.lock'), 'existing-owner');
  await assert.rejects(preparePackagedJavaRuntime({ root: f.root, javaHome: f.home }, { runImpl: f.runImpl }), { code: 'EEXIST' });
  assert.equal(await readFile(join(runtime, 'jre-preparation.lock'), 'utf8'), 'existing-owner'); assert.equal(f.calls.length, 0);
});

test('changed lock never masks the original command failure', async t => {
  const f = await fixture(t), failure = new Error('original-command-failure');
  const runImpl = async () => {
    await writeFile(join(f.root, '.runtime', 'jre-preparation.lock'), 'different-owner');
    throw failure;
  };
  await assert.rejects(preparePackagedJavaRuntime({ root: f.root, javaHome: f.home }, { runImpl }), error => error === failure);
  assert.equal(await readFile(join(f.root, '.runtime', 'jre-preparation.lock'), 'utf8'), 'different-owner');
  const [operation] = await operations(f.root), cleanup = JSON.parse(await readFile(join(operation, 'lock-cleanup-failed.json'), 'utf8'));
  assert.equal(cleanup.originalError, 'original-command-failure');
});

test('candidate byte changes during the probe fail without moving the original image', async t => {
  const f = await fixture(t), image = join(f.root, '.runtime', 'jre');
  await mkdir(image, { recursive: true }); await writeFile(join(image, 'original'), 'known-old-image');
  const runImpl = async (...args) => {
    const result = await f.runImpl(...args);
    if (args[0].endsWith(exe('java'))) await writeFile(join(args[0], '..', '..', 'lib', 'modules'), 'changed-during-probe');
    return result;
  };
  await assert.rejects(preparePackagedJavaRuntime({ root: f.root, javaHome: f.home }, { runImpl }), /changed during its compiler probe/);
  assert.equal(await readFile(join(image, 'original'), 'utf8'), 'known-old-image');
});

test('non-21 JDK and missing compiler module fail before launching commands', async t => {
  const f = await fixture(t), options = { root: f.root, javaHome: f.home };
  await writeFile(join(f.home, 'release'), 'JAVA_VERSION="22.0.1"\n');
  await assert.rejects(preparePackagedJavaRuntime(options, { runImpl: f.runImpl }), /explicit Java 21 JDK/);
  await writeFile(join(f.home, 'release'), 'JAVA_VERSION="21.0.13"\n');
  await rm(join(f.home, 'jmods', 'jdk.compiler.jmod'));
  await assert.rejects(preparePackagedJavaRuntime(options, { runImpl: f.runImpl }), /missing compiler/); assert.equal(f.calls.length, 0);
});

test('inventory includes new files and detects internal content changes', async t => {
  const f = await fixture(t), image = join(f.root, 'inventory');
  await mkdir(image); await writeFile(join(image, 'a'), 'same');
  const first = await runtimeImageInventory(image);
  await writeFile(join(image, 'a'), 'diff');
  const second = await runtimeImageInventory(image);
  assert.notEqual(first.sha256, second.sha256);
  await writeFile(join(image, 'b'), 'added');
  const third = await runtimeImageInventory(image);
  assert.equal(third.entries.length, 2); assert.notEqual(second.sha256, third.sha256);
});
