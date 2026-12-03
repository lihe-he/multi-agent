import { createHash } from 'node:crypto';

export const sha256 = value => createHash('sha256').update(value).digest('hex');
const ratio = (numerator, denominator) => ({ numerator, denominator, value: denominator === 0 ? null : numerator / denominator });
const evidenceKey = (source, line) => `${source}:${line}`;
const digestPattern = /^[0-9a-f]{64}$/;

// Gold identifies source facts; it is supplied before any query and never inferred from results.
export function scoreQualityCase(testCase, candidates, oracle, query) {
  if (!Array.isArray(testCase.criticalEvidence) || testCase.criticalEvidence.length === 0 && testCase.expectation !== 'NEGATIVE') throw new Error('Positive quality cases require nonempty fixed gold');
  if (testCase.expectation === 'NEGATIVE' && testCase.criticalEvidence.length !== 0) throw new Error('Negative cases cannot contain positive gold');
  const expected = new Set(testCase.criticalEvidence.map(item => evidenceKey(item.source, item.line)));
  if (expected.size !== testCase.criticalEvidence.length) throw new Error('Duplicate critical evidence in gold');
  for (const item of testCase.criticalEvidence) {
    const source = oracle.find(source => source.id === item.source);
    if (!source || !Number.isInteger(item.line) || item.line < 1 || item.line > source.content.split('\n').length) throw new Error('Gold points outside the fixed corpus');
  }
  const found = new Set(), errors = [], obsolete = [], verified = [];
  const candidateIds = new Set(), ordinals = new Set(), locations = new Set();
  for (const candidate of candidates) {
    const faults = [];
    const kind = candidate.attribution?.sourceKind;
    const location = candidate.location ?? {};
    const sources = oracle.filter(source => source.sourceKind === kind && (
      kind === 'PROJECT_FILES' ? source.path === location.relativePath :
        kind === 'PROJECT_MEMORY' ? source.memoryId === location.memoryId :
          kind === 'SESSION_MESSAGES' && source.messageId === location.messageId && source.sessionId === location.sessionId));
    if (sources.length !== 1) faults.push('UNKNOWN_OR_AMBIGUOUS_SOURCE');
    if (!digestPattern.test(candidate.id ?? '') || candidateIds.has(candidate.id)) faults.push('INVALID_OR_DUPLICATE_CANDIDATE_ID');
    if (!Number.isInteger(candidate.ordinal) || candidate.ordinal < 1 || ordinals.has(candidate.ordinal)) faults.push('INVALID_OR_DUPLICATE_ORDINAL');
    candidateIds.add(candidate.id); ordinals.add(candidate.ordinal);
    if (!testCase.sourceKinds.includes(kind) || candidate.sourceKind && candidate.sourceKind !== kind) faults.push('SOURCE_KIND_MISMATCH');
    const source = sources[0];
    if (source) {
      const logicalLocation = evidenceKey(source.id, location.line);
      if (locations.has(logicalLocation)) faults.push('DUPLICATE_LOGICAL_SOURCE_LINE');
      locations.add(logicalLocation);
      if (candidate.attribution?.projectId !== source.projectId || query.projectId !== source.projectId) faults.push('PROJECT_MISMATCH');
      const coverage = query.coverage?.sources?.[kind];
      if (!coverage || candidate.snapshotId !== coverage.snapshotId) faults.push('SNAPSHOT_MISMATCH');
      if (candidate.contentDigest !== sha256(source.content)) faults.push('CONTENT_DIGEST_MISMATCH');
      if (candidate.freshness !== (kind === 'PROJECT_FILES' ? 'CAPTURED_OBSERVATION' : 'CURRENT')) faults.push('SOURCE_NOT_CURRENT_OR_CAPTURED');
      if (kind !== 'PROJECT_FILES' && (!digestPattern.test(candidate.contentVersion ?? '') || candidate.sourceView !== coverage?.manifestDigest)) faults.push('DATABASE_VERSION_REFERENCE_INVALID');
      if (kind === 'PROJECT_MEMORY' && location.memoryVersion !== source.memoryVersion) faults.push('MEMORY_VERSION_MISMATCH');
      if (kind === 'SESSION_MESSAGES' && (location.sessionVersion !== source.sessionVersion || location.kind !== 'NOTE')) faults.push('SESSION_VERSION_OR_KIND_MISMATCH');
      const lines = source.content.split('\n');
      const line = Number.isInteger(location.line) && location.line > 0 ? lines[location.line - 1] : undefined;
      if (line === undefined || candidate.excerpt !== line || candidate.excerptDigest !== sha256(line) || location.lineSha256 !== sha256(line)) faults.push('LINE_OR_EXCERPT_MISMATCH');
      if (typeof line !== 'string' || !Number.isInteger(location.startCharacter) || !Number.isInteger(location.endCharacter)
          || location.startCharacter < 0 || location.endCharacter <= location.startCharacter || location.endCharacter > line.length
          || line.slice(location.startCharacter, location.endCharacter) !== location.matchedText) faults.push('MATCH_RANGE_MISMATCH');
      if (typeof line === 'string' && Number.isInteger(location.startCharacter) && Number.isInteger(location.endCharacter)) {
        const prefix = lines.slice(0, location.line - 1).join('\n') + (location.line > 1 ? '\n' : '');
        if (location.startByte !== Buffer.byteLength(prefix + line.slice(0, location.startCharacter))
            || location.endByte !== Buffer.byteLength(prefix + line.slice(0, location.endCharacter))) faults.push('UTF8_RANGE_MISMATCH');
        if (typeof location.matchedText !== 'string' || location.matchedText.toLowerCase() !== testCase.query.toLowerCase()) faults.push('MATCHED_KEYWORD_MISMATCH');
      }
      if (!faults.length) {
        const key = logicalLocation;
        verified.push({ candidateId: candidate.id, source: source.id, line: location.line });
        if (expected.has(key)) found.add(key);
        if (source.obsolete) obsolete.push({ candidateId: candidate.id, source: source.id, line: location.line });
      }
    }
    if (faults.length) errors.push({ candidateId: candidate.id ?? null, ordinal: candidate.ordinal ?? null, reasons: faults });
  }
  const missing = [...expected].filter(key => !found.has(key));
  return {
    criticalRecall: ratio(found.size, expected.size), missingCriticalEvidence: missing,
    sourceCorrectness: ratio(verified.length, candidates.length),
    obsoleteContentHits: { count: obsolete.length, candidates: obsolete },
    qualityGaps: [...missing.map(evidence => ({ code: 'CRITICAL_EVIDENCE_MISSED', evidence })), ...obsolete.map(item => ({ code: 'OBSOLETE_SOURCE_RETURNED', ...item })),
      ...(testCase.expectation === 'NEGATIVE' && candidates.length ? [{ code: 'NEGATIVE_QUERY_RETURNED_CANDIDATES', count: candidates.length }] : [])],
    integrityErrors: errors,
    coverageLimited: query.status !== 'COMPLETED' || query.coverage?.query?.sourceSetComplete !== true || query.coverage?.query?.resultLimitTruncated !== false,
    scope: 'FIXED_SOURCE_AND_LINE_GOLD; PROVENANCE_CORRECTNESS_IS_NOT_SEMANTIC_RELEVANCE_PRECISION'
  };
}

