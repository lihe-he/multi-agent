import type { AgentDefinition, AgentPermission, Route } from './types';

export const definitionCapabilityNames: Record<string, string> = { read: '读取', search: '检索', write: '修改', verify: '验证命令', delegate: '继续委派', mcp: '已确认的 MCP' };
export type CandidateContent = Pick<AgentDefinition, 'name' | 'role' | 'instructions' | 'capabilities' | 'scope' | 'maxCalls' | 'enabled'> & { projectId: string; routeId: string };
export type CandidateInput = { definitionId: string; expectedBaseVersion: number } & (
  { source: 'EDIT'; definition: CandidateContent } | { source: 'MARKDOWN'; markdown: string; projectId: string; routeId: string } | { source: 'ROLLBACK'; sourceVersion: number }
);
export interface DefinitionCandidate {
  id: string; requestId: string; definitionId: string; expectedBaseVersion: number; source: 'EDIT' | 'MARKDOWN' | 'ROLLBACK'; sourceVersion?: number;
  protocolVersion?: 1 | 2 | 3;
  definition: CandidateContent; digest: string; state: 'DRAFT' | 'PUBLISHED'; declaredCapabilities: string[]; unsupportedCapabilities: string[]; sequence: number; createdAt: string;
  publicationRequestId?: string; publicationReceipt?: { candidateId: string; trialId: string; definition: AgentDefinition };
}
export type CandidatePage = { candidates: DefinitionCandidate[]; hasMore: boolean; next: number };
export type TrialBudget = Record<string, unknown>;
export type TrialSample = { id: string; title: string; state: string; projectId: string; version: string; routeName: string; budget: TrialBudget };
export interface TrialSubtaskWaitReceipt {
  requestId: string; toolCallId: string; agentState: string; resultVersion: string; evidenceId: string; createdAt: string;
}
export interface TrialSubtask {
  id: string; taskId: string; agentRunId: string; parentRunId: string; agentDefinitionTrialId: string; candidateId: string; candidateDigest: string;
  requestId: string; toolCallId: string; title: string; goal: string; definitionId: string; definitionVersion: number; role: string; depth: number;
  state: string; reason?: string; routeId: string; routeVersion: number; engine: string; model: string; maxCalls: number;
  permissions: AgentPermission; dependsOn?: string[]; inputVersion?: string; resultVersion?: string; evidenceId?: string;
  integrationState: string; integrationVersion?: string; integrations?: Record<string, unknown>[];
  waitReceipts?: TrialSubtaskWaitReceipt[]; createdAt: string; endedAt?: string;
  evidence?: DefinitionTrial['evidence']; requests?: DefinitionTrial['requests'];
  [key: string]: unknown;
}
export type DefinitionTrialInputs = {
  goal: string; contract: { version: number; confirmed: boolean; scope: string[]; acceptance: string[]; commands: string[]; permissions: string[]; [key: string]: unknown };
  version: string; baseline: string; workspace: string; context?: Record<string, unknown>[] | null; workspaceSelection?: Record<string, unknown> | null;
};
export interface DefinitionTrialPreview {
  protocolVersion?: 1 | 2 | 3;
  rootAuthorizedCapabilities?: string[];
  candidateId: string; candidateDigest: string; definitionId: string; expectedBaseVersion: number; taskId: string;
  inputs: DefinitionTrialInputs; inputDigest: string; inputVersion: string; authorizationDigest: string; previewDigest: string; route: Route & { version: number };
  permissions: AgentPermission; maxCalls: number; declaredCapabilities: string[]; unsupportedCapabilities: string[]; budget: TrialBudget; coverageNote: string;
}
export interface DefinitionTrial {
  protocolVersion?: 1 | 2 | 3;
  rootAuthorizedCapabilities?: string[];
  collaborationSpawnedBefore?: number;
  collaborationSpawnedAfter?: number;
  id: string; requestId: string; candidateId: string; candidateDigest: string; definitionId: string; expectedBaseVersion: number; taskId: string;
  state: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'UNKNOWN' | 'CANCELLED' | 'PAUSED' | 'BUDGET_EXHAUSTED' | 'WAITING_INPUT';
  maxCalls: number; permissions: AgentPermission; declaredCapabilities: string[]; coveredCapabilities: string[]; unsupportedCapabilities: string[];
  inputDigest: string; inputVersion: string; authorizationDigest: string; previewDigest: string; routeSnapshot: Route; budgetBefore: TrialBudget; budgetAfter?: TrialBudget;
  taskExecutionId: string; dispatchActionId: string; agentRunId?: string; evidenceId?: string; sourceDigest?: string; reason?: string; createdAt: string; endedAt?: string;
  publishable?: boolean; publishBlockedReason?: string; cancelable?: boolean;
  evidence?: { id?: string; status?: string; kind?: string; output?: string; taskId?: string; subtaskId?: string; agentRunId?: string;
    agentDefinitionTrialId?: string; candidateId?: string; candidateDigest?: string; inputVersion?: string; changedPaths?: string[];
    version?: string; workerId?: string; workerLeaseId?: string; operationId?: string; [key: string]: unknown };
  requests?: { id: string; state: string; requestKind?: string; sequence?: number; usage?: Record<string, unknown>; [key: string]: unknown }[];
  subtasks?: TrialSubtask[];
}
export const candidatePath = (id: string) => `/agent-definition-candidates/${encodeURIComponent(id)}`;
export const trialPath = (id: string) => `/agent-definition-trials/${encodeURIComponent(id)}`;
export const isRecord = (value: unknown): value is Record<string, unknown> => !!value && typeof value === 'object' && !Array.isArray(value);
export const isTextList = (value: unknown): value is string[] => Array.isArray(value) && value.every(item => typeof item === 'string' && !!item.trim());
const integer = (value: unknown, minimum = 0) => typeof value === 'number' && Number.isSafeInteger(value) && value >= minimum;
const text = (value: unknown) => typeof value === 'string' && !!value.trim();
const digest = (value: unknown) => typeof value === 'string' && /^[a-f0-9]{64}$/.test(value);
const uuid = (value: unknown) => typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value);
const sameValues = (left: string[], right: string[]) => left.length === right.length && left.every((item, index) => item === right[index]);
const legacySupportedCapabilities = new Set(['read', 'search', 'write']);
const v2SupportedCapabilities = new Set(['read', 'search', 'write', 'verify']);
const currentSupportedCapabilities = new Set(['read', 'search', 'write', 'verify', 'delegate']);
const settledSubtaskStates = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'PAUSED', 'WAITING_INPUT', 'BUDGET_EXHAUSTED']);
export const trialSupportedCapabilities = (candidate: DefinitionCandidate) => candidate.protocolVersion === 3
  ? currentSupportedCapabilities : candidate.protocolVersion === 2 ? v2SupportedCapabilities : legacySupportedCapabilities;
