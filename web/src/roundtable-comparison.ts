import type { Evidence, RoundtableComparison, RoundtableRecord, Task } from './types';

type Digest = { text: string; expected: string };
type Source = NonNullable<RoundtableRecord['sources']>[number];
type ComparisonEntry = RoundtableComparison['entries'][number];
type FileCitation = { path: string; sha256: string; receipt?: NonNullable<RoundtableRecord['fileReads']>[string] };
type Check = ComparisonEntry & { role: string; quote?: string; test?: string; file?: FileCitation };

const proposals = ['P1', 'P2', 'P3'];
const critiques = ['C1', 'C2', 'C3'];

function collectTargets(task: Task, item: Evidence, record: RoundtableRecord, digests: Digest[]) {
  const targets = record.targets;
  if (!Array.isArray(targets) || targets.length !== 6 || !item.inputVersion || item.version !== item.inputVersion || item.status !== 'PASSED'
      || item.exitCode !== 0 || task.invalidatedEvidence?.includes(item.id)) return null;
  const originals = new Map<string, Evidence>();
  const labels = [...proposals, ...critiques];
  for (const [index, target] of targets.entries()) {
    if (!target?.evidenceId) return null;
    const matches = task.evidence?.filter(entry => entry.id === target.evidenceId);
    if (matches?.length !== 1 || task.invalidatedEvidence?.includes(target.evidenceId)) return null;
    const source = matches[0];
    if (target.label !== labels[index] || !target.agentRunId || source.agentRunId !== target.agentRunId
        || target.inputVersion !== item.inputVersion || source.inputVersion !== target.inputVersion || source.version !== target.inputVersion
        || source.role !== target.role || source.kind !== 'AGENT' || source.status !== 'PASSED' || source.exitCode !== 0
        || source.roundtable?.schemaVersion !== 1 || source.roundtable.phase !== (index < 3 ? 'PROPOSAL' : 'CRITIQUE')
        || typeof source.output !== 'string') return null;
    digests.push({ text: source.output, expected: target.outputSha256 });
    originals.set(target.label, source);
  }
  if (new Set(targets.map(target => target.evidenceId)).size !== labels.length
      || new Set(targets.map(target => target.agentRunId)).size !== labels.length) return null;
  return originals;
}

function sameSource(sources: Source[] | undefined, expected: Source, proposal: string) {
  if (!Array.isArray(sources)) return false;
  const matches = sources.filter(source => source?.label === expected.label);
  if (matches.length !== 1) return false;
  const original = matches[0];
  if (original.kind !== expected.kind || !Array.isArray(original.proposals) || !original.proposals.includes(proposal)) return false;
  if (expected.kind === 'BASELINE') return !!expected.evidenceId && original.evidenceId === expected.evidenceId;
  return expected.kind === 'FILE' && !!expected.path && original.path === expected.path
    && !!expected.sha256 && original.sha256 === expected.sha256;
}

/** 未登记该路径时返回 undefined。已有回执损坏或内容错版时返回 null，停止展示核对结果。 */
function fileReceipt(original: Evidence, path: string, sha256: string) {
  const reads = original.roundtable?.fileReads;
  if (reads === undefined) return undefined;
  if (!reads || typeof reads !== 'object' || Array.isArray(reads)) return null;
  if (!Object.hasOwn(reads, path)) return undefined;
  const read = reads[path];
  if (typeof read?.fileOperationId !== 'string' || !read.fileOperationId.trim()
      || typeof read.modelRequestId !== 'string' || !read.modelRequestId.trim() || read.sha256 !== sha256
      || typeof read.receiptDigest !== 'string' || !/^[a-f0-9]{64}$/.test(read.receiptDigest)) return null;
  return read;
}

/** 按提案和质疑各自的完整读取回执核对引用。相同内容的另一条路径不能补作本次读取。 */
function fileCitation(entry: ComparisonEntry, source: Source, proposal: Evidence, critique: Evidence): FileCitation | null {
  const { path, sha256 } = source;
  if (typeof path !== 'string' || !path || typeof sha256 !== 'string' || !/^[a-f0-9]{64}$/.test(sha256)
      || !fileReceipt(proposal, path, sha256)) return null;
  const receipt = fileReceipt(critique, path, sha256);
  if (receipt === null || entry.basis !== (receipt ? 'FILE_READ' : 'FILE_UNCONFIRMED')
      || entry.readReceiptDigest !== receipt?.receiptDigest) return null;
  return { path, sha256, receipt };
}

