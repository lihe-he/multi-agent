import { Fragment } from 'react';
import type { ModelRequestLeaseSnapshot, ModelRequestReservation } from './model-request-leases';
import type { ResourceLease } from './resource-diagnostics';
import { formatTime } from './ui';

const sourceLabels: Record<string, string> = {
  operationKind: '操作类型', operationId: '来源操作', workspaceWriteLeaseId: '写保护', ownerCoreSessionId: '原核心会话', workerLeaseId: 'Worker 租约', workerId: 'Worker',
  workerEpoch: 'Worker 代次', executorPid: '执行进程', processStartedAt: '进程出生', corePid: '核心进程', processSessionId: '进程会话', executionNodeId: '执行节点',
  repositoryBindingId: '仓库绑定', bindingVersion: '绑定版本', teamId: '协作组', subtaskId: '副任务', parentRunId: '父运行', definitionId: '职责', definitionVersion: '职责版本',
  depth: '委派深度', workflowRunId: '流程运行', workflowNodeId: '流程节点', workflowNodeAttemptId: '节点尝试', agentDefinitionTrialId: '职责试运行', candidateId: '候选', candidateDigest: '候选摘要', expectedBaseVersion: '原基线版本',
};

function OriginalModelLease({ lease, title }: { lease: ResourceLease; title: string }) {
  return <details><summary>{title}</summary><dl className="resource-identifiers"><dt>原租约</dt><dd>{lease.leaseId}</dd><dt>原申请</dt><dd>{lease.requestId}</dd>
    <dt>主体</dt><dd>{lease.owner.ownerId}</dd><dt>授予时操作</dt><dd>{lease.owner.operationId || '授予时未记录操作'}</dd><dt>原序号</dt><dd>{lease.sequence}</dd><dt>授予时间</dt><dd>{formatTime(lease.grantedAt)}</dd></dl>
    <dl className="resource-amounts">{Object.entries(lease.resources).map(([name, amount]) => <div key={name}><dt>{name}</dt><dd>{amount}</dd></div>)}</dl>
  </details>;
}

export function ModelRequestReservationFacts({ reservation }: { reservation: ModelRequestReservation }) {
  return <div className="model-request-reservation-facts"><dl className="resource-identifiers"><dt>模型请求</dt><dd>{reservation.modelRequestId}</dd><dt>原远端租约</dt><dd>{reservation.id}</dd>
    <dt>记录版本</dt><dd>{reservation.version}</dd><dt>任务</dt><dd>{reservation.taskId}</dd><dt>Agent 运行</dt><dd>{reservation.agentRunId}</dd>
    <dt>原路由</dt><dd>{reservation.routeId}</dd><dt>路由版本</dt><dd>{reservation.routeVersion}</dd></dl>
    <details><summary>执行来源</summary><dl className="resource-identifiers"><dt>根任务</dt><dd>{reservation.rootTaskId}</dd><dt>项目</dt><dd>{reservation.projectId}</dd>
      <dt>根尝试</dt><dd>{reservation.taskExecutionId}</dd><dt>队列动作</dt><dd>{reservation.dispatchActionId}</dd><dt>创建时间</dt><dd>{formatTime(reservation.createdAt)}</dd><dt>更新时间</dt><dd>{formatTime(reservation.updatedAt)}</dd>
      {reservation.unknownAt && <><dt>结果未知记录时间</dt><dd>{formatTime(reservation.unknownAt)}</dd></>}
      {Object.entries(reservation.source).map(([key, value]) => <Fragment key={key}><dt>{sourceLabels[key]}</dt><dd>{value === '' ? '原记录为空' : value}</dd></Fragment>)}</dl></details>
    <OriginalModelLease lease={reservation.remoteLease} title="原模型与路由授予" />
    <OriginalModelLease lease={reservation.localProcessLease} title="历史本地进程授予" />
    <p className="resource-diagnostic-note">本地进程租约仅是原授予事实，可能已经独立归还；重启不会恢复此本地租约，也不能据此判断当前进程是否存活。</p>
  </div>;
}

