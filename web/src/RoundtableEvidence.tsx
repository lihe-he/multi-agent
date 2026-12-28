import { useEffect, useMemo, useState } from 'react';
import { proposalComparison } from './roundtable-comparison';
import { sha256 } from './text-digest';
import type { Evidence, RoundtableOpinions, RoundtableRecord, RoundtableTarget, Task } from './types';

const roles = new Map([['architect', '架构'], ['developer', '开发'], ['tester', '测试'], ['lead', '负责人']]);
const stances = { ACCEPT: '采纳质疑', REJECT: '驳回质疑', VERIFY: '质疑待核实' };

export function roundtableTitle(record: RoundtableRecord, role?: string) {
  const phase = { PROPOSAL: '独立提案', CRITIQUE: '交叉质疑', SYNTHESIS: '汇总取舍与分歧' }[record.phase];
  return role ? `${phase} · ${roles.get(role) || role}` : phase;
}

function OriginalEvidence({ task, label, evidenceId, target }: {
  task: Task; label: string; evidenceId?: string; target?: RoundtableTarget;
}) {
  const original = evidenceId && task.evidence?.find(item => item.id === evidenceId);
  const invalidated = evidenceId && task.invalidatedEvidence?.includes(evidenceId);
  return <details className="roundtable-reference">
    <summary>{label}
      {target?.truncated && ' · 交接内容已截断'}
      {invalidated && <span className="roundtable-warning"> · 证据已失效</span>}
      {!original && <span className="roundtable-warning"> · 未找到原始证据</span>}
    </summary>
    {evidenceId && <p>证据 <code>{evidenceId}</code></p>}
    {target && <>
      <p>运行 <code>{target.agentRunId}</code></p>
      <p>输入版本 <code>{target.inputVersion}</code></p>
      <p>输出 SHA-256 <code>{target.outputSha256}</code></p>
    </>}
    {original && <pre>{original.output || '该记录未提供文本输出。'}</pre>}
  </details>;
}

function RoundtableReferences({ task, record }: { task: Task; record: RoundtableRecord }) {
  const references = new Map<string, { label: string; target?: RoundtableTarget }>();
  for (const target of Array.isArray(record.targets) ? record.targets : []) {
    if (!target?.evidenceId) continue;
    references.set(target.evidenceId, { label: target.label, target });
  }
  // 部分记录只保留了逐条质疑或取舍中的原证据编号。
  for (const opinions of [record, record.unresolvedDraft]) {
    for (const assessment of opinions?.assessments || []) {
      if (!references.has(assessment.evidenceId)) references.set(assessment.evidenceId, { label: assessment.proposal });
    }
    for (const decision of opinions?.decisions || []) {
      if (!references.has(decision.evidenceId)) references.set(decision.evidenceId, { label: decision.critique });
    }
  }
  const sources = Array.isArray(record.sources) ? record.sources.filter(source => source?.label) : [];
  if (!references.size && !sources.length) return null;
  return <div className="roundtable-references">
    <strong>可用原件</strong>
    {Array.from(references, ([evidenceId, { label, target }]) => {
      const role = target?.role;
      const title = `${label} · ${label.startsWith('P') ? '提案' : '质疑'}`;
      return <OriginalEvidence key={evidenceId} task={task} evidenceId={evidenceId} target={target}
        label={role ? `${title} · ${roles.get(role) || role}` : title} />;
    })}
    {sources.map(source => {
      const readers = new Set(Array.isArray(source.proposals) ? source.proposals.filter(label => /^P[123]$/.test(label)) : []);
      const proposals = readers.size ? ` · ${[...readers].join('、')}${readers.size > 1 ? ' 共用同一原件' : ''}` : '';
      if (source.kind === 'BASELINE') return <OriginalEvidence key={source.label} task={task}
        label={`${source.label} · 基线检查${proposals}`} evidenceId={source.evidenceId} />;
      return <details className="roundtable-reference" key={source.label}>
        <summary>{source.label} · {source.path || '文件'}{proposals}</summary>
        <p>文件 SHA-256 <code>{source.sha256 || '未记录'}</code></p>
      </details>;
    })}
  </div>;
}