const trialProtocolMatches = (version: unknown, candidate: DefinitionCandidate) => candidate.protocolVersion === 3
  ? version === 3 : candidate.protocolVersion === 2 ? version === 2 : version === undefined || version === 1;

export function rejectedDefinitionRequest(failure: unknown) {
  return isRecord(failure) && typeof failure.status === 'number' && [400, 401, 403, 404, 409, 422].includes(failure.status);
}

function requireContent(value: unknown): asserts value is CandidateContent {
  if (!isRecord(value) || !text(value.name) || !text(value.role) || !text(value.instructions) || !isTextList(value.capabilities)
      || value.capabilities.some(capability => !Object.hasOwn(definitionCapabilityNames, capability)) || !isTextList(value.scope) || !value.scope.length
      || !integer(value.maxCalls, 1) || (value.maxCalls as number) > 1000 || typeof value.projectId !== 'string' || typeof value.routeId !== 'string' || typeof value.enabled !== 'boolean') {
    throw new Error('候选职责内容不完整，请重新读取原记录。');
  }
}

export function sameCandidateContent(actual: CandidateContent, expected: CandidateContent) {
  requireContent(expected);
  const trimmed = (value: string) => value.replace(/^[\x00-\x20]+|[\x00-\x20]+$/g, '');
  return actual.name === trimmed(expected.name) && actual.role === trimmed(expected.role) && actual.instructions === trimmed(expected.instructions)
    && actual.projectId === expected.projectId && actual.routeId === expected.routeId && actual.enabled === expected.enabled && actual.maxCalls === expected.maxCalls
    && sameValues(actual.capabilities, [...new Set(expected.capabilities)].sort())
    && sameValues(actual.scope, [...new Set(expected.scope.map(value => value.replaceAll('\\', '/')))]);
}

