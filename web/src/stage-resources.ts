import { api } from './api';
import type { ResourceLease } from './resource-diagnostics';

export const stageResourceScope = 'LOCAL_CORE_LOGICAL_RESERVATIONS' as const;
export const stageResourceLifetime = 'WORKFLOW_NODE_ATTEMPT' as const;
export const stageResourceExplanation = '仅协调本核心中使用同一编号的 Workflow 节点，不取得数据库、端口或操作系统锁，不提供凭据、外部访问权限或跨核心协调。';
export const stageResourceLifetimeExplanation = '每项占用一份容量，从节点尝试首次准备现场前，持续到输入准备、模型与工具调用、反思、结果核验和原执行收尾完成。结果未知时保留原预约，等待原任务核对。';

export interface StageResourceBinding {
  id: string; version: number; name: string; description: string; capacity: number;
  projectIds: string[]; scope: typeof stageResourceScope;
}
export interface StageResourceDefinition extends StageResourceBinding {
  enabled: boolean; createdAt: string; updatedAt: string;
}
export interface StageResourceRegistry {
  protocolVersion: 1; scope: typeof stageResourceScope; definitions: StageResourceDefinition[];
}
export interface StageResourceCreate {
  id: string; name: string; description: string; capacity: number; projectIds: string[];
}
export interface WorkflowResourceLease {
  protocolVersion: 1; scope: typeof stageResourceLifetime;
  id: string; workflowNodeAttemptId: string; taskId: string; taskExecutionId: string; dispatchActionId: string;
  agentRunId: string; workflowRunId: string; nodeId: string; snapshotDigest: string;
  bindings: StageResourceBinding[]; state: 'WAITING' | 'HELD' | 'UNKNOWN' | 'RELEASED';
  lease?: ResourceLease; createdAt: string; grantedAt?: string; releasedAt?: string; reason?: string; neverGranted?: boolean;
}

const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value);
const text = (value: unknown): value is string => typeof value === 'string' && !!value.trim();
const integer = (value: unknown, min: number, max = Number.MAX_SAFE_INTEGER): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= min && value <= max;
const timestamp = (value: unknown): value is string => text(value) && Number.isFinite(Date.parse(value));
export const stageResourceId = (value: unknown): value is string => typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value);
const ids = (value: unknown, max: number, uuid: boolean): value is string[] => Array.isArray(value) && value.length > 0 && value.length <= max
  && value.every(item => uuid ? stageResourceId(item) : text(item) && item === item.trim()) && new Set(value).size === value.length;
const bindingFields = (value: unknown): value is StageResourceBinding => object(value) && stageResourceId(value.id) && integer(value.version, 1)
  && text(value.name) && value.name.length <= 120 && typeof value.description === 'string' && value.description.length <= 2000
  && integer(value.capacity, 1, 64) && ids(value.projectIds, Number.MAX_SAFE_INTEGER, false) && value.scope === stageResourceScope;
const binding = (value: unknown): value is StageResourceBinding => bindingFields(value)
  && Object.keys(value).length === 7 && !Object.hasOwn(value, 'enabled');
const definition = (value: unknown): value is StageResourceDefinition => bindingFields(value) && object(value)
  && typeof value.enabled === 'boolean' && timestamp(value.createdAt) && timestamp(value.updatedAt);

export function requireStageResourceDefinition(value: unknown): StageResourceDefinition {
  if (!definition(value)) throw new Error('阶段资源回执无效，请重新核对本核心资源清单。');
  return value;
}

export function requireStageResourceRegistry(value: unknown, projectId = ''): StageResourceRegistry {
  if (!object(value) || value.protocolVersion !== 1 || value.scope !== stageResourceScope || !Array.isArray(value.definitions)
      || value.definitions.length > 64 || !value.definitions.every(definition)
      || new Set(value.definitions.map(item => item.id)).size !== value.definitions.length
      || (projectId && value.definitions.some(item => !item.projectIds.includes(projectId)))) {
    throw new Error('阶段资源清单的范围或内容无效，未作为本次核心资源展示。');
  }
  return value as unknown as StageResourceRegistry;
}

export function requireStageResourceBindings(value: unknown, declared: string[], projectId?: string): StageResourceBinding[] {
  if (!Array.isArray(declared) || declared.length > 16 || !declared.every(stageResourceId) || new Set(declared).size !== declared.length
      || !Array.isArray(value) || value.length !== declared.length || !value.every(binding)
      || new Set(value.map(item => item.id)).size !== value.length
      || value.some(item => !declared.includes(item.id) || (projectId && !item.projectIds.includes(projectId)))) {
    throw new Error('节点资源绑定与原声明或项目不一致，不能作为已固定预约展示。');
  }
  return value;
}

export function sameStageResourceCreate(value: StageResourceDefinition, expected: StageResourceCreate) {
  return value.id === expected.id && value.name === expected.name && value.description === expected.description && value.capacity === expected.capacity
    && value.projectIds.length === expected.projectIds.length && value.projectIds.every(id => expected.projectIds.includes(id));
}

