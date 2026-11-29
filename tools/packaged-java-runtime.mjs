import { createHash, randomUUID } from 'node:crypto';
import { createReadStream } from 'node:fs';
import { lstat, mkdir, open, readFile, readdir, realpath, rename, unlink, writeFile } from 'node:fs/promises';
import { spawn } from 'node:child_process';
import { isAbsolute, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

export const packagedJavaModules = Object.freeze(['java.se', 'jdk.unsupported', 'jdk.crypto.ec', 'jdk.charsets', 'jdk.compiler', 'jdk.zipfs']);
const markerName = '.workbench-runtime.json';
const sourcePath = fileURLToPath(new URL('./JavaCompilerRuntimeProbe.java', import.meta.url));
const digest = value => createHash('sha256').update(value).digest('hex');
const stable = value => JSON.stringify(value);
const executable = name => process.platform === 'win32' ? `${name}.exe` : name;

function inside(parent, child) {
  const path = relative(parent, child);
  if (!path || path === '..' || path.startsWith(`..${sep}`) || isAbsolute(path)) throw new Error('Runtime paths must remain inside the selected runtime directory.');
  return child;
}

async function optionalStat(path) {
  try { return await lstat(path); } catch (error) { if (error.code === 'ENOENT') return null; throw error; }
}

async function directory(path) {
  const info = await lstat(path);
  if (!info.isDirectory() || info.isSymbolicLink()) throw new Error(`Runtime directory is not a real directory: ${path}`);
}

async function fileIdentity(path) {
  const before = await lstat(path);
  if (!before.isFile() || before.isSymbolicLink()) throw new Error(`Runtime input must be a regular file: ${path}`);
  const hash = createHash('sha256'); let bytes = 0;
  for await (const chunk of createReadStream(path)) { hash.update(chunk); bytes += chunk.length; }
  const after = await lstat(path);
  if (bytes !== before.size || before.size !== after.size || before.mtimeMs !== after.mtimeMs || before.ino !== after.ino) throw new Error(`Runtime input changed during capture: ${path}`);
  return { bytes, sha256: hash.digest('hex'), mode: before.mode & 0o777 };
}

export async function runtimeImageInventory(root) {
  root = resolve(root); await directory(root);
  const entries = [];
  async function visit(current) {
    const names = (await readdir(current)).sort();
    for (const name of names) {
      const path = inside(root, join(current, name)), key = relative(root, path).split(sep).join('/');
      if (key === markerName) continue;
      const info = await lstat(path);
      if (info.isDirectory() && !info.isSymbolicLink()) { entries.push({ path: key, kind: 'directory', mode: info.mode & 0o777 }); await visit(path); }
      else if (info.isFile() && !info.isSymbolicLink()) entries.push({ path: key, kind: 'file', ...await fileIdentity(path) });
      else if (info.isSymbolicLink()) {
        const target = inside(root, await realpath(path));
        const targetInfo = await lstat(target);
        if (!targetInfo.isFile()) throw new Error(`Runtime links may only name internal regular files: ${key}`);
        entries.push({ path: key, kind: 'internal-file-link', target: relative(root, target).split(sep).join('/'), ...await fileIdentity(target) });
      } else throw new Error(`Runtime image contains a special file: ${key}`);
    }
  }
  await visit(root);
  return { entries, sha256: digest(stable(entries)) };
}

async function sourceIdentity(home) {
  await directory(home); await directory(join(home, 'jmods'));
  const release = await readFile(join(home, 'release'), 'utf8');
  if (!/^JAVA_VERSION="21(?:[.\-+"])/m.test(release)) throw new Error('Packaged semantic analysis requires an explicit Java 21 JDK.');
  const names = (await readdir(join(home, 'jmods'))).sort();
  if (!names.includes('jdk.compiler.jmod') || !names.includes('jdk.zipfs.jmod')) throw new Error('Java 21 JDK is missing compiler or ZIP filesystem JMODs.');
  const files = [];
  for (const path of ['release', ...['java', 'javac', 'jlink'].map(name => `bin/${executable(name)}`), ...names.map(name => `jmods/${name}`)]) {
    files.push({ path, ...await fileIdentity(join(home, path)) });
  }
  return { files, modules: [...packagedJavaModules], sha256: digest(stable({ files, modules: packagedJavaModules })) };
}

