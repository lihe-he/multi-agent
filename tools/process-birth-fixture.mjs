import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync, readlinkSync } from 'node:fs';

// 与核心独立读取 /proc 和 getconf，避免沿用接受核验的 JVM 出生时间换算。
function startTicks(pid) {
  assert.ok(Number.isSafeInteger(pid) && pid > 0);
  const stat = readFileSync('/proc/' + pid + '/stat', 'latin1');
  assert.ok(stat.startsWith(pid + ' ('));
  const end = stat.lastIndexOf(')');
  assert.ok(end > stat.indexOf('('));
  const ticks = stat.slice(end + 1).trim().split(/\s+/)[19];
  assert.match(ticks, /^\d+$/);
  return BigInt(ticks);
}

function timeNamespace() {
  try { return readlinkSync('/proc/self/ns/time'); }
  catch (error) {
    if (error.code === 'ENOENT') return 'unavailable';
    throw error;
  }
}

export function verifyLiveBirth(identity) {
  const { pid, processStartedAt, linuxBirth } = identity;
  if (process.platform !== 'linux') {
    assert.equal(linuxBirth, undefined);
    return;
  }
  const frequency = Number(execFileSync('getconf', ['CLK_TCK'], { encoding: 'utf8', timeout: 5000 }));
  assert.ok(Number.isSafeInteger(frequency) && frequency > 0);
  const ticks = startTicks(pid);
  const elapsed = Number(ticks * 1000n / BigInt(frequency));
  const jvmBootSecond = (Date.parse(processStartedAt) - elapsed) / 1000;
  assert.ok(Number.isSafeInteger(jvmBootSecond) && jvmBootSecond > 0);
  const proof = { pid, startTicks: Number(ticks), ticksPerSecond: frequency, jvmBootSecond,
    bootId: readFileSync('/proc/sys/kernel/random/boot_id', 'ascii').trim(),
    pidNamespace: readlinkSync('/proc/self/ns/pid'), timeNamespace: timeNamespace() };
  assert.deepEqual(linuxBirth, proof);
  if (identity.deployment === 'LOCAL_PROCESS') {
    const coreElapsed = Number(startTicks(identity.corePid) * 1000n / BigInt(frequency));
    assert.equal(Date.parse(identity.coreStartedAt), jvmBootSecond * 1000 + coreElapsed);
    const reportedBoot = Date.parse(identity.reportedProcessStartedAt) - elapsed;
    assert.equal(reportedBoot % 1000, 0);
    assert.equal(Date.parse(identity.reportedCoreStartedAt), reportedBoot + coreElapsed);
  }
}

export function verifyOriginalBirth(original, receipt) {
  assert.ok(receipt, 'Missing original process receipt');
  assert.equal(receipt.pid ?? receipt.executorPid, original.pid);
  assert.equal(receipt.processStartedAt, original.processStartedAt);
  assert.deepEqual(receipt.linuxBirth, original.linuxBirth);
}
