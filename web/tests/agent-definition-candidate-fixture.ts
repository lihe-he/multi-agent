import { createHash } from 'node:crypto';
import type { Route as InterceptedRoute } from '@playwright/test';
import type { AgentDefinition } from '../src/types';
import type { CandidateContent, DefinitionCandidate, DefinitionTrial, DefinitionTrialPreview, TrialSample } from '../src/agent-definition-candidates';

export const candidateTime = '2026-12-05T01:00:00Z';
const digest = (value: unknown) => createHash('sha256').update(JSON.stringify(value)).digest('hex');
const clone = <T>(value: T): T => JSON.parse(JSON.stringify(value));
const legacySupported = new Set(['read', 'search', 'write']);
const currentSupported = new Set(['read', 'search', 'write', 'verify']);
type FixtureRoute = { id: string; name: string; engine: string; model: string; version: number; enabled: boolean };
type CandidateRequest = { requestId: string; definitionId: string; expectedBaseVersion: number; source: string; definition?: CandidateContent; markdown?: string; projectId?: string; routeId?: string; sourceVersion?: number };

export function candidateContent(definition: AgentDefinition): CandidateContent {
  return { name: definition.name, role: definition.role, instructions: definition.instructions, capabilities: [...definition.capabilities], scope: [...definition.scope],
    maxCalls: definition.maxCalls, enabled: definition.enabled, projectId: definition.projectId || '', routeId: definition.routeId || '' };
}