export function compilerProbeEnvironment(home, parent = process.env) {
  const env = { ...parent, JAVA_HOME: home };
  for (const key of Object.keys(env)) if (['JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'JDK_JAVAC_OPTIONS', 'CLASSPATH'].includes(key.toUpperCase())) delete env[key];
  return env;
}

async function runCommand(command, args, options) {
  const child = spawn(command, args, { cwd: options.cwd, env: options.env, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  const chunks = { stdout: [], stderr: [] }; let bytes = 0, failure;
  for (const name of Object.keys(chunks)) child[name].on('data', chunk => {
    bytes += chunk.length;
    if (bytes > 1024 * 1024) { failure ||= new Error('Runtime preparation command exceeded the output bound.'); child.kill(); }
    else chunks[name].push(chunk);
  });
  const timer = setTimeout(() => { failure ||= new Error('Runtime preparation command timed out.'); child.kill(); }, options.timeout);
  let spawnError;
  child.once('error', error => { spawnError = error; });
  const result = await new Promise(done => child.once('close', (code, signal) => { clearTimeout(timer); done({ code, signal }); }));
  const record = { command, args, ...result, stdout: Buffer.concat(chunks.stdout).toString('utf8'), stderr: Buffer.concat(chunks.stderr).toString('utf8'), failure: (spawnError || failure)?.message || null };
  await writeFile(options.log, `${JSON.stringify(record, null, 2)}\n`, { flag: 'wx' });
  if (spawnError || failure || result.code !== 0 || result.signal) throw new Error(`Runtime preparation failed; original command record preserved: ${options.log}`);
  return record;
}

// A new image is fully checked before the old image is moved; every failed candidate is retained.
export async function preparePackagedJavaRuntime({ root, javaHome, env = process.env }, { runImpl = runCommand } = {}) {
  root = resolve(root); javaHome = await realpath(resolve(javaHome));
  const runtime = inside(root, join(root, '.runtime'));
  await mkdir(runtime, { recursive: true }); await directory(runtime);
  const lock = join(runtime, 'jre-preparation.lock'), operationId = randomUUID();
  const lockBytes = `${JSON.stringify({ operationId, pid: process.pid, startedAt: new Date().toISOString() })}\n`;
  const handle = await open(lock, 'wx');
  let operation, candidate, archived, originalError, published = false;
  const recoveryErrors = [];
  try {
    await handle.writeFile(lockBytes); await handle.close();
    operation = inside(runtime, join(runtime, 'java-runtime-preparation', operationId)); await mkdir(operation, { recursive: true });
    const sourceBefore = await sourceIdentity(javaHome), probeSource = await readFile(sourcePath);
    const input = { schemaVersion: 1, source: sourceBefore, probeSourceSha256: digest(probeSource), platform: process.platform, arch: process.arch };
    await writeFile(join(operation, 'input.json'), `${JSON.stringify(input, null, 2)}\n`, { flag: 'wx' });
    const image = inside(runtime, join(runtime, 'jre')), probe = join(operation, 'probe');
    await mkdir(join(probe, 'classes'), { recursive: true }); await mkdir(join(probe, 'empty'));
    await writeFile(join(probe, 'JavaCompilerRuntimeProbe.java'), probeSource, { flag: 'wx' });
    const childEnv = compilerProbeEnvironment(javaHome, env);
    let sequence = 0;
    const run = async (command, args, cwd, timeout) => runImpl(command, args, { cwd, timeout, env: childEnv, log: join(operation, `command-${++sequence}.json`) });
    await run(join(javaHome, 'bin', executable('javac')), ['-proc:none', '--release', '21', '-classpath', join(probe, 'empty'), '-processorpath', join(probe, 'empty'), '-d', join(probe, 'classes'), join(probe, 'JavaCompilerRuntimeProbe.java')], probe, 30000);
    let reuse = false, previousMarker;
    const previous = await optionalStat(image);
    if (previous) {
      await directory(image);
      try {
        const markerPath = join(image, markerName);
        await fileIdentity(markerPath);
        previousMarker = JSON.parse(await readFile(markerPath, 'utf8'));
        reuse = previousMarker.schemaVersion === 1 && stable(previousMarker.input) === stable(input)
          && previousMarker.imageSha256 === (await runtimeImageInventory(image)).sha256;
      } catch (error) {
        await writeFile(join(operation, 'previous-image-observation.json'), `${JSON.stringify({ reusable: false, reason: error.message }, null, 2)}\n`, { flag: 'wx' });
      }
    }
    candidate = reuse ? image : inside(operation, join(operation, 'image'));
    if (!reuse) await run(join(javaHome, 'bin', executable('jlink')), ['--module-path', join(javaHome, 'jmods'), '--add-modules', packagedJavaModules.join(','), '--strip-debug', '--no-header-files', '--no-man-pages', '--output', candidate], operation, 120000);
    await directory(candidate);
    const beforeProbe = await runtimeImageInventory(candidate);
    const result = await run(join(candidate, 'bin', executable('java')), ['--add-modules', 'jdk.compiler,jdk.zipfs', '-cp', join(probe, 'classes'), 'JavaCompilerRuntimeProbe', probe], probe, 30000);
    if (result.stdout.trim() !== 'WORKBENCH_JAVA21_COMPILER_PROBE_OK' || result.stderr.trim()) throw new Error('Actual packaged runtime did not return the exact compiler probe receipt.');
    const afterProbe = await runtimeImageInventory(candidate);
    if (beforeProbe.sha256 !== afterProbe.sha256) throw new Error('Packaged runtime changed during its compiler probe.');
    if ((await sourceIdentity(javaHome)).sha256 !== sourceBefore.sha256) throw new Error('Source JDK changed while the packaged runtime was prepared.');
    const receipt = { schemaVersion: 1, operationId, recordedAt: new Date().toISOString(), status: 'VERIFIED', reused: reuse, input, imageSha256: afterProbe.sha256, imageInventory: afterProbe.entries, compilerProbe: 'JAVA21_TREE_BINDING_WITH_FIXED_JAR', imagePath: image, archivedImagePath: null };
    if (!reuse) {
      await writeFile(join(candidate, markerName), `${JSON.stringify({ schemaVersion: 1, input, imageSha256: afterProbe.sha256 }, null, 2)}\n`, { flag: 'wx' });
      if (previous) { archived = inside(runtime, join(runtime, `jre-preserved-${operationId}`)); await rename(image, archived); receipt.archivedImagePath = archived; }
      try { await rename(candidate, image); published = true; }
      catch (error) {
        if (archived && !(await optionalStat(image))) {
          try { await rename(archived, image); }
          catch (recoveryError) { recoveryErrors.push({ stage: 'restore-previous-image', error: recoveryError.message }); }
        }
        throw error;
      }
      if ((await runtimeImageInventory(image)).sha256 !== receipt.imageSha256) throw new Error('Published runtime bytes differ from the verified candidate.');
    }
    await writeFile(join(operation, 'verified.json'), `${JSON.stringify(receipt, null, 2)}\n`, { flag: 'wx' });
    return receipt;
  } catch (error) {
    originalError = error;
    if (published && operation) {
      const image = join(runtime, 'jre'), rejected = inside(operation, join(operation, 'rejected-published-image'));
      try {
        await rename(image, rejected);
        candidate = rejected;
        if (archived) await rename(archived, image);
      } catch (recoveryError) { recoveryErrors.push({ stage: 'recover-after-publication-failure', error: recoveryError.message }); }
    }
    if (operation) await writeFile(join(operation, 'failed.json'), `${JSON.stringify({ operationId, recordedAt: new Date().toISOString(), status: 'FAILED', error: error.message, candidate, archivedImage: archived, candidatePublished: published, recoveryErrors, retentionPolicy: 'No old or failed runtime bytes are deleted' }, null, 2)}\n`, { flag: 'wx' }).catch(retentionError => { error.retentionError = retentionError.message; });
    throw error;
  } finally {
    await handle.close().catch(() => {});
    try {
      if (await readFile(lock, 'utf8') !== lockBytes) throw new Error('Runtime preparation lock changed; preserved for manual inspection.');
      await unlink(lock);
    } catch (error) {
      if (operation) await writeFile(join(operation, 'lock-cleanup-failed.json'), `${JSON.stringify({ error: error.message, originalError: originalError?.message || null }, null, 2)}\n`, { flag: 'wx' }).catch(() => {});
      if (!originalError) throw error;
    }
  }
}