export function ModelRequestLeaseDiagnostics({ snapshot, busy, error, connected, paused }: {
  snapshot: ModelRequestLeaseSnapshot | null; busy: boolean; error: string; connected: boolean; paused: boolean;
}) {
  const valid = connected && !paused ? snapshot : null;
  return <section className="model-request-lease-diagnostics" aria-label="未决模型调用"><h3>未决模型调用</h3>
    <p className="resource-diagnostic-note">本 DATA_DIR 的持久账本分别采样，不与资源管理器和外部等待快照原子同步。UNKNOWN 保留原模型和路由容量，远端执行结果与费用仍未知；此处不探测供应商或计费状态。</p>
    {busy && <p role="status" className="resource-diagnostic-note">正在读取未决模型调用…</p>}
    {error && <p role="alert" className="form-error">{error}</p>}
    {!connected && <p role="status" className="resource-diagnostic-note">连接未确认，未决模型调用诊断已清除。</p>}
    {connected && paused && <p role="status" className="resource-diagnostic-note">页面已暂停，未决模型调用诊断已清除。</p>}
    {connected && !paused && !busy && !error && !valid && <p className="resource-diagnostic-note">请刷新读取本次未决模型调用；当前没有可用诊断。</p>}
    {valid && <>
      <p className="resource-diagnostic-note">模型账本组装时间 · {formatTime(valid.capturedAt)}。核心会话 {valid.coreSessionId}。</p>
      {valid.admission.blocked && <p role="alert" className="form-error">新资源申请已阻塞：{valid.admission.reason}。不能将本次列表解释为空闲。</p>}
      {valid.recovery.state === 'BLOCKED' && <p role="alert" className="form-error">模型预约恢复受阻：{valid.recovery.reason}。请沿原请求与恢复问题核对。</p>}
      <section className="resource-diagnostic-group" aria-label="未释放模型预约"><header><h4>未释放模型预约</h4><span>显示 {valid.reservations.returned} / {valid.reservations.total}</span></header>
        <p className="resource-diagnostic-note">本段采样 · {formatTime(valid.reservations.capturedAt)}。原模型请求的 UNKNOWN、预算与费用事实在人工核对后仍保留。</p>
        {valid.reservations.hasMore && <p className="form-note">未释放预约仍有记录未显示，当前显示 {valid.reservations.returned} / {valid.reservations.total}；未返回的原请求不能作为空闲依据。</p>}
        {valid.reservations.returned ? <ul className="resource-records">{valid.reservations.items.map(item => <li key={item.id}><b>{item.state === 'UNKNOWN' ? '远端结果未知，原容量保留' : '原模型与路由容量保留'}</b><ModelRequestReservationFacts reservation={item} /></li>)}</ul>
          : <p className="resource-empty">{valid.issues.total || valid.recovery.state === 'BLOCKED' || valid.reservations.total ? '当前返回内容不足以确认未决调用已清空，请检查总量与恢复问题。' : '本次持久账本未返回未释放模型预约；不证明供应商已停止或不再计费。'}</p>}
      </section>
      <section className="resource-diagnostic-group" aria-label="模型预约恢复问题"><header><h4>模型预约恢复问题</h4><span>显示 {valid.issues.returned} / {valid.issues.total}</span></header>
        <p className="resource-diagnostic-note">本段采样 · {formatTime(valid.issues.capturedAt)}。旧未决请求缺少原授予时，核心保留问题并阻塞准入，不补造历史租约。</p>
        {valid.issues.hasMore && <p className="form-note">恢复问题仍有记录未显示；应先处理完整原始问题，不能据本页解除门禁。</p>}
        {valid.issues.returned ? <ul className="resource-records">{valid.issues.items.map((item, index) => <li key={JSON.stringify([item.code, item.modelRequestId, item.modelRequestLeaseId, index])}><b>{item.code}</b><p>{item.reason}</p>
          <dl className="resource-identifiers"><dt>模型请求</dt><dd>{item.modelRequestId || '原记录缺失'}</dd><dt>原远端租约</dt><dd>{item.modelRequestLeaseId || '原记录缺失'}</dd><dt>任务</dt><dd>{item.taskId || '原记录缺失'}</dd><dt>Agent 运行</dt><dd>{item.agentRunId || '原记录缺失'}</dd><dt>原路由</dt><dd>{item.routeId || '原记录缺失'}</dd></dl></li>)}</ul>
          : <p className="resource-empty">{valid.issues.total ? '本段没有返回问题明细，仍有恢复问题未显示。' : '本次账本没有返回恢复问题。'}</p>}
      </section>
      <p className="resource-diagnostic-note">需要人工核对时，请进入原任务的“核对未知操作”，逐请求记录检查依据。</p>
    </>}
  </section>;
}
