import { Fragment } from 'react';
import type { ReactNode } from 'react';
import type { ExternalWaitSegment, ExternalWaitSnapshot, ExternalWaitSource, McpInvocation, McpServiceHolder, McpServiceWaiter, RetainedMcpTransport } from './external-waits';
import type { ResourceLease } from './resource-diagnostics';
import { formatTime } from './ui';

const sourceLabels: Record<string, string> = {
  taskId: '任务', projectId: '项目', rootTaskId: '根任务', taskExecutionId: '根尝试', dispatchActionId: '队列动作', workspaceWriteLeaseId: '写保护', agentRunId: 'Agent 运行',
  modelRequestId: '模型请求', toolCallId: '工具指令', actorKind: '执行者类型', teamId: '协作组', subtaskId: '副任务', parentRunId: '父运行', definitionId: '职责', definitionVersion: '职责版本',
  workflowRunId: '流程运行', workflowNodeId: '流程节点', workflowNodeAttemptId: '节点尝试', sessionId: '原会话', workerLeaseId: 'Worker 租约', workerId: 'Worker', executionNodeId: '执行节点',
  repositoryBindingId: '仓库绑定', bindingVersion: '绑定版本', deployment: '部署', processStartedAt: '进程出生', operationId: '来源操作', serverId: '来源服务', serverIdentity: '来源服务身份',
  depth: '委派深度', workerEpoch: 'Worker 代次', executorPid: '执行进程', corePid: '核心进程',
  agentDefinitionTrialId: '职责试运行', candidateId: '职责候选', candidateDigest: '候选摘要',
};

function SourceFacts({ source, identifiers = [] }: { source: ExternalWaitSource; identifiers?: [string, string][] }) {
  return <div className="resource-source"><dl><dt>任务</dt><dd>{source.taskId || '非任务来源'}</dd><dt>Agent 运行</dt><dd>{source.agentRunId || '未记录'}</dd></dl>
    <details><summary>执行来源</summary><dl>{identifiers.map(([label, value]) => <Fragment key={label}><dt>{label}</dt><dd>{value || '未记录'}</dd></Fragment>)}
      {Object.entries(source).map(([key, value]) => <Fragment key={key}><dt>{sourceLabels[key]}</dt><dd>{value === '' ? '未记录' : value}</dd></Fragment>)}</dl></details>
  </div>;
}

function OriginalLease({ lease }: { lease: ResourceLease | null }) {
  if (!lease) return <p>本次调用尚无已记录的资源租约；不能据此判断服务是否可用。</p>;
  return <details><summary>原资源租约</summary><dl className="resource-identifiers"><dt>租约</dt><dd>{lease.leaseId}</dd><dt>申请</dt><dd>{lease.requestId}</dd>
    <dt>主体</dt><dd>{lease.owner.ownerId}</dd><dt>授予时操作</dt><dd>{lease.owner.operationId || '授予时尚未落账'}</dd><dt>授予时间</dt><dd>{formatTime(lease.grantedAt)}</dd></dl>
    <dl className="resource-amounts">{Object.entries(lease.resources).map(([name, amount]) => <div key={name}><dt>{name}</dt><dd>{amount}</dd></div>)}</dl>
  </details>;
}

function InvocationFacts({ invocation }: { invocation: McpInvocation }) {
  const kind = invocation.invocationKind === 'FIXED_TASK' ? '任务固定调用' : invocation.invocationKind === 'PROBE' ? '服务探测' : '交互调用';
  return <><p>{kind} · 服务 {invocation.serverId} · 原配置版本 {invocation.serverConfigVersion ?? '未记录'}</p>
    <SourceFacts source={invocation.source} identifiers={[
      ['调用', invocation.invocationId], ['MCP 操作', invocation.operationId], ['主体', invocation.owner.ownerId], ['服务', invocation.serverId], ['原服务身份', invocation.serverIdentity],
    ]} />
  </>;
}

function ExternalGroup<T>({ title, segment, note, children }: { title: string; segment: ExternalWaitSegment<T>; note: string; children: ReactNode }) {
  return <section className="resource-diagnostic-group" aria-label={title}><header><h4>{title}</h4><span>显示 {segment.returned} / {segment.total}</span></header>
    <p className="resource-diagnostic-note">本段采样 · {formatTime(segment.capturedAt)}。{note}</p>
    {segment.hasMore && <p className="form-note">本段仍有记录未显示；未返回的原编号不能作为空闲依据。</p>}
    {segment.returned ? children : <p className="resource-empty">本段未返回相应记录；不代表远端、进程或写保护已解除。</p>}
  </section>;
}

