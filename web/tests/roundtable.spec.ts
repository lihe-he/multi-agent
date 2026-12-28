import { createHash } from 'node:crypto';
import { expect, test, type Locator, type Page } from '@playwright/test';
import { openWorkspaceTask, workspaceFixture } from './fixtures/workspaces';

const version = 'a'.repeat(64);
const receipt = { kind: 'AGENT', status: 'PASSED', exitCode: 0, version, inputVersion: version };
const audit = { schemaVersion: 1, independentSupportStatus: 'UNVERIFIED' };
const baseline = { ...receipt, kind: 'BASELINE', id: 'check-01', command: 'node verify.mjs', output: '基线原始回执' };
const roles = [
  { role: 'architect', quote: '只改问候文件', test: '检查差异范围', reason: '采纳文件范围限制' },
  { role: 'developer', quote: '替换旧值', test: '核对完整内容', reason: '旧值也能通过基线，需逐字比对' },
  { role: 'tester', quote: '保留换行', test: '检查最后一个字符', reason: '将换行符计入预期内容' },
];
const proposals = roles.map(({ role, quote }) => ({
  ...receipt, id: `proposal-receipt-${role}`, role, stage: `proposal-${role}`, output: `建议${quote}。`,
  roundtable: { ...audit, phase: 'PROPOSAL', coverage: 'RECORDED' },
}));
const file = { label: 'S2', kind: 'FILE', path: `src/${'long-name-'.repeat(18)}greeting.txt`, proposals: ['P1', 'P2', 'P3'],
  sha256: createHash('sha256').update('hello\n').digest('hex') };
const sources = [{ label: 'S1', kind: 'BASELINE', evidenceId: baseline.id, proposals: [] }, file];

function target(item: { id: string; role: string; output: string }, label: string) {
  return { label, role: item.role, evidenceId: item.id, agentRunId: `run-${item.id}`, inputVersion: version,
    outputSha256: createHash('sha256').update(item.output).digest('hex'), truncated: false };
}

const proposalTargets = proposals.map((item, index) => ({ ...target(item, `P${index + 1}`), truncated: index === 0 }));
const assessments = roles.map(({ quote, test }, index) => ({
  proposal: `P${index + 1}`, quote, test, source: index === 2 ? 'UNKNOWN' : 'S2', evidenceId: proposals[index].id,
}));
const critiques = roles.map(({ role }) => ({
  ...receipt, id: `critique-receipt-${role}`, role, stage: `critique-${role}`, output: `${role} 核对了三份提案。`,
  roundtable: { ...audit, phase: 'CRITIQUE', coverage: 'COMPLETE', targets: proposalTargets, assessments, sources },
}));
const synthesis = {
  ...receipt, id: 'synthesis-01', role: 'lead', stage: 'synthesis', output: '保留差异并重新验证。',
  roundtable: {
    ...audit, phase: 'SYNTHESIS', coverage: 'COMPLETE', sources,
    targets: [...proposalTargets, ...critiques.map((item, index) => target(item, `C${index + 1}`))],
    decisions: roles.map(({ reason }, index) => ({ critique: `C${index + 1}`, reason, evidenceId: critiques[index].id })),
    recommendation: '仅替换正文', counterexample: '对旧内容的校验也能通过', unknowns: '需在新版本重跑命令',
    pending: ['需在新版本重跑命令', '核对交接原件'],
  },
};

function comparisonEvidence(readable = true) {
  const entries = proposals.flatMap((_, p) => critiques.map((_, c) => {
    const labels = { proposal: `P${p + 1}`, critique: `C${c + 1}` };
    if (p === 1 && c === 2) return { ...labels, state: 'MISSING' };
    const { quote, test, source } = assessments[p];
    const opinionSha256 = createHash('sha256').update(quote.length + ':' + quote + test).digest('hex');
    return { ...labels, state: p === 1 && c === 1 ? 'DRAFT' : 'FINAL', opinionSha256, ...(readable ? { source } : {}) };
  }));
  const originals = [...proposals, ...critiques].map(item => ({ ...item, agentRunId: `run-${item.id}` }));
  const amended = critiques.map((item, i) => ({ ...originals[i + 3], roundtable: { ...item.roundtable,
    assessments: i === 0 ? assessments : [assessments[0], assessments[2]],
    ...(i === 1 ? { unresolvedDraft: { assessments: [assessments[1]] } } : {}),
  } }));
  const summary = { ...synthesis, roundtable: { ...synthesis.roundtable, sourceAccess: readable, sources: readable ? sources : [],
    comparison: { entries, ...(readable ? { references: 4, citedSources: ['S2'] } : {}) },
  } };
  return { plans: originals.slice(0, 3), amended, summary };
}

async function openEvidence(page: Page, width: number, evidence: unknown[], invalidatedEvidence: string[] = [], roundtableHandoffVersion = 4) {
  await page.setViewportSize({ width, height: 1100 });
  const { task, errors } = await workspaceFixture(page);
  Object.assign(task, { mode: 'ROUNDTABLE', version, evidence, invalidatedEvidence, roundtableHandoffVersion });
  await openWorkspaceTask(page);
  await page.getByRole('button', { name: /验证与审查/ }).click();
  const cards = page.locator('.evidence-card');
  await expect(cards).toHaveCount(evidence.length);
  await expect(page.locator('.roundtable-evidence')).toHaveCount(0);
  return { cards, errors, task };
}