export function requireCandidate(value: unknown): DefinitionCandidate {
  if (!isRecord(value) || !uuid(value.id) || value.id !== value.requestId || !text(value.definitionId) || !integer(value.expectedBaseVersion)
      || !['EDIT', 'MARKDOWN', 'ROLLBACK'].includes(String(value.source)) || !['DRAFT', 'PUBLISHED'].includes(String(value.state))
      || !digest(value.digest) || !integer(value.sequence, 1) || !text(value.createdAt) || !isTextList(value.declaredCapabilities) || !isTextList(value.unsupportedCapabilities)
      || value.protocolVersion !== undefined && value.protocolVersion !== 1 && value.protocolVersion !== 2 && value.protocolVersion !== 3) {
    throw new Error('候选回执无效，请重新读取原记录。');
  }
  requireContent(value.definition);
  if (!sameValues(value.declaredCapabilities as string[], value.definition.capabilities)
      || !sameValues(value.unsupportedCapabilities as string[], value.definition.capabilities.filter(capability => !trialSupportedCapabilities(value as unknown as DefinitionCandidate).has(capability)))
      || value.source === 'ROLLBACK' && (!integer(value.sourceVersion, 1) || (value.sourceVersion as number) >= (value.expectedBaseVersion as number))) {
    throw new Error('候选能力或历史来源与职责内容不一致。');
  }
  if (value.state === 'PUBLISHED') {
    if (!isRecord(value.publicationReceipt) || value.publicationReceipt.candidateId !== value.id || !text(value.publicationReceipt.trialId)) throw new Error('候选发布来源不完整，请重新读取。');
    const published = requirePublishedDefinition(value.publicationReceipt.definition);
    if (published.id !== value.definitionId || published.version !== (value.expectedBaseVersion as number) + 1) throw new Error('已发布职责与候选不一致。');
    requirePublishedCandidate(published, value as unknown as DefinitionCandidate);
  }
  return value as unknown as DefinitionCandidate;
}

export function requireCandidatePage(value: unknown, before = 0): CandidatePage {
  if (!isRecord(value) || !Array.isArray(value.candidates) || value.candidates.length > 15 || typeof value.hasMore !== 'boolean' || !integer(value.next)) throw new Error('候选列表回执无效。');
  let previous = before || Number.MAX_SAFE_INTEGER;
  const ids = new Set<string>();
  for (const entry of value.candidates) {
    const candidate = requireCandidate(entry);
    if (candidate.sequence >= previous || ids.has(candidate.id)) throw new Error('候选列表次序或编号无效。');
    previous = candidate.sequence; ids.add(candidate.id);
  }
  if (value.hasMore && (!value.candidates.length || value.next !== value.candidates.at(-1)?.sequence) || !value.hasMore && value.next !== 0) throw new Error('候选分页游标无效。');
  return value as CandidatePage;
}

export function requirePublishedDefinition(value: unknown): AgentDefinition {
  if (!isRecord(value) || !text(value.id) || !integer(value.version, 1)) throw new Error('正式职责回执不完整。');
  requireContent(value);
  return value as unknown as AgentDefinition;
}

