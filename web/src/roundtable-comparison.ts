import type { Evidence, RoundtableComparison, RoundtableRecord, Task } from './types';

type Digest = { text: string; expected: string };
type Source = NonNullable<RoundtableRecord['sources']>[number];
type ComparisonEntry = RoundtableComparison['entries'][number];
type Verdict = NonNullable<RoundtableRecord['verdicts']>[number];
type Stance = Verdict['stance'];
type Reply = { roundtable?: unknown; verdicts?: Record<string, unknown>; corrections?: Record<string, unknown> };
type FileCitation = { path: string; sha256: string; receipt?: NonNullable<RoundtableRecord['fileReads']>[string] };
type Check = ComparisonEntry & { role: string; quote?: string; test?: string; file?: FileCitation };

const proposals = ['P1', 'P2', 'P3'];
const critiques = ['C1', 'C2', 'C3'];

/** JSON.parse 会合并同名键。对照原文中字符串外的冒号数，连转义后重名的键也能识别。 */
function readReply(raw: string | undefined): Reply | null {
  if (typeof raw !== 'string' || raw.length > 512000) return null;
  let quoted = false;
  let depth = 0;
  let fields = 0;
  for (let i = 0; i < raw.length; i++) {
    const char = raw[i];
    if (quoted && char === '\\') i++;
    else if (char === '"') quoted = !quoted;
    else if (!quoted) {
      if (char === ':') fields++;
      if (char === '{' || char === '[') depth++;
      if (char === '}' || char === ']') depth--;
      if (depth > 64) return null;
    }
  }
  try {
    const reply = JSON.parse(raw, (_, value) => {
      if (value && typeof value === 'object' && !Array.isArray(value)) fields -= Object.keys(value).length;
      return value;
    });
    return fields === 0 && reply && typeof reply === 'object' && !Array.isArray(reply) ? reply : null;
  } catch {
    return null;
  }
}

function stanceOf(value: unknown): Stance | undefined {
  if (value === 'ACCEPT' || value === 'REJECT' || value === 'VERIFY') return value;
}

/** 按字段补答时只取本次指定的位置，其余取舍必须能在初稿中查到。 */
function submittedVerdicts(record: RoundtableRecord, final: Reply | null, labels: Set<string>,
  draft: Map<string, Stance>): Record<string, unknown> | null {
  if (record.correction?.format !== 'FIELDS') {
    if (record.correction?.format === 'INVALID' || final?.roundtable !== 'SYNTHESIS') {
      return record.coverage === 'COMPLETE' ? null : {};
    }
    const values = final.verdicts ?? {};
    if (typeof values !== 'object' || Array.isArray(values)) return record.coverage === 'COMPLETE' ? null : {};
    return values;
  }
  const requested = record.correction.requested;
  const changes = final?.corrections;
  if (!changes || typeof changes !== 'object' || Array.isArray(changes) || Object.keys(final).length !== 1
      || !Array.isArray(requested) || !requested.length || new Set(requested).size !== requested.length
      || Object.keys(changes).length !== requested.length) return null;
  const values: Record<string, unknown> = Object.fromEntries(draft);
  for (const key of requested) {
    if (typeof key !== 'string' || !Object.hasOwn(changes, key)) return null;
    if (!key.startsWith('P')) continue;
    if (!labels.has(key) || draft.has(key)) return null;
    values[key] = changes[key];
  }
  return Object.keys(values).length === labels.size ? values : null;
}

function matchesVerdict(verdict: Verdict | undefined, entry: ComparisonEntry, stance: Stance, evidenceId: string) {
  return verdict?.proposal === entry.proposal && verdict.critique === entry.critique && verdict.stance === stance
    && verdict.evidenceId === evidenceId && verdict.opinionSha256 === entry.opinionSha256;
}

function reviewVerdicts(record: RoundtableRecord, index: RoundtableComparison, originals: Map<string, Evidence>) {
  const entries = index.entries.filter(entry => entry.state === 'FINAL');
  const labels = new Set(entries.map(entry => entry.proposal + entry.critique));
  const initial = readReply(record.initialOutput);
  const draft = new Map<string, Stance>();
  if (initial?.roundtable === 'SYNTHESIS') {
    for (const key of labels) {
      const stance = stanceOf(initial.verdicts?.[key]);
      if (stance) draft.set(key, stance);
    }
  } else if (record.correction?.format === 'FIELDS') return null;
  const final = record.finalOutput === undefined || record.finalOutput === record.initialOutput ? initial : readReply(record.finalOutput);
  const values = submittedVerdicts(record, final, labels, draft);
  const saved = record.verdicts === undefined ? [] : record.verdicts;
  const omitted = record.unresolvedDraft?.verdicts === undefined ? [] : record.unresolvedDraft.verdicts;
  if (!values || !Array.isArray(saved) || !Array.isArray(omitted)) return null;
  const pending = new Set(Array.isArray(record.pending) ? record.pending : []);
  const summary = index.sourceSummary;
  const sameFileContent = summary?.baselineReferences === 0 && summary.distinctFileContents === 1;
  if (summary && (index.references ?? 0) > 1 && (sameFileContent || index.citedSources?.length === 1)
      && !pending.has('请用独立验证核对同源质疑的结论')) return null;
  const positions = new Map<string, Stance>();
  const counts = { ACCEPT: 0, REJECT: 0, VERIFY: 0, missing: 0 };
  let draftIndex = 0;
  for (const entry of entries) {
    const key = entry.proposal + entry.critique;
    const evidenceId = originals.get(entry.critique)!.id;
    const name = entry.critique + ' 对 ' + entry.proposal + ' 的';
    if (entry.basis === 'FILE_UNCONFIRMED' && !pending.has(name + '引用需回查原件')) return null;
    const stance = stanceOf(values[key]);
    if (!stance) {
      if (!pending.has(name + '质疑缺少汇总取舍')) return null;
      const previous = draft.get(key);
      if (previous && !matchesVerdict(omitted[draftIndex++], entry, previous, evidenceId)) return null;
      counts.missing++;
      continue;
    }
    if (stance === 'VERIFY' && !pending.has(name + '质疑待核实')) return null;
    if (!matchesVerdict(saved[positions.size], entry, stance, evidenceId)) return null;
    positions.set(key, stance);
    counts[stance]++;
  }
  if (saved.length !== positions.size || omitted.length !== draftIndex) return null;
  if (record.coverage === 'COMPLETE' && (counts.missing || Object.keys(values).length !== positions.size)) return null;
  return { positions, counts, omitted };
}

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
  const trackVerdicts = task.roundtableHandoffVersion === 6;
  const trackReceipts = (task.roundtableHandoffVersion === 5 || trackVerdicts) && record.sourceAccess;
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
  const verdicts = trackVerdicts ? reviewVerdicts(record, index, originals) : undefined;
  if (verdicts === null) return null;
  return { rows, digests, references, labels, summary, verdicts };
}