// Browser protocol fixtures verify user actions and response recovery; Core execution is tested separately.
export function createCandidateProtocol(options: {
  definitions: () => AgentDefinition[];
  route: FixtureRoute;
  protocolVersion?: 1 | 2;
  samples?: TrialSample[];
  contentForRequest?: (body: CandidateRequest) => CandidateContent;
  beforeCreate?: () => void;
}) {
  const candidates = new Map<string, DefinitionCandidate>(), trials = new Map<string, DefinitionTrial>();
  const candidatePosts: CandidateRequest[] = [], previewPosts: any[] = [], trialPosts: any[] = [], publicationPosts: any[] = [], cancellationPosts: string[] = [];
  const candidateReads: string[] = [], trialQueries: string[] = [], candidatePages: number[] = [];
  const samples = options.samples || [];
  const control = {
    loseCreateOnce: false, holdCreate: false, releaseCreate: null as (() => void) | null, conflictCreateOnce: false,
    invalidCandidate: '' as '' | 'id' | 'base' | 'partial' | 'capabilities' | 'content', invalidPage: false, failCandidateReadOnce: false,
    holdPreview: false, releasePreview: null as (() => void) | null, previewFinished: 0, previewRevision: 1,
    invalidPreview: '' as '' | 'inputs' | 'version' | 'contract' | 'context' | 'permissions',
    loseStartOnce: false, holdStart: false, releaseStart: null as (() => void) | null, conflictStartOnce: false,
    trialState: 'SUCCEEDED' as DefinitionTrial['state'], coveredCapabilities: null as string[] | null, cancelable: false,
    publicationBlocked: '', invalidTrial: '' as '' | 'source' | 'evidence' | 'requests' | 'cancelable',
    losePublicationOnce: false, holdPublication: false, releasePublication: null as (() => void) | null, conflictPublicationOnce: false,
    invalidPublication: '' as '' | 'id' | 'version' | 'partial' | 'content',
  };

  function buildCandidate(body: CandidateRequest): DefinitionCandidate {
    let definition = body.definition;
    if (options.contentForRequest) definition = options.contentForRequest(body);
    if (!definition) throw new Error('The fixture requires concrete candidate content');
    const content = clone(definition); content.capabilities.sort();
    return { id: body.requestId, requestId: body.requestId, definitionId: body.definitionId, expectedBaseVersion: body.expectedBaseVersion,
      ...(options.protocolVersion === 2 ? { protocolVersion: 2 as const } : {}),
      source: body.source as DefinitionCandidate['source'], ...(body.sourceVersion ? { sourceVersion: body.sourceVersion } : {}), definition: content,
      digest: digest({ definition: content, source: body.source, sourceVersion: body.sourceVersion, base: body.expectedBaseVersion }), state: 'DRAFT', sequence: candidates.size + 1,
      declaredCapabilities: content.capabilities, unsupportedCapabilities: content.capabilities.filter(value => !(options.protocolVersion === 2 ? currentSupported : legacySupported).has(value)), createdAt: candidateTime };
  }

  function buildPreview(candidate: DefinitionCandidate, taskId: string, body: any): DefinitionTrialPreview {
    const inputs: DefinitionTrialPreview['inputs'] = { goal: '在独立副本核查原样例目标 <script>literal goal</script>',
      contract: { id: 'sample-contract', version: 2, confirmed: true, scope: [options.protocolVersion === 2 ? '**' : 'src/**'], acceptance: ['原样例文件与证据保持原值。'], commands: ['node verify.mjs'], permissions: ['read', 'search', 'write', 'verify'] },
      context: [{ id: 'project-rules', kind: 'RULE', content: '保留项目注释 <script>literal rule</script>', source: 'AGENTS.md', version: 'rule-v1' }],
      baseline: 'c'.repeat(40), version: 'a'.repeat(64), workspace: 'fixture-isolated-source', workspaceSelection: null };
    return { ...(options.protocolVersion === 2 ? { protocolVersion: 2 as const } : {}), candidateId: candidate.id, candidateDigest: candidate.digest, definitionId: candidate.definitionId, expectedBaseVersion: candidate.expectedBaseVersion, taskId,
      inputs, inputDigest: digest(inputs), inputVersion: inputs.version, authorizationDigest: digest(`authorization-${control.previewRevision}`),
      previewDigest: digest({ revision: control.previewRevision, inputs, body }), route: clone(options.route) as DefinitionTrialPreview['route'],
      permissions: { capabilities: body.permissions, readScopeLayers: [['**'], candidate.definition.scope, body.scope], writeScopeLayers: [[options.protocolVersion === 2 ? '**' : 'src/**'], candidate.definition.scope, body.scope] },
      maxCalls: body.maxCalls, declaredCapabilities: candidate.declaredCapabilities, unsupportedCapabilities: candidate.unsupportedCapabilities,
      budget: { maxCalls: 24, usedCalls: 5, reserveCalls: 4, usedDevelopmentCalls: 3, usedReservedCalls: 2 }, coverageNote: options.protocolVersion === 2
        ? '仅完整成功的原工具与命令回执证明能力，委派和 MCP 保持未覆盖。' : '仅实际文件工具回执证明能力，验证命令、委派和 MCP 保持未覆盖。' };
  }

  function buildTrial(candidate: DefinitionCandidate, taskId: string, body: any): DefinitionTrial {
    const preview = buildPreview(candidate, taskId, { candidateId: body.candidateId, permissions: body.permissions, scope: body.scope, maxCalls: body.maxCalls });
    const id = `trial-${trials.size + 1}`, ended = !['QUEUED', 'RUNNING'].includes(control.trialState), successful = control.trialState === 'SUCCEEDED';
    const covered = control.coveredCapabilities || [...body.permissions].sort();
    const publishable = successful && !control.cancelable && !control.publicationBlocked && !candidate.unsupportedCapabilities.length && candidate.declaredCapabilities.every(value => covered.includes(value));
    const evidenceId = `evidence-${id}`, agentRunId = `run-${id}`;
    return { ...preview, id, requestId: body.requestId, state: control.trialState, createdAt: candidateTime,
      routeSnapshot: preview.route, budgetBefore: preview.budget, budgetAfter: { ...preview.budget, usedCalls: 8 }, taskExecutionId: `execution-${id}`, dispatchActionId: `dispatch-${id}`,
      coveredCapabilities: successful ? covered : [], cancelable: control.cancelable || !ended, publishable: !!publishable,
      publishBlockedReason: publishable ? '' : control.publicationBlocked || '试运行能力或根执行尚未完整收尾',
      ...(ended ? { endedAt: candidateTime } : {}),
      ...(successful ? { sourceDigest: digest(`source-${id}`), agentRunId, evidenceId,
        evidence: { id: evidenceId, agentRunId, agentDefinitionTrialId: id, candidateDigest: candidate.digest, inputVersion: preview.inputVersion, output: '原始试运行证据 <script>literal data</script>', changedPaths: body.permissions.includes('write') ? ['src/output.txt'] : [], version: 'b'.repeat(64), workerId: 'fixture-worker', workerLeaseId: 'fixture-lease', operationId: 'fixture-operation' },
        requests: [{ id: `request-${id}`, state: 'SUCCEEDED', createdAt: candidateTime, endedAt: candidateTime, taskId, agentRunId, agentDefinitionTrialId: id, candidateId: candidate.id, candidateDigest: candidate.digest, usage: { inputTokens: 12, outputTokens: 6 } }] } : {}),
    };
  }

  function visibleTrial(trial: DefinitionTrial) {
    const value = clone(trial);
    if (control.invalidTrial === 'source') value.candidateDigest = 'f'.repeat(64);
    if (control.invalidTrial === 'evidence') value.evidence = { ...value.evidence, output: { invalid: true } } as unknown as DefinitionTrial['evidence'];
    if (control.invalidTrial === 'requests' && value.requests?.[0]) value.requests[0].candidateId = 'different-candidate';
    if (control.invalidTrial === 'cancelable') value.cancelable = 'true' as unknown as boolean;
    return value;
  }

  async function handle(intercepted: InterceptedRoute): Promise<boolean> {
    const request = intercepted.request(), url = new URL(request.url()), path = url.pathname;
    const send = async (json: unknown, status = 200) => { await intercepted.fulfill({ status, json }); return true; };
    if (path === '/api/agent-definition-candidates' && request.method() === 'POST') {
      const body = request.postDataJSON() as CandidateRequest; candidatePosts.push(body);
      if (control.holdCreate) { control.holdCreate = false; await new Promise<void>(resolve => { control.releaseCreate = resolve; }); }
      options.beforeCreate?.();
      if (control.conflictCreateOnce) { control.conflictCreateOnce = false; return send({ message: 'Agent 定义已变化，请刷新后编辑' }, 409); }
      const current = options.definitions().find(value => value.id === body.definitionId);
      if ((current?.version || 0) !== body.expectedBaseVersion) return send({ message: 'Agent 定义已变化，请刷新后编辑' }, 409);
      const candidate = buildCandidate(body); candidates.set(candidate.id, candidate);
      if (control.loseCreateOnce) { control.loseCreateOnce = false; await intercepted.abort('connectionreset'); return true; }
      const value: any = clone(candidate);
      if (control.invalidCandidate === 'id') value.id = 'wrong-candidate';
      if (control.invalidCandidate === 'base') value.expectedBaseVersion++;
      if (control.invalidCandidate === 'partial') delete value.definition.routeId;
      if (control.invalidCandidate === 'capabilities') value.declaredCapabilities = ['read'];
      if (control.invalidCandidate === 'content') value.definition.instructions = '合法但不属于提交的内容';
      return send(value);
    }
    if (path === '/api/agent-definition-candidates') {
      const before = Number(url.searchParams.get('before') || 0), limit = Number(url.searchParams.get('limit') || 15); candidatePages.push(before);
      const values = [...candidates.values()].filter(value => !before || value.sequence < before).sort((left, right) => right.sequence - left.sequence), page = values.slice(0, limit);
      return send(control.invalidPage ? { candidates: null } : { candidates: page, hasMore: values.length > page.length, next: values.length > page.length ? page.at(-1)!.sequence : 0 });
    }
    const candidateMatch = path.match(/^\/api\/agent-definition-candidates\/([^/]+)(?:\/(samples|trials|publish))?$/);
    if (candidateMatch) {
      const candidate = candidates.get(decodeURIComponent(candidateMatch[1]));
      if (!candidate) return send({ message: '原候选尚未找到' }, 404);
      if (!candidateMatch[2]) { candidateReads.push(candidate.id); if (control.failCandidateReadOnce) { control.failCandidateReadOnce = false; return send({ message: '临时读取失败' }, 503); } return send(candidate); }
      if (candidateMatch[2] === 'samples') return send({ tasks: samples });
      if (candidateMatch[2] === 'trials') return send({ trials: [...trials.values()].filter(value => value.candidateId === candidate.id).map(value => clone(value)) });
      const body = request.postDataJSON(); publicationPosts.push(body);
      if (control.holdPublication) { control.holdPublication = false; await new Promise<void>(resolve => { control.releasePublication = resolve; }); }
      if (control.conflictPublicationOnce) { control.conflictPublicationOnce = false; return send({ message: '职责基准已变化，请重新创建候选' }, 409); }
      if (candidate.state === 'PUBLISHED') return send(candidate.publicationReceipt);
      const trial = trials.get(body.trialId), current = options.definitions().find(value => value.id === candidate.definitionId);
      if (!trial?.publishable || (current?.version || 0) !== candidate.expectedBaseVersion) return send({ message: '职责或试运行已变化' }, 409);
      const published = { ...clone(candidate.definition), id: candidate.definitionId, version: candidate.expectedBaseVersion + 1 };
      if (current) Object.assign(current, published); else options.definitions().push(published);
      const receipt = { candidateId: candidate.id, trialId: trial.id, definition: published };
      candidate.state = 'PUBLISHED'; candidate.publicationRequestId = body.requestId; candidate.publicationReceipt = clone(receipt);
      if (control.losePublicationOnce) { control.losePublicationOnce = false; await intercepted.abort('connectionreset'); return true; }
      const value: any = clone(receipt);
      if (control.invalidPublication === 'id') value.definition.id = 'wrong-definition';
      if (control.invalidPublication === 'version') value.definition.version = 999;
      if (control.invalidPublication === 'partial') delete value.definition.routeId;
      if (control.invalidPublication === 'content') value.definition.instructions = 'different content';
      return send(value);
    }
    const taskMatch = path.match(/^\/api\/tasks\/([^/]+)\/agent-definition-trials(?:\/(preview))?$/);
    if (taskMatch) {
      const taskId = decodeURIComponent(taskMatch[1]);
      if (request.method() === 'GET') {
        trialQueries.push(url.search); const requestId = url.searchParams.get('requestId');
        return send({ trials: [...trials.values()].filter(value => value.taskId === taskId && (!requestId || value.requestId === requestId)) });
      }
      const body = request.postDataJSON(), candidate = candidates.get(body.candidateId);
      if (!candidate) return send({ message: '候选不存在' }, 404);
      if (candidate.protocolVersion === 2 && body.permissions.includes('verify')
          && (!body.permissions.includes('write') || candidate.definition.scope.join(',') !== '**' || body.scope.join(',') !== '**')) {
        return send({ message: '验证命令需要修改能力与完整文件范围' }, 403);
      }
      if (taskMatch[2]) {
        previewPosts.push(body);
        const preview = buildPreview(candidate, taskId, body), response: any = clone(preview);
        if (control.invalidPreview === 'inputs') delete response.inputs;
        if (control.invalidPreview === 'version') response.inputs.version = 'd'.repeat(64);
        if (control.invalidPreview === 'contract') response.inputs.contract.confirmed = false;
        if (control.invalidPreview === 'context') response.inputs.context[0].content = { invalid: true };
        if (control.invalidPreview === 'permissions') response.inputs.contract.permissions = ['verify'];
        if (control.holdPreview) { control.holdPreview = false; await new Promise<void>(resolve => { control.releasePreview = resolve; }); }
        try { await send(response); } catch { /* A refreshed dialog can abort this preview. */ }
        control.previewFinished++; return true;
      }
      trialPosts.push(body);
      if (control.holdStart) { control.holdStart = false; await new Promise<void>(resolve => { control.releaseStart = resolve; }); }
      if (control.conflictStartOnce) { control.conflictStartOnce = false; return send({ message: '预览已变化，请重新核对' }, 409); }
      const trial = buildTrial(candidate, taskId, body); trials.set(trial.id, trial);
      if (control.loseStartOnce) { control.loseStartOnce = false; await intercepted.abort('connectionreset'); return true; }
      return send(trial);
    }
    const trialMatch = path.match(/^\/api\/agent-definition-trials\/([^/]+)(?:\/(cancel))?$/);
    if (trialMatch) {
      const trial = trials.get(decodeURIComponent(trialMatch[1]));
      if (!trial) return send({ message: '试运行不存在' }, 404);
      if (trialMatch[2]) { cancellationPosts.push(trial.id); trial.state = 'CANCELLED'; trial.cancelable = false; trial.publishable = false; return send({ trial, taskState: 'CANCELLED' }); }
      return send(visibleTrial(trial));
    }
    return false;
  }
  return { handle, buildCandidate, buildTrial, candidates, trials, candidatePosts, previewPosts, trialPosts, publicationPosts, cancellationPosts,
    candidateReads, trialQueries, candidatePages, samples, control };
}