export function requirePublishedCandidate(value: unknown, candidate: Pick<DefinitionCandidate, 'definitionId' | 'expectedBaseVersion' | 'definition'>): AgentDefinition {
  const definition = requirePublishedDefinition(value);
  if (definition.id !== candidate.definitionId || definition.version !== candidate.expectedBaseVersion + 1
      || ['name', 'role', 'instructions', 'projectId', 'routeId', 'maxCalls', 'enabled'].some(key => definition[key as keyof CandidateContent] !== candidate.definition[key as keyof CandidateContent])
      || !sameValues(definition.capabilities, candidate.definition.capabilities) || !sameValues(definition.scope, candidate.definition.scope)) {
    throw new Error('正式职责内容或版本与原候选不一致。');
  }
  return definition;
}

export function requireTrialSamples(value: unknown): TrialSample[] {
  if (!isRecord(value) || !Array.isArray(value.tasks) || value.tasks.length > 30) throw new Error('样例列表回执无效。');
  const ids = new Set<string>();
  for (const sample of value.tasks) {
    if (!isRecord(sample) || !text(sample.id) || !text(sample.title) || !text(sample.state) || !text(sample.projectId)
        || !digest(sample.version) || !text(sample.routeName) || !isRecord(sample.budget) || ids.has(sample.id as string)) throw new Error('样例列表回执无效。');
    ids.add(sample.id as string);
  }
  return value.tasks as TrialSample[];
}

function requirePermissions(value: unknown): asserts value is AgentPermission {
  if (!isRecord(value) || !isTextList(value.capabilities) || !Array.isArray(value.readScopeLayers) || !value.readScopeLayers.every(isTextList)
      || !Array.isArray(value.writeScopeLayers) || !value.writeScopeLayers.every(isTextList)) throw new Error('实际权限回执不完整。');
}

function requireTrialCapabilities(value: DefinitionTrialPreview | DefinitionTrial, candidate: DefinitionCandidate) {
  if (!trialProtocolMatches(value.protocolVersion, candidate) || !sameValues(value.declaredCapabilities, candidate.declaredCapabilities) || !sameValues(value.unsupportedCapabilities, candidate.unsupportedCapabilities)
      || !value.permissions.capabilities.includes('read') || value.permissions.capabilities.some(capability => !trialSupportedCapabilities(candidate).has(capability) || !candidate.declaredCapabilities.includes(capability))
      || value.maxCalls > candidate.definition.maxCalls) throw new Error('试运行能力或调用上限与原候选不一致。');
}

function validRoute(value: unknown) {
  return isRecord(value) && value.engine === 'API' && text(value.id) && integer(value.version, 1) && text(value.name) && text(value.model);
}

function optionalStrings(value: Record<string, unknown>, keys: string[]) {
  return keys.every(key => value[key] === undefined || typeof value[key] === 'string');
}

function validEvidence(value: unknown) {
  return value === undefined || isRecord(value) && optionalStrings(value, ['output', 'version', 'workerId', 'workerLeaseId', 'operationId'])
    && (value.changedPaths === undefined || isTextList(value.changedPaths));
}

function validRequests(value: unknown) {
  return value === undefined || Array.isArray(value) && value.every(item => isRecord(item) && text(item.id) && text(item.state)
    && optionalStrings(item, ['requestKind']) && (item.usage === undefined || isRecord(item.usage)));
}

function validWaitReceipts(value: unknown) {
  return value === undefined || Array.isArray(value) && value.every(item => isRecord(item) && text(item.requestId)
    && text(item.toolCallId) && text(item.agentState) && typeof item.resultVersion === 'string'
    && typeof item.evidenceId === 'string' && text(item.createdAt));
}