function HolderRecord({ item }: { item: McpServiceHolder }) {
  return <li><b>持有服务串行锁</b><InvocationFacts invocation={item} /><p>实际取得 · {formatTime(item.acquiredAt)}</p><OriginalLease lease={item.resourceLease} /></li>;
}

function WaiterRecord({ item, snapshot }: { item: McpServiceWaiter; snapshot: ExternalWaitSnapshot }) {
  const target = snapshot.segments.serviceHolders.items.find(holder => holder.invocationId === item.holderInvocationId);
  return <li><b>正在等待服务串行锁</b><InvocationFacts invocation={item} /><p>开始等待 · {formatTime(item.waitingSince)}。此等待尚未建立本次 MCP 操作或承诺 MCP 预算。</p>
    <p className="resource-identifiers">{item.holderInvocationId ? `原持有调用 ${item.holderInvocationId}${target ? '' : '（未在本页返回或正在过渡）'}` : '本段没有可关联的持有调用；可能正在过渡。'}</p>
  </li>;
}

function RetainedRecord({ item }: { item: RetainedMcpTransport }) {
  return <li><b>原传输容量继续保留</b><InvocationFacts invocation={item} />
    <p>{item.stopConfirmed ? '最近一次本地停止检查已确认停止，持久记录或容量释放尚未完成。' : '最近一次本地停止检查尚未确认停止，原容量继续保留。'}</p>
    <p>停止观察 · {formatTime(item.stopObservedAt)}。刷新不会重新探测或释放。</p><OriginalLease lease={item.resourceLease} />
  </li>;
}