async function openReference(panel: Locator, label: string) {
  const summary = panel.locator('.roundtable-reference > summary').filter({ hasText: new RegExp(`^\\s*${label}\\b`) });
  await summary.click();
  return summary.locator('..');
}

for (const width of [1440, 430]) {
  test(`汇总逐条采纳或驳回质疑，按字段补答只处理指定位置 ${width}px`, async ({ page }) => {
    const { plans, amended, summary } = comparisonEvidence(false);
    const initial = { P1C1: 'REJECT', P1C2: 'ACCEPT', P2C1: 'ACCEPT', P3C1: 'ACCEPT', P3C2: 'VERIFY', P3C3: 'ACCEPT' };
    const positions: Record<string, string> = { ...initial, P1C3: 'VERIFY' };
    const verdicts = summary.roundtable.comparison.entries.filter(entry => entry.state === 'FINAL').map(entry => ({
      proposal: entry.proposal, critique: entry.critique, stance: positions[entry.proposal + entry.critique],
      evidenceId: critiques[Number(entry.critique.slice(1)) - 1].id, opinionSha256: entry.opinionSha256,
    }));
    const result = { ...summary, roundtable: { ...summary.roundtable, verdicts,
      initialOutput: JSON.stringify({ roundtable: 'SYNTHESIS', answer: { text: '取舍: "P1C1"', detail: [{ text: summary.output }] }, verdicts: initial }),
      correction: { requested: ['P1C3'], format: 'FIELDS' }, followupCalls: 1,
      finalOutput: JSON.stringify({ corrections: { P1C3: 'VERIFY' } }),
      pending: ['C3 对 P1 的质疑待核实', 'C2 对 P3 的质疑待核实'],
    } };
    const { cards, errors, task } = await openEvidence(page, width, [...plans, ...amended, result], [], 6);
    const card = cards.last();
    await card.locator('.evidence-toggle').click();
    await expect(card).toContainText('请求补充 · C3 对 P1 的取舍 · 按字段补答');
    const region = card.getByRole('region', { name: '按提案对照质疑' });
    await expect(region).toContainText('汇总者采纳 4 条，驳回 1 条，待核实 2 条');
    await region.getByText('P1 · 架构 · 末稿 3/3').click();
    const checks = region.locator('details[open] .roundtable-checks > div');
    await expect(checks.nth(0)).toContainText('驳回质疑');
    await expect(checks.nth(1)).toContainText('采纳质疑');
    await expect(checks.nth(2)).toContainText('质疑待核实');
    await expect(region).not.toContainText(/来源|S2/);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    const saved = structuredClone(result.roundtable);
    if (width === 1440) {
      task.evidence[6].roundtable.finalOutput = String.raw`{"corrections":{"P1C3":"ACCEPT","P1C\u0033":"VERIFY"}}`;
    } else {
      task.evidence[6].roundtable.initialOutput = saved.initialOutput.replace('"verdicts":', '"verdicts":{},"verdicts":');
    }
    await expect(card).toContainText('无法核对本轮提案与质疑', { timeout: 10000 });
    await expect(region).toHaveCount(0);
    task.evidence[6].roundtable = structuredClone(saved);
    await expect(region).toContainText('汇总者采纳 4 条', { timeout: 10000 });
    if (width === 1440) task.evidence[6].roundtable.pending = [];
    else {
      task.evidence[6].roundtable.correction.requested.push('P1C1');
      task.evidence[6].roundtable.finalOutput = JSON.stringify({ corrections: { P1C3: 'VERIFY', P1C1: 'REJECT' } });
    }
    await expect(card).toContainText('无法核对本轮提案与质疑', { timeout: 10000 });
    task.evidence[6].roundtable = saved;
    await expect(region).toContainText('待核实 2 条', { timeout: 10000 });
    if (width === 1440) task.evidence[6].roundtable.verdicts[2].stance = 'ACCEPT';
    else task.evidence[6].roundtable.verdicts[0].evidenceId = critiques[1].id;
    await expect(card).toContainText('无法核对本轮提案与质疑', { timeout: 10000 });
    await expect(region).toHaveCount(0);
    await expect(card.locator('.evidence-output')).toHaveText(summary.output);
    expect(errors).toEqual([]);
  });

  test(`末稿缺少取舍时仍显示来源与初稿异议，排除补答遗漏和失配的意见 ${width}px`, async ({ page }) => {
    const { plans, amended, summary } = comparisonEvidence();
    const read = { fileOperationId: 'op', modelRequestId: 'request', sha256: file.sha256,
      receiptDigest: createHash('sha256').update('receipt').digest('hex') };
    const inputs = plans.map(item => ({ ...item, roundtable: { ...item.roundtable, fileReads: { [file.path]: read } } }));
    const entries = summary.roundtable.comparison.entries.map(entry => entry.source === 'S2'
      ? { ...entry, basis: 'FILE_UNCONFIRMED' } : entry);
    const comparison = { ...summary.roundtable.comparison, entries,
      sourceSummary: { baselineReferences: 0, fileReferences: 4, confirmedFileReferences: 0, distinctFileContents: 1 } };
    const decision = { proposal: 'P1', critique: 'C1', stance: 'ACCEPT', evidenceId: critiques[0].id,
      opinionSha256: entries[0].opinionSha256 };
    const omitted = { ...decision, critique: 'C3', stance: 'REJECT', evidenceId: critiques[2].id };
    const pending = entries.filter(entry => entry.state === 'FINAL' && entry !== entries[0])
      .map(entry => `${entry.critique} 对 ${entry.proposal} 的质疑缺少汇总取舍`);
    for (const entry of entries.filter(entry => entry.state === 'FINAL' && entry.source === 'S2')) {
      pending.push(`${entry.critique} 对 ${entry.proposal} 的引用需回查原件`);
    }
    pending.push('请用独立验证核对同源质疑的结论');
    const result = { ...summary, roundtable: { ...summary.roundtable, coverage: 'INCOMPLETE', comparison, verdicts: [decision],
      initialOutput: JSON.stringify({ roundtable: 'SYNTHESIS', answer: '初稿', verdicts: { P1C1: 'ACCEPT', P1C3: 'REJECT' } }),
      finalOutput: JSON.stringify({ roundtable: 'SYNTHESIS', answer: summary.output, verdicts: { P1C1: 'ACCEPT' } }),
      followupCalls: 1, unresolvedDraft: { verdicts: [omitted] }, pending,
    } };
    const { cards, errors, task } = await openEvidence(page, width, [baseline, ...inputs, ...amended, result], [], 6);
    const card = cards.last();
    await card.locator('.evidence-toggle').click();
    const region = card.getByRole('region', { name: '按提案对照质疑' });
    await expect(region).toContainText('0/4 条有质疑者本轮的完整读取回执');
    await expect(region).toContainText('汇总者采纳 1 条，驳回 0 条，待核实 0 条，缺少取舍 6 条');
    await region.getByText('P2 · 开发 · 末稿 1/3').click();
    const checks = region.locator('details[open] .roundtable-checks > div');
    await expect(checks.first()).toContainText('缺少取舍');
    await expect(checks.nth(1)).toContainText('初稿待核实');
    await expect(checks.last()).toContainText('未收到有效质疑');
    await expect(checks.nth(1)).not.toContainText('缺少取舍');
    await expect(card.getByRole('region', { name: '补答遗漏的初稿意见' })).toContainText('C3 对 P1 · 驳回质疑');
    const saved = structuredClone(result.roundtable);
    if (width === 1440) task.evidence[7].roundtable.unresolvedDraft.verdicts[0].stance = 'VERIFY';
    else task.evidence[7].roundtable.unresolvedDraft.verdicts = [];
    await expect(card).toContainText('无法核对本轮提案与质疑', { timeout: 10000 });
    await expect(card.getByRole('region', { name: '补答遗漏的初稿意见' })).toHaveCount(0);
    task.evidence[7].roundtable = saved;
    await expect(region).toContainText('缺少取舍 6 条', { timeout: 10000 });
    if (width === 1440) task.evidence[7].roundtable.verdicts.push(decision);
    else task.evidence[7].roundtable.verdicts[0].opinionSha256 = 'a'.repeat(64);
    await expect(card).toContainText('无法核对本轮提案与质疑', { timeout: 10000 });
    await expect(region).toHaveCount(0);
    expect(errors).toEqual([]);
  });

  test(`按质疑者核对同版读取回执，重读原件或改动统计后保留原文 ${width}px`, async ({ page }) => {
    const { plans, amended, summary } = comparisonEvidence();
    const visible = [{ ...sources[0], proposals: ['P1', 'P2', 'P3'] }, file];
    const read = (id: string) => ({ fileOperationId: id, modelRequestId: 'request-' + id, sha256: file.sha256,
      receiptDigest: createHash('sha256').update(id).digest('hex') });
    const inputs = plans.map(item => ({ ...item, roundtable: { ...item.roundtable, fileReads: { [file.path]: read(item.id) } } }));
    const reviews = amended.map((item, index) => ({ ...item, roundtable: { ...item.roundtable, sources: visible,
      fileReads: { [index === 0 ? file.path : 'other.txt']: read(item.id) },
      assessments: item.roundtable.assessments.map(opinion => index === 2 && opinion.proposal === 'P1'
        ? { ...opinion, source: 'S1' } : opinion),
    } }));
    const entries = summary.roundtable.comparison.entries.map(entry => {
      if (entry.source !== 'S2') return entry;
      if (entry.critique === 'C3') return { ...entry, source: 'S1', basis: 'BASELINE' };
      if (entry.critique === 'C1') return { ...entry, basis: 'FILE_READ', readReceiptDigest: read(reviews[0].id).receiptDigest };
      return { ...entry, basis: 'FILE_UNCONFIRMED' };
    });
    const comparison = { entries, references: 4, citedSources: ['S2', 'S1'],
      sourceSummary: { baselineReferences: 1, fileReferences: 3, confirmedFileReferences: 2, distinctFileContents: 1 } };
    const result = { ...summary, roundtable: { ...summary.roundtable, comparison, sources: visible,
      pending: ['C2 对 P1 的引用需回查原件', summary.roundtable.unknowns] } };
    const { cards, errors, task } = await openEvidence(page, width, [baseline, ...inputs, ...reviews, result], [], 5);
    const card = cards.last();
    await card.locator('.evidence-toggle').click();
    const region = card.getByRole('region', { name: '按提案对照质疑' });
    await expect(region).toContainText('修改前的命令结果被引用 1 次。文件引用覆盖 1 种内容');
    await expect(region).toContainText('2/3 条有质疑者本轮的完整读取回执');
    await expect(card.getByText('待处理 · C2 对 P1 的引用需回查原件')).toHaveCount(1);
    await region.getByText('P1 · 架构 · 末稿 3/3').click();
    const checks = region.locator('details[open] .roundtable-checks > div');
    await expect(checks.nth(0)).toContainText('来源 S2 · 已完整读取同版文件');
    await expect(checks.nth(1)).toContainText('来源 S2 · 缺少同版读取回执');
    await expect(checks.nth(2)).toContainText('来源 S1 · 修改前的命令结果');
    await expect(checks.locator('.roundtable-reference')).toHaveCount(1);
    const receipt = checks.first().locator('.roundtable-reference');
    await receipt.getByText('C1 的读取回执 · ' + file.path).click();
    await expect(receipt.locator('code')).toHaveText([reviews[0].id, 'request-' + reviews[0].id, read(reviews[0].id).receiptDigest]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    if (width === 1440) task.evidence[4].roundtable.fileReads[file.path] = read('replacement');
    else task.evidence[7].roundtable.comparison.sourceSummary.confirmedFileReferences = 3;
    await expect(card).toContainText('无法核对本轮提案与质疑', { timeout: 10000 });
    await expect(region).toHaveCount(0);
    await expect(card.locator('.evidence-output')).toHaveText(summary.output);
    expect(errors).toEqual([]);
  });

  test(`损坏的同路径回执不能当作未读取，原答复仍可查看 ${width}px`, async ({ page }) => {
    const { plans, amended, summary } = comparisonEvidence();
    const read = { fileOperationId: 'op', modelRequestId: 'request', sha256: file.sha256,
      receiptDigest: createHash('sha256').update('receipt').digest('hex') };
    const inputs = plans.map(item => ({ ...item, roundtable: { ...item.roundtable, fileReads: { [file.path]: read } } }));
    const entries = summary.roundtable.comparison.entries.map(entry => entry.source === 'S2'
      ? { ...entry, basis: 'FILE_UNCONFIRMED' } : entry);
    const comparison = { ...summary.roundtable.comparison, entries,
      sourceSummary: { baselineReferences: 0, fileReferences: 4, confirmedFileReferences: 0, distinctFileContents: 1 } };
    const result = { ...summary, roundtable: { ...summary.roundtable, comparison } };
    const { cards, errors, task } = await openEvidence(page, width, [baseline, ...inputs, ...amended, result], [], 5);
    const card = cards.last();
    await card.locator('.evidence-toggle').click();
    await expect(card.getByRole('region', { name: '按提案对照质疑' })).toContainText('0/4 条有质疑者本轮的完整读取回执');
    task.evidence[4].roundtable.fileReads = { [file.path]: width === 1440 ? { ...read, receiptDigest: '' } : { ...read, sha256: 'b'.repeat(64) } };
    await expect(card).toContainText('无法核对本轮提案与质疑', { timeout: 10000 });
    await expect(card.locator('.roundtable-comparison')).toHaveCount(0);
    await expect(card.locator('.evidence-output')).toHaveText(summary.output);
    expect(errors).toEqual([]);
  });

  test(`圆桌按提案对照质疑，归并末稿来源并保留待核实的初稿和缺项 ${width}px`, async ({ page }) => {
    const { plans, amended, summary } = comparisonEvidence();
    const { cards, errors } = await openEvidence(page, width, [baseline, ...plans, ...amended, summary]);
    const card = cards.last();
    await card.locator('.evidence-toggle').click();
    const comparison = card.getByRole('region', { name: '按提案对照质疑' });
    await expect(comparison).toContainText('4 条引用指向 1 份原件（S2）');
    await expect(comparison.locator('details')).toHaveCount(3);
    await comparison.getByText('P2 · 开发 · 末稿 1/3').click();
    const checks = comparison.locator('details[open] .roundtable-checks > div');
    await expect(checks).toHaveCount(3);
    await expect(checks.first()).toContainText('C1 · 架构 · 来源 S2');
    await expect(checks.nth(1)).toContainText('C2 · 开发 · 初稿待核实');
    await expect(checks.nth(1)).toContainText(assessments[1].quote);
    await expect(checks.nth(1)).toContainText(assessments[1].test);
    await expect(checks.last()).toContainText('未收到有效质疑');
    await expect(checks.last()).not.toContainText(assessments[1].quote);
    await comparison.getByText('P3 · 测试 · 末稿 3/3').click();
    await expect(comparison.getByText(/来源未知/)).toHaveCount(3);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(errors).toEqual([]);
  });

  test(`圆桌汇总无来源权限时逐条对照仍可核对且隐藏来源 ${width}px`, async ({ page }) => {
    const { plans, amended, summary } = comparisonEvidence(false);
    const { cards, errors } = await openEvidence(page, width, [...plans, ...amended, summary], [], width === 1440 ? 4 : 5);
    await cards.last().locator('.evidence-toggle').click();
    const comparison = cards.last().getByRole('region', { name: '按提案对照质疑' });
    await comparison.getByText('P1 · 架构 · 末稿 3/3').click();
    await expect(comparison).toContainText(assessments[0].test);
    await expect(comparison).not.toContainText(/来源|S2|引用指向/);
    expect(errors).toEqual([]);
  });

  test(`圆桌意见摘要或引用次数不匹配时关闭对照并保留汇总原文 ${width}px`, async ({ page }) => {
    const { plans, amended, summary } = comparisonEvidence();
    const altered = { ...amended[0], roundtable: { ...amended[0].roundtable,
      assessments: [{ ...assessments[0], test: '替换后的质疑' }, ...assessments.slice(1)] } };
    const wrong = { ...summary, id: 'wrong-count', roundtable: { ...summary.roundtable,
      comparison: { ...summary.roundtable.comparison, references: 7 } } };
    const { cards, errors } = await openEvidence(page, width, [...plans, altered, ...amended.slice(1), summary, wrong]);
    for (const card of [cards.nth(6), cards.nth(7)]) {
      await card.locator('.evidence-toggle').click();
      await expect(card).toContainText('无法核对本轮提案与质疑');
      await expect(card.locator('.roundtable-comparison')).toHaveCount(0);
      await expect(card.locator('.evidence-output')).toHaveText(summary.output);
    }
    expect(errors).toEqual([]);
  });

  test(`圆桌刷新保持对照展开，质疑失效或错版后停止展示 ${width}px`, async ({ page }) => {
    const { plans, amended, summary } = comparisonEvidence();
    const { cards, errors, task } = await openEvidence(page, width, [...plans, ...amended, summary]);
    const card = cards.last();
    await card.locator('.evidence-toggle').click();
    const comparison = card.getByRole('region', { name: '按提案对照质疑' });
    await comparison.getByText('P1 · 架构 · 末稿 3/3').click();
    await page.waitForResponse(response => new URL(response.url()).pathname === '/api/tasks/workspace-task');
    await expect(comparison.locator('details[open]')).toContainText(assessments[0].test);
    if (width === 1440) task.invalidatedEvidence = [amended[1].id];
    else task.evidence[3].inputVersion = 'b'.repeat(64);
    await expect(card).toContainText('无法核对本轮提案与质疑', { timeout: 10000 });
    await expect(comparison).toHaveCount(0);
    await expect(card.locator('.evidence-output')).toHaveText(summary.output);
    expect(errors).toEqual([]);
  });

  test(`圆桌基线与文件分别计数，来源标签复用时核对原件 ${width}px`, async ({ page }) => {
    const { plans, amended, summary } = comparisonEvidence();
    const visibleSources = [{ ...sources[0], proposals: ['P1'] }, file];
    const mixed = amended.map(item => ({ ...item, roundtable: { ...item.roundtable, sources: visibleSources,
      assessments: item.roundtable.assessments.map(opinion => opinion.proposal === 'P1' ? { ...opinion, source: 'S1' } : opinion),
    } }));
    const comparison = { ...summary.roundtable.comparison, citedSources: ['S1', 'S2'],
      entries: summary.roundtable.comparison.entries.map(entry => entry.proposal === 'P1' ? { ...entry, source: 'S1' } : entry) };
    const combined = { ...summary, roundtable: { ...summary.roundtable, sources: visibleSources, comparison } };
    const { cards, errors, task } = await openEvidence(page, width, [baseline, ...plans, ...mixed, combined]);
    const card = cards.last();
    await card.locator('.evidence-toggle').click();
    await expect(card.getByRole('region', { name: '按提案对照质疑' })).toContainText('4 条引用指向 2 份原件（S1、S2）');
    if (width === 1440) task.invalidatedEvidence = [baseline.id];
    else task.evidence[4].roundtable.sources = [visibleSources[0], { ...file, sha256: 'e'.repeat(64) }];
    await expect(card).toContainText('无法核对本轮提案与质疑', { timeout: 10000 });
    await expect(card.locator('.roundtable-comparison')).toHaveCount(0);
    expect(errors).toEqual([]);
  });

  test(`同一请求合并重复答复，保留与正文不同的原文 ${width}px`, async ({ page }) => {
    const raw = JSON.stringify({ answer: critiques[0].output, roundtable: 'CRITIQUE', assessments });
    const single = { followupCalls: 0, initialRequestId: 'one-request', finalRequestId: 'one-request' };
    const proposal = { ...proposals[0], roundtable: { ...proposals[0].roundtable, ...single,
      initialOutput: proposals[0].output, finalOutput: proposals[0].output } };
    const critique = { ...critiques[0], roundtable: { ...critiques[0].roundtable, ...single,
      initialOutput: raw, finalOutput: raw } };
    const { cards, errors } = await openEvidence(page, width, [proposal, critique]);
    await cards.first().locator('.evidence-toggle').click();
    await expect(cards.first().locator('.roundtable-initial, .roundtable-final')).toHaveCount(0);
    await expect(cards.first().locator('.evidence-output')).toHaveText(proposal.output);
    await cards.last().locator('.evidence-toggle').click();
    const panel = cards.last().locator('.roundtable-evidence');
    await expect(panel.locator('.roundtable-initial')).toHaveCount(0);
    await expect(panel.getByText('one-request', { exact: true })).toHaveCount(1);
    const original = panel.locator('.roundtable-final');
    await expect(original).toHaveJSProperty('open', false);
    await original.locator('summary').click();
    await expect(original.locator('pre')).toHaveText(raw);
    await expect(cards.last().locator('.evidence-output')).toHaveText(critique.output);
    expect(errors).toEqual([]);
  });

  test(`圆桌提案、质疑与取舍可追溯到同版基线和共用文件 ${width}px`, async ({ page }) => {
    const { cards, errors } = await openEvidence(page, width, [baseline, ...proposals, ...critiques, synthesis]);
    const proposal = cards.filter({ has: page.getByRole('heading', { name: '独立提案 · 架构' }) });
    const critique = cards.filter({ has: page.getByRole('heading', { name: '交叉质疑 · 架构' }) });
    const decision = cards.filter({ has: page.getByRole('heading', { name: /汇总取舍与分歧/ }) });
    await proposal.locator('.evidence-toggle').click();
    await expect(proposal.locator('.roundtable-evidence')).toContainText('提案已记录');
    await expect(proposal.locator('.evidence-output')).toHaveText(proposals[0].output);
    await critique.locator('.evidence-toggle').click();
    const panel = critique.locator('.roundtable-evidence');
    await expect(panel).toContainText('结构覆盖完整');
    await expect(panel).toContainText('独立支持尚未核实');
    await expect(panel).toContainText('引用与来源由模型自述');
    for (const assessment of assessments) {
      const entry = panel.locator('.roundtable-entry').filter({ hasText: assessment.proposal });
      await expect(entry).toContainText(assessment.source === 'UNKNOWN' ? '来源未知' : '来源 S2');
      await expect(entry).toContainText(assessment.quote);
      await expect(entry).toContainText(assessment.test);
    }
    const reference = await openReference(panel, 'P1');
    await expect(reference).toContainText('交接内容已截断');
    const first = proposalTargets[0];
    for (const text of [first.evidenceId, first.agentRunId, first.inputVersion, first.outputSha256, proposals[0].output]) {
      await expect(reference).toContainText(text);
    }
    const check = await openReference(panel, 'S1');
    await expect(check).toContainText(baseline.id);
    await expect(check).toContainText(baseline.output);
    const shared = await openReference(panel, 'S2');
    await expect(shared).toContainText('P1、P2、P3 共用同一原件');
    await expect(check).not.toContainText('共用同一原件');
    for (const text of [file.path, file.sha256, ...file.proposals]) await expect(shared).toContainText(text);
    await decision.locator('.evidence-toggle').click();
    const result = decision.locator('.roundtable-evidence');
    const { recommendation, counterexample, unknowns, decisions } = synthesis.roundtable;
    await expect(result.getByText(unknowns)).toHaveCount(1);
    await expect(result).toContainText('核对交接原件');
    for (const text of ['结构覆盖完整', '独立支持尚未核实', recommendation, counterexample, unknowns]) {
      await expect(result).toContainText(text, { useInnerText: true });
    }
    for (const { critique, reason } of decisions) {
      await expect(result.locator('.roundtable-entry').filter({ hasText: critique })).toContainText(reason);
    }
    const dissent = await openReference(result, 'C2');
    await expect(dissent).toContainText(critiques[1].id);
    await expect(dissent).toContainText(critiques[1].output);
    await expect(decision.locator('.evidence-output')).toHaveText(synthesis.output);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(errors).toEqual([]);
  });

  test(`圆桌历史记录缺少目标清单时仍能按质疑和取舍的证据编号查阅原件 ${width}px`, async ({ page }) => {
    const critique = { ...critiques[1], roundtable: { ...audit, phase: 'CRITIQUE', coverage: 'INCOMPLETE', assessments: [assessments[2]] } };
    const decision = { ...synthesis, roundtable: { ...audit, phase: 'SYNTHESIS', coverage: 'INCOMPLETE', decisions: [synthesis.roundtable.decisions[1]] } };
    const { cards, errors } = await openEvidence(page, width, [proposals[2], critique, decision]);
    await cards.nth(1).locator('.evidence-toggle').click();
    const proposal = await openReference(cards.nth(1), 'P3');
    await expect(proposal).toContainText(proposals[2].id);
    await expect(proposal).toContainText(proposals[2].output);
    await cards.last().locator('.evidence-toggle').click();
    const dissent = await openReference(cards.last(), 'C2');
    await expect(dissent).toContainText(critique.id);
    await expect(dissent).toContainText(critique.output);
    expect(errors).toEqual([]);
  });

  test(`圆桌补证保留初稿和缺项，失效与缺失原件按证据编号区分 ${width}px`, async ({ page }) => {
    const historical = { ...receipt, id: 'old-developer', role: 'developer', stage: 'proposal-developer', output: '同一阶段的历史提案' };
    const roundtable = { ...critiques[0].roundtable, coverage: 'INCOMPLETE', assessments: assessments.slice(0, 1),
      gaps: ['缺少 P2 引用'], pending: ['待核对 P3 的反例'], feedback: '补充核对依据 <img src=x>',
      initialOutput: '首次答复 <script>literal</script>', initialGaps: ['初稿缺少 P1 引用'], initialRequestId: 'request-first',
      finalOutput: '复答原文 <img src=x>', finalRequestId: 'request-final', followupCalls: 1,
      unresolvedDraft: { assessments: [assessments[1]] } };
    const revised = { ...critiques[0], roundtable, output: '补证后仍缺两项 <script>literal</script>' };
    const { cards, errors } = await openEvidence(page, width, [historical, proposals[0], revised], [proposals[0].id, revised.id]);
    await cards.first().locator('.evidence-toggle').click();
    await expect(cards.first().locator('.roundtable-evidence')).toHaveCount(0);
    await expect(cards.first().locator('.evidence-output')).toHaveText(historical.output);
    const card = cards.last(), panel = card.locator('.roundtable-evidence');
    await expect(card.locator('.evidence-invalidated')).toBeVisible();
    await card.locator('.evidence-toggle').click();
    await expect(card.locator('.evidence-output')).toHaveText(revised.output);
    for (const text of ['结构有缺项', '补证调用 · 1 次', ...roundtable.gaps, ...roundtable.pending, roundtable.feedback]) {
      await expect(panel).toContainText(text, { useInnerText: true });
    }
    const initial = panel.locator('.roundtable-initial');
    await expect(initial).toHaveJSProperty('open', false);
    await initial.locator('summary').click();
    await expect(initial).toContainText(roundtable.initialOutput, { useInnerText: true });
    await expect(initial).toContainText(roundtable.initialGaps[0]);
    const final = panel.locator('.roundtable-final');
    await expect(final).toHaveJSProperty('open', false);
    await final.locator('summary').click();
    await expect(final.locator('pre')).toHaveText(roundtable.finalOutput);
    const draft = panel.getByRole('region', { name: '补答遗漏的初稿意见' });
    await expect(draft).toContainText(assessments[1].quote);
    await expect(draft).toContainText(assessments[1].test);
    await expect(draft).not.toContainText(assessments[0].test);
    await expect(panel).toContainText(roundtable.initialRequestId);
    await expect(panel).toContainText(roundtable.finalRequestId);
    const invalid = await openReference(panel, 'P1');
    await expect(invalid).toContainText('证据已失效');
    await expect(invalid).toContainText(proposals[0].output);
    const missing = await openReference(panel, 'P2');
    await expect(missing).toContainText('未找到原始证据');
    await expect(missing).toContainText(proposals[1].id);
    await expect(missing).not.toContainText(historical.output);
    await expect(card.locator('script,img')).toHaveCount(0);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(errors).toEqual([]);
  });

  test(`圆桌按字段补答展示请求、保留的正文和两次原文 ${width}px`, async ({ page }) => {
    const initialOutput = JSON.stringify({ roundtable: 'CRITIQUE', answer: '共用同一原件', assessments: [assessments[0], assessments[2]] });
    const finalOutput = JSON.stringify({ corrections: { P2: { quote: roles[1].quote, test: roles[1].test, source: 'S2' } } });
    const record = { ...critiques[0].roundtable, initialRequestId: 'draft', finalRequestId: 'reply', initialOutput, finalOutput,
      initialGaps: ['请补充 P2 的回应'], followupCalls: 1, correction: { requested: ['P2'], format: 'FIELDS' },
      paragraphCheck: { limit: 20, initialLongest: 6, finalLongest: 6 } };
    const item = { ...critiques[0], output: '共用同一原件', roundtable: record };
    const { cards, errors } = await openEvidence(page, width, [...proposals, item]);
    const card = cards.last();
    await card.locator('.evidence-toggle').click();
    const panel = card.locator('.roundtable-evidence');
    await expect(panel).toContainText('请求补充 · P2 · 按字段补答，其他内容沿用初稿');
    await expect(panel).toContainText('正文最长 6 字');
    await expect(panel).not.toContainText('补答最长');
    await expect(panel.locator('.roundtable-entry')).toHaveCount(3);
    await expect(card.locator('.evidence-output')).toHaveText(item.output);
    await panel.getByText('首次答复', { exact: true }).click();
    await panel.getByText('补充字段原文', { exact: true }).click();
    await expect(panel.locator('.roundtable-initial pre')).toHaveText(initialOutput);
    await expect(panel.locator('.roundtable-final pre')).toHaveText(finalOutput);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(errors).toEqual([]);
  });

  test(`圆桌按文本位置精简后显示合并正文与首末段长 ${width}px`, async ({ page }) => {
    const draft = { file: 'a.js', ok: false, values: [12, '保留原始文件结尾的换行符'] };
    const output = JSON.stringify({ ...draft, values: [12, '保留换行'] });
    const initialOutput = JSON.stringify(draft);
    const finalOutput = JSON.stringify({ corrections: { T2: '保留换行' } });
    const record = { ...proposals[0].roundtable, initialRequestId: 'draft', finalRequestId: 'reply', initialOutput, finalOutput,
      followupCalls: 1, correction: { requested: ['T2'], format: 'FIELDS', textLimits: { T2: 6 } },
      paragraphCheck: { limit: 6, initialLongest: 12, finalLongest: 4 } };
    const { cards, errors } = await openEvidence(page, width, [{ ...proposals[0], output, roundtable: record }]);
    const card = cards.first();
    await card.locator('.evidence-toggle').click();
    const panel = card.locator('.roundtable-evidence');
    await expect(panel).toContainText('正文第 2 个文本值（T2），生成上限 6 字');
    await expect(panel).toContainText('初稿最长 12 字 · 补答最长 4 字');
    await expect(card.locator('.evidence-output')).toHaveText(output);
    await panel.getByText('补充字段原文', { exact: true }).click();
    await expect(panel.locator('.roundtable-final pre')).toHaveText(finalOutput);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(errors).toEqual([]);
  });

  test(`圆桌拒绝覆盖原始数据时区分当前正文和被拒绝的补答 ${width}px`, async ({ page }) => {
    const output = JSON.stringify({ actual: 16, passed: false, note: '需要再次核对' });
    const finalOutput = JSON.stringify({ actual: 14, passed: true, note: '通过' });
    const record = { ...proposals[0].roundtable, coverage: 'INCOMPLETE', retainedInitialAnswer: true,
      initialRequestId: 'draft', initialOutput: output, finalRequestId: 'reply', finalOutput,
      correction: { requested: ['T1'], format: 'INVALID' }, paragraphCheck: { limit: 4, initialLongest: 6 } };
    const { cards, errors } = await openEvidence(page, width, [{ ...proposals[0], output, roundtable: record }]);
    const card = cards.first();
    await card.locator('.evidence-toggle').click();
    await expect(card).toContainText('补答未采用，当前展示初稿正文');
    await expect(card).not.toContainText('补答最长');
    await expect(card.locator('.evidence-output')).toHaveText(output);
    await card.getByText('最终答复原文', { exact: true }).click();
    await expect(card.locator('.roundtable-final pre')).toHaveText(finalOutput);
    expect(errors).toEqual([]);
  });

  test(`圆桌补答区分格式错误、中断与整份重答 ${width}px`, async ({ page }) => {
    const records = ['INVALID', undefined, 'FULL'].map((format, index) => ({
      ...synthesis, id: 'synthesis-' + index,
      roundtable: { ...synthesis.roundtable, coverage: 'INCOMPLETE', correction: { requested: ['answer', 'C3', 'unknowns'], format },
        initialRequestId: 'draft', initialOutput: '初稿', finalRequestId: format && 'reply', finalOutput: format && '补答原文' },
    }));
    const { cards, errors } = await openEvidence(page, width, records);
    const messages = ['补答格式有误，请对照两次原文', '尚未收到完整补答', '模型重新提交了完整答复'];
    for (const [index, message] of messages.entries()) {
      await cards.nth(index).locator('.evidence-toggle').click();
      await expect(cards.nth(index)).toContainText('请求补充 · 正文、C3、未知项 · ' + message);
    }
    expect(errors).toEqual([]);
  });

  test(`圆桌计划提示正文限字，证据保留初稿及补答长度 ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1100 });
    const { task, errors } = await workspaceFixture(page);
    const record = {
      ...proposals[0].roundtable, paragraphCheck: { limit: 8, initialLongest: 9, finalLongest: 7 },
      initialOutput: '请只改动问候文件。', initialRequestId: 'draft', finalOutput: '只改问候文件。', finalRequestId: 'final',
      initialGaps: ['正文最长一段有 9 字'], followupCalls: 1,
    };
    Object.assign(task, { state: 'DRAFT', mode: 'ROUNDTABLE', roundtableParagraphLimit: 8,
      evidence: [{ ...proposals[0], output: record.finalOutput, roundtable: record }] });
    await openWorkspaceTask(page);
    await expect(page.getByText(/圆桌正文每段最多 8 字/)).toBeVisible();
    await page.getByRole('button', { name: /验证与审查/ }).click();
    await page.locator('.evidence-toggle').click();
    const panel = page.getByRole('region', { name: '圆桌证据' });
    await expect(panel).toContainText('正文每段上限 8 字 · 初稿最长 9 字 · 补答最长 7 字');
    await panel.getByText('首次答复', { exact: true }).click();
    await expect(panel.getByText(record.initialOutput, { exact: true })).toBeVisible();
    await expect(panel).toContainText(record.initialGaps[0]);
    await expect(page.locator('.evidence-output')).toHaveText(record.finalOutput);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    expect(errors).toEqual([]);
  });

  test(`中断的圆桌补证只显示实际收到的初稿长度 ${width}px`, async ({ page }) => {
    const item = { ...proposals[1], output: '执行中断', roundtable: { ...proposals[1].roundtable, coverage: 'INCOMPLETE',
      paragraphCheck: { limit: 6, initialLongest: 7 }, initialRequestId: 'draft', initialOutput: proposals[1].output,
      feedback: '请精简答复', gaps: ['补证尚未取得完整答复'] } };
    const { cards, errors } = await openEvidence(page, width, [item]);
    await cards.last().locator('.evidence-toggle').click();
    const panel = cards.last().locator('.roundtable-evidence');
    await expect(panel).toContainText('初稿最长 7 字');
    await expect(panel).not.toContainText('补答最长');
    await expect(panel).not.toContainText('最终请求');
    expect(errors).toEqual([]);
  });

  test(`补证完成后保留相同原文的两次请求与初稿异议 ${width}px`, async ({ page }) => {
    const unresolvedDraft = { decisions: [synthesis.roundtable.decisions[1]], recommendation: '初稿建议',
      counterexample: '初稿反例 <img src=x>', unknowns: '初稿待核实项' };
    const record = { ...audit, phase: 'SYNTHESIS', coverage: 'INCOMPLETE', gaps: ['补答缺少 C2'],
      followupCalls: 2, initialRequestId: 'first', finalRequestId: 'last', initialOutput: '[已脱敏]', finalOutput: '[已脱敏]', unresolvedDraft };
    const { cards, errors } = await openEvidence(page, width, [critiques[1], { ...synthesis, roundtable: record }]);
    await cards.last().locator('.evidence-toggle').click();
    const panel = cards.last().locator('.roundtable-evidence');
    await expect(panel).toContainText('结构有缺项');
    await expect(panel.locator('.roundtable-initial pre')).toHaveText(record.initialOutput);
    await expect(panel.locator('.roundtable-final pre')).toHaveText(record.finalOutput);
    const draft = panel.getByRole('region', { name: '补答遗漏的初稿意见' });
    for (const field of [unresolvedDraft.decisions[0].reason, unresolvedDraft.recommendation, unresolvedDraft.counterexample, unresolvedDraft.unknowns]) {
      await expect(draft).toContainText(field, { useInnerText: true });
    }
    await expect(draft.locator('img')).toHaveCount(0);
    await expect(await openReference(panel, 'C2')).toContainText(critiques[1].output);
    expect(errors).toEqual([]);
  });
}