function validSubtasks(value: unknown, trial: Record<string, unknown>, candidate: DefinitionCandidate) {
  if (value === undefined) return true;
  if (candidate.protocolVersion !== 3 || !Array.isArray(value)) return false;
  return value.every(item => {
    if (!isRecord(item) || !text(item.id) || item.taskId !== trial.taskId || !text(item.agentRunId) || item.parentRunId !== trial.agentRunId
        || item.agentDefinitionTrialId !== trial.id || item.candidateId !== candidate.id || item.candidateDigest !== candidate.digest
        || !text(item.requestId) || !text(item.toolCallId) || !text(item.title) || !text(item.goal)
        || !text(item.definitionId) || !integer(item.definitionVersion, 1) || !text(item.role) || item.depth !== 1
        || !text(item.state) || !text(item.routeId) || !integer(item.routeVersion, 1) || item.engine !== 'API' || !text(item.model)
        || !integer(item.maxCalls, 1) || !text(item.integrationState) || !text(item.createdAt)
        || !optionalStrings(item, ['reason', 'inputVersion', 'resultVersion', 'evidenceId', 'integrationVersion', 'endedAt'])
        || item.dependsOn !== undefined && !isTextList(item.dependsOn)
        || !validWaitReceipts(item.waitReceipts) || !validEvidence(item.evidence) || !validRequests(item.requests)) return false;
    if (Array.isArray(item.requests) && item.requests.some(request => !isRecord(request)
        || !trialActorSourceMatches(request, trial, candidate, item.agentRunId as string))) return false;
    if (isRecord(item.evidence) && (item.evidence.taskId !== undefined && item.evidence.taskId !== trial.taskId
        || item.evidence.agentRunId !== item.agentRunId || item.evidence.agentDefinitionTrialId !== trial.id
        || item.evidence.candidateId !== candidate.id || item.evidence.candidateDigest !== candidate.digest
        || item.evidence.id !== item.evidenceId || item.evidence.version !== item.resultVersion)) return false;
    if (!validSucceededSubtaskEvidence(item, trial, candidate)) return false;
    const parentRequests = Array.isArray(trial.requests) ? trial.requests.filter(isRecord) : [];
    const delegation = parentRequests.find(request => request.id === item.requestId && request.state === 'SUCCEEDED'
      && hasToolCall(request, item.toolCallId as string, 'delegate_agent'));
    if (Array.isArray(item.waitReceipts) && item.waitReceipts.some(receipt => {
      if (!isRecord(receipt) || !delegation || !integer(delegation.sequence, 1)) return true;
      const waiting = parentRequests.find(request => request.id === receipt.requestId && request.state === 'SUCCEEDED');
      return !waiting || !integer(waiting.sequence, 1) || (waiting.sequence as number) <= (delegation.sequence as number)
        || !hasToolCall(waiting, receipt.toolCallId as string, 'wait_agent') || receipt.agentState !== item.state
        || receipt.resultVersion !== (item.resultVersion || '') || receipt.evidenceId !== (item.evidenceId || '');
    })) return false;
    try {
      requirePermissions(item.permissions);
      return !item.permissions.capabilities.includes('delegate') && !item.permissions.capabilities.includes('mcp');
    } catch {
      return false;
    }
  });
}

function validSucceededSubtaskEvidence(subtask: Record<string, unknown>, trial: Record<string, unknown>, candidate: DefinitionCandidate) {
  if (subtask.state !== 'SUCCEEDED') return true;
  const evidence = isRecord(subtask.evidence) ? subtask.evidence : undefined;
  const requests = Array.isArray(subtask.requests) ? subtask.requests : undefined;
  return !!evidence && text(subtask.evidenceId) && evidence.id === subtask.evidenceId
    && evidence.status === 'PASSED' && evidence.kind === 'SUBAGENT' && text(evidence.output)
    && evidence.taskId === trial.taskId && evidence.subtaskId === subtask.id
    && evidence.agentRunId === subtask.agentRunId && evidence.agentDefinitionTrialId === trial.id
    && evidence.candidateId === candidate.id && evidence.candidateDigest === candidate.digest
    && text(subtask.resultVersion) && evidence.version === subtask.resultVersion
    && !!requests && requests.length > 0 && requests.every(request => isRecord(request)
      && request.state === 'SUCCEEDED' && text(request.id) && request.taskId === trial.taskId
      && request.agentRunId === subtask.agentRunId && request.agentDefinitionTrialId === trial.id
      && request.candidateId === candidate.id && request.candidateDigest === candidate.digest);
}