const fieldNames = new Map([
  ['answer', '正文'], ['recommendation', '建议'], ['counterexample', '反例'], ['unknowns', '未知项'],
]);

function isTextField(key: string) {
  return typeof key === 'string' && /^T[1-9]\d{0,5}$/.test(key);
}

function correctionLabel(key: string) {
  if (isTextField(key)) return `正文第 ${key.slice(1)} 个文本值（${key}）`;
  if (typeof key === 'string' && /^P[123]C[123]$/.test(key)) return `${key.slice(2)} 对 ${key.slice(0, 2)} 的取舍`;
  if (typeof key === 'string' && /^[PC][123]$/.test(key)) return key;
  return fieldNames.get(key);
}

function CorrectionSummary({ record }: { record: RoundtableRecord }) {
  const correction = record.correction;
  if (!correction || !Array.isArray(correction.requested)) return null;
  const labels = correction.requested.map(key => {
    const label = correctionLabel(key);
    const limit = correction.textLimits?.[key];
    if (isTextField(key) && typeof limit === 'number' && Number.isSafeInteger(limit) && limit > 0 && limit === record.paragraphCheck?.limit) {
      return `${label}，生成上限 ${limit} 字`;
    }
    return label;
  }).filter(Boolean);
  if (!labels.length) return null;
  const { format } = correction;
  return <p>
    <strong>请求补充</strong> · {labels.join('、')}
    {format === 'FIELDS' && <> · 按字段补答，其他内容沿用初稿</>}
    {format === 'FULL' && <> · 模型重新提交了完整答复</>}
    {format === 'INVALID' && !record.retainedInitialAnswer && <span className="roundtable-warning"> · 补答格式有误，请对照两次原文</span>}
    {!format && <> · 尚未收到完整补答</>}
  </p>;
}

function ParagraphCheck({ record }: { record: RoundtableRecord }) {
  const check = record.paragraphCheck;
  if (!check || !Number.isSafeInteger(check.limit) || check.limit < 1) return null;
  const measured = (value?: number): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
  const revised = record.initialRequestId && record.initialRequestId !== record.finalRequestId;
  const retained = record.correction?.format === 'FIELDS' && Array.isArray(record.correction.requested)
    && !record.correction.requested.some(key => key === 'answer' || isTextField(key));
  return <p>
    <strong>正文每段上限 {check.limit} 字</strong>
    {revised && !retained && measured(check.initialLongest) && <> · 初稿最长 {check.initialLongest} 字</>}
    {record.finalRequestId && measured(check.finalLongest) && <span className={check.finalLongest > check.limit ? 'roundtable-warning' : undefined}>
      {' · '}{revised && !retained ? '补答' : '正文'}最长 {check.finalLongest} 字
    </span>}
  </p>;
}

function Opinions({ record }: { record: RoundtableOpinions }) {
  return <>
    {!!record.assessments?.length && <div>
      <strong>逐项质疑</strong> · 引用与来源由模型自述
      {record.assessments.map(item => <div className="roundtable-entry" key={item.proposal}>
        <p><strong>{item.proposal}</strong> · {item.source && item.source !== 'UNKNOWN' ? `来源 ${item.source}` : '来源未知'}</p>
        <blockquote>{item.quote}</blockquote>
        <p>{item.test}</p>
      </div>)}
    </div>}
    {!!record.decisions?.length && <div>
      <strong>异议与取舍</strong>
      {record.decisions.map(item => <p className="roundtable-entry" key={item.critique}><strong>{item.critique}</strong> · {item.reason}</p>)}
    </div>}
    {record.recommendation && <p><strong>建议</strong> · {record.recommendation}</p>}
    {record.counterexample && <p><strong>反例</strong> · {record.counterexample}</p>}
    {record.unknowns && <p><strong>待核实的未知项</strong> · {record.unknowns}</p>}
  </>;
}

type EvidenceProps = { task: Task; record: RoundtableRecord; item: Evidence };

