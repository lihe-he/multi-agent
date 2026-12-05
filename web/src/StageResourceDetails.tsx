import { requireStageResourceBindings, requireWorkflowResourceLeases, stageResourceExplanation, stageResourceLifetime, stageResourceLifetimeExplanation } from './stage-resources';
import type { StageResourceBinding } from './stage-resources';
import type { WorkflowAttempt } from './workflow-types';
import { Badge, formatTime } from './ui';
import './stage-resources.css';

export function StageResourceBindings({ resources, declared, projectId, resourceScope }: { resources: unknown; declared: string[]; projectId?: string; resourceScope: unknown }) {
  let bindings: StageResourceBinding[];
  try {
    bindings = requireStageResourceBindings(resources, declared, projectId);
    if (bindings.length && resourceScope !== stageResourceLifetime) throw new Error('节点资源生命周期与完整节点尝试不一致，不能作为固定预约展示。');
  }
  catch (error) { return <p className="form-error" role="alert">{(error as Error).message}</p>; }
  if (!bindings.length) return null;
  return <section className="stage-resource-bindings" aria-label="节点固定资源绑定"><b>全节点尝试预约</b><p>{stageResourceLifetimeExplanation}</p><p>{stageResourceExplanation}</p>
    <ul>{bindings.map(resource => <li key={resource.id}><b>{resource.name}</b> · v{resource.version} · 容量 {resource.capacity} · 本节点占一份<br /><code>{resource.id}</code>
      {resource.description && <p>{resource.description}</p>}<p>允许项目编号：{resource.projectIds.join('、')}</p></li>)}</ul>
  </section>;
}

const leaseStates = { WAITING: '等待全量预约', HELD: '持有原预约', UNKNOWN: '原预约待核对', RELEASED: '原预约已结算' };

export function WorkflowAttemptResources({ attempt, taskId, runId, snapshotDigest, projectId }: { attempt: WorkflowAttempt; taskId: string; runId: string; snapshotDigest?: string; projectId: string }) {
  if (attempt.workflowResourceLeases === undefined) {
    return attempt.node.resources?.length ? <p className="form-note">此原节点尚未返回资源预约记录，不能据此判断已取得或释放。</p> : null;
  }
  let records;
  try { records = requireWorkflowResourceLeases(attempt.workflowResourceLeases, attempt, taskId, runId, snapshotDigest, projectId); }
  catch (error) { return <p className="form-error" role="alert">{(error as Error).message}</p>; }
  if (!records.length) return attempt.node.resources?.length ? <p className="form-note">此原节点尚无已登记的资源预约。</p> : null;
  return <section className="workflow-stack" aria-label="原节点资源预约">{records.map(record => <div className="stage-resource-bindings" key={record.id}>
    <div className="stage-resource-actions"><Badge state={record.state === 'UNKNOWN' ? 'UNKNOWN' : record.state === 'HELD' ? 'RUNNING' : record.state === 'WAITING' ? 'WAITING_RESOURCE' : 'DISABLED'}>{leaseStates[record.state]}</Badge>
      {record.neverGranted && <b>从未授予，无原持有租约</b>}</div>
    {record.state === 'UNKNOWN' && <p>原预约保留供原任务核对；本地模型槽空闲或界面取消不能证明外部动作结束。</p>}
    {record.state === 'RELEASED' && <p>逻辑预约已结算，不代表远端供应商停止计费或外部锁已释放。</p>}
    {record.reason && <p>{record.reason}</p>}
    <StageResourceBindings resources={record.bindings} declared={attempt.node.resources || []} projectId={projectId} resourceScope={record.scope} />
    <dl className="stage-resource-source"><dt>原节点尝试</dt><dd>{record.workflowNodeAttemptId}</dd><dt>根执行</dt><dd>{record.taskExecutionId}</dd><dt>派发动作</dt><dd>{record.dispatchActionId}</dd>
      <dt>Agent 运行</dt><dd>{record.agentRunId}</dd><dt>流程运行</dt><dd>{record.workflowRunId}</dd><dt>固定快照</dt><dd>{record.snapshotDigest}</dd>
      <dt>登记时间</dt><dd>{formatTime(record.createdAt)}</dd><dt>授予时间</dt><dd>{formatTime(record.grantedAt)}</dd><dt>结算时间</dt><dd>{formatTime(record.releasedAt)}</dd></dl>
    {record.lease && <details><summary>原 RM 租约与申请</summary><dl className="stage-resource-source"><dt>租约</dt><dd>{record.lease.leaseId}</dd><dt>申请</dt><dd>{record.lease.requestId}</dd>
      <dt>主体</dt><dd>{record.lease.owner.ownerId}</dd><dt>授予序号</dt><dd>{record.lease.sequence}</dd><dt>关联操作</dt><dd>{record.lease.owner.operationId || '授予时尚未开始节点操作'}</dd></dl></details>}
  </div>)}</section>;
}