function trialActorSourceMatches(value: Record<string, unknown>, trial: Record<string, unknown>, candidate: DefinitionCandidate, runId: string) {
  return value.taskId === trial.taskId && value.agentRunId === runId && value.agentDefinitionTrialId === trial.id
    && value.candidateDigest === candidate.digest && value.candidateId === candidate.id;
}

function hasToolCall(request: Record<string, unknown>, toolCallId: string, toolName: string) {
  return Array.isArray(request.toolCallSources) && request.toolCallSources.some(source => isRecord(source)
    && source.toolCallId === toolCallId && source.toolName === toolName);
}

function requireTrialInputs(value: unknown, inputVersion: unknown): asserts value is DefinitionTrialInputs {
  if (!isRecord(value) || !text(value.goal) || !digest(value.version) || value.version !== inputVersion || !text(value.baseline) || !text(value.workspace)
      || !isRecord(value.contract) || !integer(value.contract.version, 1) || value.contract.confirmed !== true
      || !isTextList(value.contract.scope) || !value.contract.scope.length || !isTextList(value.contract.acceptance) || !value.contract.acceptance.length
      || !isTextList(value.contract.commands) || !value.contract.commands.length || !isTextList(value.contract.permissions) || !value.contract.permissions.length
      || value.contract.permissions.some(capability => !Object.hasOwn(definitionCapabilityNames, capability))
      || value.context !== undefined && value.context !== null && (!Array.isArray(value.context) || value.context.some(item => !isRecord(item)
        || !optionalStrings(item, ['id', 'kind', 'content', 'source', 'sourcePath', 'sourceRef', 'baseline'])
        || item.version !== undefined && typeof item.version !== 'string' && typeof item.version !== 'number'))
      || value.workspaceSelection !== undefined && value.workspaceSelection !== null && (!isRecord(value.workspaceSelection)
        || !integer(value.workspaceSelection.version, 1) || !text(value.workspaceSelection.strategy))) {
    throw new Error('样例目标、原完成约定或输入版本不完整，请重新读取预览。');
  }
}

export function requireTrialPreview(value: unknown, candidate: DefinitionCandidate, taskId: string): DefinitionTrialPreview {
  if (!isRecord(value) || value.candidateId !== candidate.id || value.candidateDigest !== candidate.digest || value.definitionId !== candidate.definitionId
      || value.expectedBaseVersion !== candidate.expectedBaseVersion || value.taskId !== taskId || !digest(value.previewDigest) || !digest(value.inputDigest)
      || !digest(value.inputVersion) || !digest(value.authorizationDigest) || !validRoute(value.route) || !integer(value.maxCalls, 1) || !isTextList(value.declaredCapabilities)
      || !isTextList(value.unsupportedCapabilities) || !isRecord(value.budget) || typeof value.coverageNote !== 'string') throw new Error('试运行预览与当前候选或样例不一致。');
  requireTrialInputs(value.inputs, value.inputVersion);
  requirePermissions(value.permissions);
  requireTrialCapabilities(value as unknown as DefinitionTrialPreview, candidate);
  if (candidate.protocolVersion === 3) {
    if (!isTextList(value.rootAuthorizedCapabilities) || !value.rootAuthorizedCapabilities.length
        || value.rootAuthorizedCapabilities.some(capability => !Object.hasOwn(definitionCapabilityNames, capability))) {
      throw new Error('试运行预览缺少有效的根授权能力清单。');
    }
    if (value.permissions.capabilities.some(capability => !(value.rootAuthorizedCapabilities as string[]).includes(capability))) {
      throw new Error('实际试运行能力超出样例根任务授权。');
    }
    const contractCapabilities = (value.inputs as DefinitionTrialInputs).contract.permissions;
    const rootCapabilities = value.rootAuthorizedCapabilities.filter(capability => capability !== 'delegate');
    if (!sameValues(rootCapabilities.sort(), contractCapabilities.filter(capability => capability !== 'delegate').sort())
        || value.permissions.capabilities.some(capability => capability !== 'delegate' && !contractCapabilities.includes(capability))) {
      throw new Error('根授权能力与样例原完成约定不一致。');
    }
  } else if (value.rootAuthorizedCapabilities !== undefined
      || value.permissions.capabilities.some(capability => !(value.inputs as DefinitionTrialInputs).contract.permissions.includes(capability))) {
    throw new Error('实际试运行能力超出样例原完成约定。');
  }
  return value as unknown as DefinitionTrialPreview;
}