export function ExternalWaitDiagnostics({ snapshot, busy, error, connected, paused }: {
  snapshot: ExternalWaitSnapshot | null; busy: boolean; error: string; connected: boolean; paused: boolean;
}) {
  const parts = snapshot?.segments;
  return <section className="external-wait-diagnostics" aria-label="外部等待与保护"><h3>外部等待与保护</h3>
    <p className="resource-diagnostic-note">服务等待与原账本分段采样，时间各自记录。进程和写保护只显示已保存的历史事实；此处不探测当前系统锁或远端状态，也不据此自动释放。</p>
    {busy && <p role="status" className="resource-diagnostic-note">正在读取外部等待诊断…</p>}
    {error && <p role="alert" className="form-error">{error}</p>}
    {!connected && <p role="status" className="resource-diagnostic-note">连接未确认，外部等待诊断已清除。</p>}
    {connected && paused && <p role="status" className="resource-diagnostic-note">页面已暂停，外部等待诊断已清除。</p>}
    {connected && !paused && !busy && !error && !snapshot && <p className="resource-diagnostic-note">请刷新读取本次外部等待诊断。</p>}
    {snapshot && parts && <>
      <p className="resource-diagnostic-note">外部诊断组装时间 · {formatTime(snapshot.capturedAt)}。运行期循环检测仍只覆盖资源管理器已登记的关系。</p>
      <ExternalGroup title="MCP 服务持有" segment={parts.serviceHolders} note="显示登记的真实服务锁持有，可能另有资源容量等待。">
        <ul className="resource-records">{parts.serviceHolders.items.map(item => <HolderRecord key={item.invocationId} item={item} />)}</ul>
      </ExternalGroup>
      <ExternalGroup title="MCP 服务等待" segment={parts.serviceWaiters} note="只有实际取锁等待才登记，取消只移除原调用。">
        <ul className="resource-records">{parts.serviceWaiters.items.map(item => <WaiterRecord key={item.invocationId} item={item} snapshot={snapshot} />)}</ul>
      </ExternalGroup>
      {(parts.serviceHolders.transitionCount > 0 || parts.serviceWaiters.transitionCount > 0) && <p className="form-note">服务登记正在过渡：持有段 {parts.serviceHolders.transitionCount} 条，等待段 {parts.serviceWaiters.transitionCount} 条。过渡记录不等于锁空闲或新的等待。</p>}
      <ExternalGroup title="保留的传输容量" segment={parts.retainedTransports} note="本地收尾与服务锁分别记录，原容量等待原收尾归还。">
        <ul className="resource-records">{parts.retainedTransports.items.map(item => <RetainedRecord key={item.invocationId} item={item} />)}</ul>
      </ExternalGroup>
      <ExternalGroup title="未决 MCP 操作" segment={parts.mcpGates} note="原 PREPARED、DISPATCHED 或 UNKNOWN 操作需沿原入口核对；重启不重放。">
        <ul className="resource-records">{parts.mcpGates.items.map(item => <li key={item.operationId}><b>原操作 {item.state}</b><p>服务 {item.serverId} · 原配置版本 {item.serverConfigVersion ?? '未记录'}</p>
          <SourceFacts source={item.source} identifiers={[["MCP 操作", item.operationId], ['服务', item.serverId], ['原服务身份', item.serverIdentity]]} />
          <p>原派发 {item.dispatchState || '未记录'} · 原停止 {item.stopState || '未记录'}。{item.canReconcile ? '原记录允许进入核对，仍须满足原任务全部条件。' : '原记录尚未允许核对，不能据此放行。'}</p></li>)}</ul>
      </ExternalGroup>
      <ExternalGroup title="进程恢复候选" segment={parts.processGates} note="这是持久记录候选，不证明每项当前阻塞派发或原进程仍存活。">
        <ul className="resource-records">{parts.processGates.items.map(item => <li key={item.processSessionId}><b>原进程会话 {item.state || '未记录'}</b><p>{item.type || '类型未记录'} · 原覆盖 {item.coverage || '未记录'}</p>
          <SourceFacts source={item.source} identifiers={[["进程会话", item.processSessionId], ['原核心会话', item.ownerCoreSessionId], ['原核心进程', String(item.ownerCorePid)], ['原核心出生', item.ownerCoreStartedAt]]} />
          <p>历史停止观察：{item.observedProcessesStopped === null ? '未记录' : item.observedProcessesStopped ? '当时观察到停止' : '当时尚未确认停止'}。当前核心身份：{item.currentCoreSession ? '相同' : '不同'}；均未进行当前系统探测。</p>
          <details><summary>历史进程身份 · 显示 {item.recordedProcesses.length} / {item.recordedProcessCount}</summary>
            {item.processesTruncated && <p>历史观察已截断，未返回的后代不能认定已停止。</p>}
            <ul className="external-recorded-processes">{item.recordedProcesses.map(process => <li key={process.id}><dl className="resource-identifiers"><dt>原进程</dt><dd>{process.pid}</dd><dt>出生时间</dt><dd>{process.processStartedAt || '未记录'}</dd><dt>记录</dt><dd>{process.id || '未记录'}</dd><dt>来源</dt><dd>{process.origin || '未记录'} / {process.role || '未记录'}</dd></dl></li>)}</ul>
          </details></li>)}</ul>
      </ExternalGroup>
      <ExternalGroup title="工作区写入保护" segment={parts.workspaceProtections} note="原 protectionReleased=false 保护仍在，历史授予回执不等于当前系统锁。">
        <ul className="resource-records">{parts.workspaceProtections.items.map(item => <li key={item.workspaceWriteLeaseId}><b>原写入保护 {item.state || '未记录'}</b>
          <SourceFacts source={item.source} identifiers={[["写保护", item.workspaceWriteLeaseId], ['原核心会话', item.ownerCoreSessionId]]} />
          <p className="resource-identifiers">原工作区 {item.scopePath || '未记录'}</p>
          {item.recordedGrant ? <details><summary>历史授予回执</summary><p>当时状态 {item.recordedGrant.state || '未记录'} · 当时锁有效 {item.recordedGrant.lockValid ? '是' : '否'}；不代表当前系统锁仍有效。</p>
            <dl className="resource-identifiers"><dt>原执行进程</dt><dd>{item.recordedGrant.executorPid}</dd><dt>进程出生</dt><dd>{item.recordedGrant.processStartedAt || '未记录'}</dd><dt>原锁路径</dt><dd>{item.recordedGrant.lockPath || '未记录'}</dd><dt>原清单路径</dt><dd>{item.recordedGrant.manifestPath || '未记录'}</dd><dt>原文件身份</dt><dd>{item.recordedGrant.fileKey || '未记录'}</dd></dl></details> : <p>没有返回历史授予回执，原写保护仍须按原任务核对。</p>}
        </li>)}</ul>
      </ExternalGroup>
    </>}
  </section>;
}