function resolveCheck(entry: ComparisonEntry, proposal: Evidence, critique: Evidence,
  record: RoundtableRecord, digests: Digest[], trackReceipts: boolean): Check | null {
  const opinions = critique.roundtable!;
  const submitted = opinions.assessments ?? [];
  const omitted = opinions.unresolvedDraft?.assessments ?? [];
  if (!Array.isArray(submitted) || !Array.isArray(omitted)) return null;
  const final = submitted.filter(opinion => opinion?.proposal === entry.proposal);
  const draft = omitted.filter(opinion => opinion?.proposal === entry.proposal);
  const role = critique.role || '';
  if ((!trackReceipts || !entry.source || entry.source === 'UNKNOWN')
      && (entry.basis !== undefined || entry.readReceiptDigest !== undefined)) return null;
  if (!final.length && !draft.length) {
    return entry.state === 'MISSING' && entry.source === undefined && entry.opinionSha256 === undefined ? { ...entry, role } : null;
  }
  if (final.length + draft.length !== 1 || entry.state !== (final.length ? 'FINAL' : 'DRAFT')) return null;
  const opinion = final[0] || draft[0];
  if (opinion.evidenceId !== proposal.id || typeof opinion.quote !== 'string' || !opinion.quote || opinion.quote.length > 300
      || !proposal.output?.slice(0, 12000).includes(opinion.quote) || typeof opinion.test !== 'string' || !opinion.test
      || opinion.test.length > 4000 || !entry.opinionSha256) return null;
  let file: FileCitation | undefined;
  if (record.sourceAccess) {
    if (entry.source !== opinion.source) return null;
    if (entry.source !== 'UNKNOWN') {
      const matches = record.sources?.filter(source => source?.label === entry.source);
      if (!entry.source || matches?.length !== 1 || !Array.isArray(matches[0].proposals) || !matches[0].proposals.includes(entry.proposal)
          || !sameSource(opinions.sources, matches[0], entry.proposal)) return null;
      if (trackReceipts && matches[0].kind === 'BASELINE') {
        if (entry.basis !== 'BASELINE' || entry.readReceiptDigest !== undefined) return null;
      } else if (trackReceipts) {
        const citation = fileCitation(entry, matches[0], proposal, critique);
        if (!citation) return null;
        file = citation;
      }
    }
  } else if (entry.source !== undefined) return null;
  digests.push({ text: opinion.quote.length + ':' + opinion.quote + opinion.test, expected: entry.opinionSha256 });
  return { ...entry, role, file, quote: opinion.quote, test: opinion.test };
}

/** 只引用本次汇总绑定的六份原件。缺项与初稿单列，来源数量仅按有编号的末稿复算。 */
export function proposalComparison(task: Task, item: Evidence, record: RoundtableRecord) {
  const index = record.comparison;
  if (!Array.isArray(index?.entries) || index.entries.length !== 9 || typeof record.sourceAccess !== 'boolean') return null;
  if (record.sourceAccess && (!Array.isArray(record.sources) || record.sources.some(source => !source?.label))) return null;
  const digests: Digest[] = [];
  const originals = collectTargets(task, item, record, digests);
  if (!originals) return null;
  const cited = new Set<string>();
  const trackReceipts = task.roundtableHandoffVersion === 5 && record.sourceAccess;
  const hashes = new Set<string>();
  const rows = [];
  let references = 0;
  let fileReferences = 0;
  let confirmedFileReferences = 0;
  for (const proposal of proposals) {
    const original = originals.get(proposal)!;
    const checks: Check[] = [];
    for (const critique of critiques) {
      const entry = index.entries[rows.length * critiques.length + checks.length];
      if (entry?.proposal !== proposal || entry.critique !== critique) return null;
      const check = resolveCheck(entry, original, originals.get(critique)!, record, digests, trackReceipts);
      if (!check) return null;
      checks.push(check);
      if (check.state === 'FINAL' && check.source && check.source !== 'UNKNOWN') {
        references++;
        cited.add(check.source);
        if (check.file) {
          fileReferences++;
          if (check.file.receipt) confirmedFileReferences++;
          hashes.add(check.file.sha256);
        }
      }
    }
    const finalCount = checks.filter(check => check.state === 'FINAL').length;
    const draftCount = checks.filter(check => check.state === 'DRAFT').length;
    rows.push({ proposal, role: original.role || '', checks, finalCount, draftCount, missingCount: checks.length - finalCount - draftCount });
  }
  const labels = [...cited];
  if (record.sourceAccess) {
    if (references !== index.references || !Array.isArray(index.citedSources) || labels.length !== index.citedSources.length
        || index.citedSources.some((label, i) => label !== labels[i])) return null;
    for (const source of record.sources || []) {
      if (source.kind !== 'BASELINE' || !cited.has(source.label)) continue;
      const checks = task.evidence?.filter(entry => entry.id === source.evidenceId);
      if (checks?.length !== 1 || checks[0].kind !== 'BASELINE' || checks[0].version !== item.inputVersion
          || task.invalidatedEvidence?.includes(checks[0].id)) return null;
    }
  } else if (index.references !== undefined || index.citedSources !== undefined) return null;
  const summary = index.sourceSummary;
  if (trackReceipts) {
    if (!summary || summary.fileReferences !== fileReferences || summary.confirmedFileReferences !== confirmedFileReferences
        || summary.baselineReferences !== references - fileReferences || summary.distinctFileContents !== hashes.size) return null;
  } else if (summary !== undefined) return null;
  return { rows, digests, references, labels, summary };
}