function DraftOpinions({ draft, verdicts }: { draft: RoundtableOpinions; verdicts?: RoundtableOpinions['verdicts'] }) {
  return <section className="roundtable-unresolved" aria-label="补答遗漏的初稿意见">
    <strong>补答遗漏的初稿意见</strong>
    <Opinions record={draft} />
    {verdicts?.map(verdict =>
      <p key={verdict.proposal + verdict.critique}>{verdict.critique} 对 {verdict.proposal} · {stances[verdict.stance]}</p>)}
  </section>;
}

function ProposalComparison({ task, record, item }: EvidenceProps) {
  const comparison = useMemo(() => proposalComparison(task, item, record), [task, item, record]);
  const [verified, setVerified] = useState<{ digests: { text: string; expected: string }[]; valid: boolean }>();
  // 轮询会创建新的任务对象，相同的原文与摘要可沿用本面板内的校验结果。
  const current = verified && comparison && comparison.digests.length === verified.digests.length
    && comparison.digests.every(({ text, expected }, i) => text === verified.digests[i].text && expected === verified.digests[i].expected);
  useEffect(() => {
    if (!comparison || current) return;
    let active = true;
    const { digests } = comparison;
    Promise.all(digests.map(async ({ text, expected }) => await sha256(text) === expected))
      .then(results => results.every(Boolean))
      .catch(() => false)
      .then(valid => {
        if (active) setVerified({ digests, valid });
      });
    return () => { active = false; };
  }, [comparison, current]);

  if (comparison && !current) return <p>正在核对提案与质疑原件…</p>;
  if (!comparison || !verified?.valid) return <p className="roundtable-warning">无法核对本轮提案与质疑，请查看下方原件及失效记录。</p>;
  const counts = comparison.verdicts?.counts;
  return <><section className="roundtable-comparison" aria-label="按提案对照质疑">
    <strong>按提案对照质疑</strong>
    {counts && <p>汇总者采纳 {counts.ACCEPT} 条，驳回 {counts.REJECT} 条，待核实 {counts.VERIFY} 条
      {counts.missing > 0 && <span className="roundtable-warning">，缺少取舍 {counts.missing} 条</span>}
    </p>}
    {record.sourceAccess && <p>末稿有来源的 {comparison.references} 条引用指向 {comparison.labels.length} 份原件
      {!!comparison.labels.length && <>（{comparison.labels.join('、')}）</>}</p>}
    {comparison.summary && comparison.references > 0 && <p>
      {comparison.summary.baselineReferences > 0 && <>修改前的命令结果被引用 {comparison.summary.baselineReferences} 次。</>}
      {comparison.summary.fileReferences > 0 && <>文件引用覆盖 {comparison.summary.distinctFileContents} 种内容，
        其中 {comparison.summary.confirmedFileReferences}/{comparison.summary.fileReferences} 条有质疑者本轮的完整读取回执。</>}
    </p>}
    {comparison.rows.map(row => <details key={row.proposal}>
      <summary>{row.proposal} · {roles.get(row.role) || row.role} · 末稿 {row.finalCount}/3
        {row.draftCount > 0 && <span className="roundtable-warning"> · 初稿待核实 {row.draftCount}</span>}
        {row.missingCount > 0 && <span className="roundtable-warning"> · 缺项 {row.missingCount}</span>}
      </summary>
      <div className="roundtable-checks">
        {row.checks.map(check => {
          const verdict = comparison.verdicts?.positions.get(row.proposal + check.critique);
          return <div key={check.critique}>
          <p><strong>{check.critique} · {roles.get(check.role) || check.role}</strong>
            {check.state === 'DRAFT' && <span className="roundtable-warning"> · 初稿待核实</span>}
            {check.source && <> · {check.source === 'UNKNOWN' ? '来源未知' : '来源 ' + check.source}</>}
            {check.basis === 'BASELINE' && <> · 修改前的命令结果</>}
            {check.basis === 'FILE_READ' && <> · 已完整读取同版文件</>}
            {check.basis === 'FILE_UNCONFIRMED' && <span className="roundtable-warning"> · 缺少同版读取回执</span>}
          </p>
          {check.state === 'MISSING' ? <p className="roundtable-warning">未收到有效质疑</p> : <>
            <blockquote>{check.quote}</blockquote><p>{check.test}</p>
          </>}
          {comparison.verdicts && check.state === 'FINAL' && <p className={(!verdict || verdict === 'VERIFY') ? 'roundtable-warning' : undefined}>
            汇总取舍 · {verdict ? stances[verdict] : '缺少取舍'}
          </p>}
          {check.file?.receipt && <details className="roundtable-reference">
            <summary>{check.critique} 的读取回执 · {check.file.path}</summary>
            <p>文件操作 <code>{check.file.receipt.fileOperationId}</code></p>
            <p>模型请求 <code>{check.file.receipt.modelRequestId}</code></p>
            <p>回执 SHA-256 <code>{check.file.receipt.receiptDigest}</code></p>
          </details>}
        </div>;
        })}
      </div>
    </details>)}
  </section>
    {comparison.verdicts && record.unresolvedDraft &&
      <DraftOpinions draft={record.unresolvedDraft} verdicts={comparison.verdicts.omitted} />}
  </>;
}