export async function readStageResources(signal: AbortSignal, projectId = '') {
  const suffix = projectId ? `?projectId=${encodeURIComponent(projectId)}` : '';
  return requireStageResourceRegistry(await api<unknown>(`/stage-resources${suffix}`, { signal, cache: 'no-store' }), projectId);
}

export async function createStageResource(value: StageResourceCreate, signal: AbortSignal) {
  const result = requireStageResourceDefinition(await api<unknown>('/stage-resources', { method: 'POST', body: JSON.stringify(value), signal }));
  if (!sameStageResourceCreate(result, value) || result.version !== 1 || !result.enabled) throw new Error('创建回执与原编号或内容不一致，请按原编号核对，勿重复创建。');
  return result;
}

export async function setStageResourceEnabled(value: StageResourceDefinition, enabled: boolean, signal: AbortSignal) {
  const result = requireStageResourceDefinition(await api<unknown>(`/stage-resources/${encodeURIComponent(value.id)}/enabled`, {
    method: 'POST', body: JSON.stringify({ expectedVersion: value.version, enabled }), signal,
  }));
  if (!sameStageResourceCreate(result, value) || result.enabled !== enabled || result.version !== value.version + (value.enabled === enabled ? 0 : 1)) {
    throw new Error('启停回执与原资源版本不一致，请刷新清单核对。');
  }
  return result;
}

type AttemptSource = {
  id: string; taskId?: string; taskExecutionId?: string; dispatchActionId?: string; workflowRunId?: string; agentRunId: string;
  nodeId?: string; node: { id: string; resources?: string[] };
};

export function requireWorkflowResourceLeases(value: unknown, attempt: AttemptSource, taskId: string, runId: string, snapshotDigest?: string, projectId?: string): WorkflowResourceLease[] {
  if (!Array.isArray(value) || value.length > 1) throw new Error('原节点预约记录不是有界清单，未作为有效来源展示。');
  return value.map(entry => {
    if (!object(entry) || entry.protocolVersion !== 1 || entry.scope !== stageResourceLifetime || entry.id !== attempt.id || entry.workflowNodeAttemptId !== attempt.id || entry.taskId !== taskId
        || entry.workflowRunId !== runId || entry.agentRunId !== attempt.agentRunId || entry.nodeId !== attempt.node.id
        || !text(entry.taskExecutionId) || !text(entry.dispatchActionId) || !text(entry.snapshotDigest)
        || (attempt.taskId && entry.taskId !== attempt.taskId) || (attempt.workflowRunId && entry.workflowRunId !== attempt.workflowRunId)
        || (attempt.taskExecutionId && entry.taskExecutionId !== attempt.taskExecutionId) || (attempt.dispatchActionId && entry.dispatchActionId !== attempt.dispatchActionId)
        || (snapshotDigest && entry.snapshotDigest !== snapshotDigest) || !timestamp(entry.createdAt)
        || !['WAITING', 'HELD', 'UNKNOWN', 'RELEASED'].includes(String(entry.state))
        || (entry.reason !== undefined && typeof entry.reason !== 'string')
        || (entry.neverGranted !== undefined && typeof entry.neverGranted !== 'boolean')
        || (entry.grantedAt !== undefined && !timestamp(entry.grantedAt)) || (entry.releasedAt !== undefined && !timestamp(entry.releasedAt))) {
      throw new Error('节点预约记录与原任务、尝试或执行来源不一致，未作为有效来源展示。');
    }
    const resources = requireStageResourceBindings(entry.bindings, attempt.node.resources || [], projectId);
    if (!resources.length) throw new Error('节点预约缺少原固定资源绑定。');
    if (entry.lease !== undefined) {
      const lease = entry.lease;
      if (!object(lease) || !text(lease.leaseId) || !text(lease.requestId) || !integer(lease.sequence, 1) || !timestamp(lease.grantedAt)
          || !object(lease.owner) || lease.owner.ownerId !== `agent:${taskId}:${attempt.agentRunId}` || lease.owner.taskId !== taskId
          || lease.owner.taskExecutionId !== entry.taskExecutionId || lease.owner.agentRunId !== attempt.agentRunId || lease.owner.operationId !== ''
          || !object(lease.resources) || Object.keys(lease.resources).length !== resources.length
          || resources.some(resource => !object(lease.resources) || lease.resources[`declared:${resource.id}`] !== 1) || entry.neverGranted === true) {
        throw new Error('原节点租约与固定资源或执行主体不一致，未作为有效来源展示。');
      }
    } else if (entry.state === 'HELD' || entry.state === 'UNKNOWN' || (entry.state === 'RELEASED' && entry.neverGranted !== true)) {
      throw new Error('原节点预约缺少授予事实或从未授予说明，未作为有效来源展示。');
    }
    if ((entry.state === 'WAITING' && entry.lease !== undefined) || (entry.state === 'RELEASED' && !timestamp(entry.releasedAt))
        || (entry.neverGranted === true && entry.state !== 'RELEASED')
        || (entry.lease !== undefined && entry.grantedAt !== (entry.lease as ResourceLease).grantedAt)) {
      throw new Error('原节点预约状态与授予或释放记录不一致，未作为有效来源展示。');
    }
    return entry as unknown as WorkflowResourceLease;
  });
}