export function summarizeQuality(cases) {
  const sum = selector => cases.reduce((total, entry) => total + selector(entry.metrics), 0);
  const samples = cases.map(entry => entry.httpAndPaginationMillis).filter(Number.isFinite).sort((a, b) => a - b);
  const quantile = value => samples.length ? samples[Math.min(samples.length - 1, Math.ceil(samples.length * value) - 1)] : null;
  return {
    evaluatedQueries: cases.length,
    criticalRecallMicro: ratio(sum(item => item.criticalRecall.numerator), sum(item => item.criticalRecall.denominator)),
    sourceCorrectnessMicro: ratio(sum(item => item.sourceCorrectness.numerator), sum(item => item.sourceCorrectness.denominator)),
    obsoleteContentHits: sum(item => item.obsoleteContentHits.count),
    integrityErrorCount: sum(item => item.integrityErrors.length),
    qualityGapCount: sum(item => item.qualityGaps.length),
    coverageLimitedQueries: cases.filter(entry => entry.metrics.coverageLimited).length,
    httpAndPaginationMillis: { samples: samples.length, min: samples[0] ?? null, median: quantile(0.5), p95: quantile(0.95), max: samples.at(-1) ?? null, method: 'NEAREST_RANK; SMALL_FIXED_CORPUS_NOT_A_PERFORMANCE_CLAIM' }
  };
}