export function RoundtableEvidence({ task, record, item }: EvidenceProps) {
  const output = item.output;
  const coverage = { RECORDED: '提案已记录', COMPLETE: '结构覆盖完整', INCOMPLETE: '结构有缺项' }[record.coverage];
  const pending = Array.isArray(record.pending) ? record.pending.filter(issue => issue !== record.unknowns) : [];
  const verifyDraft = task.roundtableHandoffVersion === 6 && record.phase === 'SYNTHESIS';
  // 补答即便与初稿逐字相同，也保留两次请求的原文。
  const separateRequests = !!(record.initialRequestId && record.finalRequestId && record.initialRequestId !== record.finalRequestId);
  const followup = !!record.followupCalls || !!record.feedback || separateRequests;
  const showInitial = record.initialOutput && (followup || record.initialOutput !== record.finalOutput);
  const showFinal = record.finalOutput && (followup || record.finalOutput !== output);
  const finalTitle = followup ? '最终答复原文' : '模型答复原文';
  return <section className="roundtable-evidence" aria-label="圆桌证据">
    <p><strong>{coverage}</strong> · 独立支持尚未核实</p>
    <CorrectionSummary record={record} />
    {record.retainedInitialAnswer && <p className="roundtable-warning">补答未采用，当前展示初稿正文。请对照两次原文核对缺项。</p>}
    <ParagraphCheck record={record} />
    {record.phase === 'SYNTHESIS' && (record.comparison || verifyDraft) && <ProposalComparison task={task} item={item} record={record} />}
    <Opinions record={record} />
    {!!record.gaps?.length && <p className="roundtable-warning"><strong>缺项</strong> · {record.gaps.join('\n')}</p>}
    {!!pending?.length && <p className="roundtable-warning"><strong>待处理</strong> · {pending.join('\n')}</p>}
    {record.unresolvedDraft && !verifyDraft && <DraftOpinions draft={record.unresolvedDraft} />}
    <RoundtableReferences task={task} record={record} />
    {!!record.followupCalls && <p><strong>补证调用</strong> · {record.followupCalls} 次</p>}
    {record.feedback && <p><strong>补证反馈</strong> · {record.feedback}</p>}
    {record.initialRequestId && record.initialRequestId !== record.finalRequestId && <p>首次请求 <code>{record.initialRequestId}</code></p>}
    {showInitial && <details className="roundtable-initial">
      <summary>首次答复</summary>
      {!!record.initialGaps?.length && <p className="roundtable-warning">初稿缺项 · {record.initialGaps.join('\n')}</p>}
      <pre>{record.initialOutput}</pre>
    </details>}
    {record.finalRequestId && <p>{followup ? '最终请求' : '模型请求'} <code>{record.finalRequestId}</code></p>}
    {showFinal && <details className="roundtable-final">
      <summary>{record.correction?.format === 'FIELDS' ? '补充字段原文' : finalTitle}</summary>
      <pre>{record.finalOutput}</pre>
    </details>}
  </section>;
}