export function requireTrial(value: unknown, candidate: DefinitionCandidate): DefinitionTrial {
  if (!isRecord(value) || !text(value.id) || !uuid(value.requestId) || value.candidateId !== candidate.id || value.candidateDigest !== candidate.digest
      || value.definitionId !== candidate.definitionId || value.expectedBaseVersion !== candidate.expectedBaseVersion || !text(value.taskId)
      || !['QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'UNKNOWN', 'CANCELLED', 'PAUSED', 'BUDGET_EXHAUSTED', 'WAITING_INPUT'].includes(String(value.state))
      || !isTextList(value.declaredCapabilities) || !isTextList(value.coveredCapabilities) || !isTextList(value.unsupportedCapabilities)
      || !integer(value.maxCalls, 1) || !digest(value.inputVersion) || !digest(value.inputDigest) || !digest(value.authorizationDigest) || !digest(value.previewDigest)
      || !validRoute(value.routeSnapshot) || !isRecord(value.budgetBefore) || !text(value.taskExecutionId) || !text(value.dispatchActionId) || !text(value.createdAt)
      || value.publishable !== undefined && typeof value.publishable !== 'boolean'
      || value.cancelable !== undefined && typeof value.cancelable !== 'boolean'
      || value.sourceDigest !== undefined && !digest(value.sourceDigest)
      || value.rootAuthorizedCapabilities !== undefined && (candidate.protocolVersion !== 3 || !isTextList(value.rootAuthorizedCapabilities)
        || value.rootAuthorizedCapabilities.some(capability => !Object.hasOwn(definitionCapabilityNames, capability)))
      || value.collaborationSpawnedBefore !== undefined && (candidate.protocolVersion !== 3 || !integer(value.collaborationSpawnedBefore))
      || value.collaborationSpawnedAfter !== undefined && (candidate.protocolVersion !== 3 || !integer(value.collaborationSpawnedAfter))
      || !optionalStrings(value, ['reason', 'publishBlockedReason', 'agentRunId', 'evidenceId', 'endedAt'])
      || !validEvidence(value.evidence) || !validRequests(value.requests) || !validSubtasks(value.subtasks, value, candidate)) throw new Error('试运行回执缺少原候选或执行来源。');
  requirePermissions(value.permissions);
  requireTrialCapabilities(value as unknown as DefinitionTrial, candidate);
  if (candidate.protocolVersion === 3 && (!isTextList(value.rootAuthorizedCapabilities) || !value.rootAuthorizedCapabilities.length
      || value.permissions.capabilities.some(capability => !(value.rootAuthorizedCapabilities as string[]).includes(capability)))) {
    throw new Error('试运行能力缺少原根任务的授权。');
  }
  if (candidate.protocolVersion === 3) {
    const contractCapabilities = (value.inputs as DefinitionTrialInputs).contract.permissions;
    const rootCapabilities = (value.rootAuthorizedCapabilities as string[]).filter(capability => capability !== 'delegate').sort();
    const contractRootCapabilities = contractCapabilities.filter(capability => capability !== 'delegate').sort();
    if (!sameValues(rootCapabilities, contractRootCapabilities)
        || value.permissions.capabilities.some(capability => capability !== 'delegate' && !contractCapabilities.includes(capability))) {
      throw new Error('根授权能力与样例原完成约定不一致。');
    }
  }
  if ((value.coveredCapabilities as string[]).some(capability => !(value.permissions as AgentPermission).capabilities.includes(capability))) throw new Error('试运行覆盖超出实际授权。');
  if (value.publishable === true && (value.state !== 'SUCCEEDED' || !digest(value.sourceDigest) || !text(value.agentRunId) || !text(value.evidenceId)
      || !isRecord(value.evidence) || value.evidence.id !== value.evidenceId || value.evidence.agentRunId !== value.agentRunId
      || value.evidence.agentDefinitionTrialId !== value.id || value.evidence.candidateDigest !== candidate.digest || value.evidence.inputVersion !== value.inputVersion
      || value.evidence.candidateId !== candidate.id || value.evidence.status !== 'PASSED' || value.evidence.kind !== 'AGENT_DEFINITION_TRIAL'
      || !text(value.evidence.output)
      || !text(value.endedAt) || !Array.isArray(value.requests) || !value.requests.length || value.requests.some(request => !isRecord(request) || request.state !== 'SUCCEEDED'
        || !text(request.createdAt) || !text(request.endedAt) || request.taskId !== value.taskId
        || request.agentRunId !== value.agentRunId || request.agentDefinitionTrialId !== value.id || request.candidateId !== candidate.id || request.candidateDigest !== candidate.digest))) {
    throw new Error('可发布试运行缺少一致的原证据和请求来源。');
  }
  if (value.publishable === true && candidate.protocolVersion === 3 && (!Array.isArray(value.subtasks)
      || (value.subtasks as TrialSubtask[]).some(subtask => !settledSubtaskStates.has(subtask.state) || !text(subtask.endedAt)
        || !Array.isArray(subtask.requests) || subtask.requests.some(request => ['DISPATCHING', 'UNKNOWN'].includes(request.state))
        || !validSucceededSubtaskEvidence(subtask, value, candidate)))) {
    throw new Error('可发布试运行仍有未收尾的副任务或模型请求。');
  }
  if (value.publishable === true && (value.coveredCapabilities as string[]).includes('delegate')) {
    if (!Array.isArray(value.subtasks) || !integer(value.collaborationSpawnedBefore) || !integer(value.collaborationSpawnedAfter)
        || (value.collaborationSpawnedAfter as number) !== (value.collaborationSpawnedBefore as number) + value.subtasks.length) {
      throw new Error('可发布的委派试运行缺少一致的累计配额记录。');
    }
    const hasVerifiedDelegation = Array.isArray(value.subtasks) && (value.subtasks as TrialSubtask[]).some(subtask =>
      subtask.state === 'SUCCEEDED' && subtask.parentRunId === value.agentRunId && text(subtask.evidenceId)
        && isRecord(subtask.evidence) && subtask.evidence.status === 'PASSED' && subtask.evidence.kind === 'SUBAGENT'
        && text(subtask.evidence.output) && subtask.evidence.id === subtask.evidenceId && subtask.evidence.agentRunId === subtask.agentRunId
        && subtask.evidence.agentDefinitionTrialId === value.id && subtask.evidence.candidateId === candidate.id
        && subtask.evidence.candidateDigest === candidate.digest
        && Array.isArray(subtask.requests) && subtask.requests.length > 0
        && subtask.requests.every(req => isRecord(req) && req.state === 'SUCCEEDED' && req.agentRunId === subtask.agentRunId
          && req.taskId === value.taskId && req.agentDefinitionTrialId === value.id && req.candidateId === candidate.id
          && req.candidateDigest === candidate.digest)
        && Array.isArray(subtask.waitReceipts) && subtask.waitReceipts.length > 0
        && subtask.waitReceipts.every(receipt => receipt.agentState === 'SUCCEEDED' && receipt.evidenceId === subtask.evidenceId
          && receipt.resultVersion === subtask.resultVersion));
    if (!hasVerifiedDelegation) {
      throw new Error('可发布的委派试运行缺少已等待收尾的直接副任务证据。');
    }
  }
  return value as unknown as DefinitionTrial;
}
