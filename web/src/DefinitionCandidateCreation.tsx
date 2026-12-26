import { useEffect, useRef, useState } from 'react';
import { api, currentConnection, post } from './api';
import { readBrowserValue, writeBrowserValue } from './browser-storage';
import type { CandidateContent, CandidateInput, DefinitionCandidate } from './agent-definition-candidates';
import { candidatePath, isRecord, rejectedDefinitionRequest, requireCandidate, sameCandidateContent } from './agent-definition-candidates';

type PendingCandidate = { id: string; definitionId: string; baseUrl: string; expectedBaseVersion: number; source: CandidateInput['source']; sourceVersion?: number; definition: CandidateContent };
const pendingKey = 'workbench-pending-definition-candidates';
let rememberedCandidates: PendingCandidate[] = [];

function storedCandidates(): PendingCandidate[] {
  try {
    const value: unknown = JSON.parse(readBrowserValue('sessionStorage', pendingKey) || '[]');
    return Array.isArray(value) ? value.filter(item => isRecord(item) && typeof item.id === 'string' && typeof item.definitionId === 'string' && typeof item.baseUrl === 'string'
      && Number.isSafeInteger(item.expectedBaseVersion) && ['EDIT', 'MARKDOWN', 'ROLLBACK'].includes(String(item.source)) && isRecord(item.definition)) as PendingCandidate[] : [];
  } catch { return []; }
}

export function pendingDefinitionCandidates(): PendingCandidate[] {
  return [...new Map([...storedCandidates(), ...rememberedCandidates].map(item => [item.id, item])).values()]
    .filter(item => item.baseUrl === currentConnection().baseUrl).slice(-10);
}

function rememberCandidate(value: PendingCandidate, remove = false) {
  const records = [...new Map([...storedCandidates(), ...rememberedCandidates].map(item => [item.id, item])).values()].filter(item => item.id !== value.id);
  rememberedCandidates = remove ? records : [...records, value].slice(-30);
  writeBrowserValue('sessionStorage', pendingKey, JSON.stringify(rememberedCandidates));
}

export function forgetPendingDefinitionCandidate(id: string) {
  const original = pendingDefinitionCandidates().find(item => item.id === id);
  if (original) rememberCandidate(original, true);
}

function requireOriginalCandidate(candidate: DefinitionCandidate, pending: PendingCandidate) {
  if (candidate.id !== pending.id || candidate.definitionId !== pending.definitionId || candidate.expectedBaseVersion !== pending.expectedBaseVersion
      || candidate.source !== pending.source || candidate.sourceVersion !== pending.sourceVersion || !sameCandidateContent(candidate.definition, pending.definition)) {
    throw new Error('候选回执不属于本次内容和基准。');
  }
}

export function requirePendingDefinitionCandidate(candidate: DefinitionCandidate) {
  const pending = pendingDefinitionCandidates().find(item => item.id === candidate.id);
  if (pending) requireOriginalCandidate(candidate, pending);
}

export function useDefinitionCandidateCreation(onCreated: (candidate: DefinitionCandidate) => void) {
  const [busy, setBusy] = useState(false), [error, setError] = useState(''), [pending, setPending] = useState<PendingCandidate | null>(null);
  const inFlight = useRef(false), mounted = useRef(true), connection = useRef(currentConnection());
  useEffect(() => { mounted.current = true; return () => { mounted.current = false; }; }, []);
  const current = () => mounted.current && connection.current === currentConnection();

  async function create(input: CandidateInput, expectedContent?: CandidateContent) {
    if (inFlight.current || pending || !current()) return false;
    const definition = input.source === 'EDIT' ? input.definition : expectedContent;
    if (!definition) throw new Error('缺少已核对的候选职责内容。');
    const requestId = crypto.randomUUID(), tracked: PendingCandidate = { id: requestId, definitionId: input.definitionId, baseUrl: currentConnection().baseUrl,
      expectedBaseVersion: input.expectedBaseVersion, source: input.source, ...(input.source === 'ROLLBACK' ? { sourceVersion: input.sourceVersion } : {}), definition };
    rememberCandidate(tracked); setPending(tracked); setError(''); setBusy(true); inFlight.current = true;
    try {
      const candidate = requireCandidate(await post<unknown>('/agent-definition-candidates', { requestId, ...input }));
      requireOriginalCandidate(candidate, tracked);
      rememberCandidate(tracked, true);
      if (current()) { setPending(null); onCreated(candidate); }
      return true;
    } catch (failure) {
      if (current()) {
        if (rejectedDefinitionRequest(failure)) { rememberCandidate(tracked, true); setPending(null); }
        setError((failure as Error).message);
      }
      return false;
    } finally { inFlight.current = false; if (mounted.current) setBusy(false); }
  }

  async function find() {
    if (!pending || inFlight.current || !current()) return;
    inFlight.current = true; setBusy(true); setError('');
    try {
      const candidate = requireCandidate(await api<unknown>(candidatePath(pending.id)));
      requireOriginalCandidate(candidate, pending);
      rememberCandidate(pending, true);
      if (current()) { setPending(null); onCreated(candidate); }
    } catch (failure) { if (current()) setError(`尚未确认原候选：${(failure as Error).message}。保留原编号，不自动重新提交。`); }
    finally { inFlight.current = false; if (mounted.current) setBusy(false); }
  }
  return { busy, error, pending, create, find, clearError: () => setError(''), connectionChanged: !current(), locked: busy || !!pending || !current() };
}

export function CandidateCreationFeedback({ creation }: { creation: ReturnType<typeof useDefinitionCandidateCreation> }) {
  return <>{creation.error && <p className="form-error" role="alert">{creation.error}</p>}{creation.connectionChanged && <p className="form-error" role="alert">核心连接已变化，请关闭后重新核对职责与基准。</p>}{creation.pending && <div className="definition-candidate-note"><p>候选请求编号：<code>{creation.pending.id}</code>。回执未确认时先查原记录，关闭后也可在候选列表找回。</p><button type="button" className="button secondary small" disabled={creation.busy || creation.connectionChanged} onClick={() => void creation.find()}>读取原候选</button></div>}</>;
}
