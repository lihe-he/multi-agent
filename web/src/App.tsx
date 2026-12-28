import { useCallback, useEffect, useRef, useState } from 'react';
import { Activity, ArrowDownToLine, ArrowRight, ArrowUpRight, Bell, BookOpen, Bot, Boxes, ChartNoAxesCombined, Check, CheckCheck, ChevronDown, ChevronRight, CircleHelp, Clock3, Code2, Command, Database, FolderGit2, FolderOpen, GitBranch, Layers3, LayoutDashboard, Link2, ListTodo, LoaderCircle, Network, Pencil, Play, Plus, Power, RefreshCw, Search, Settings2, ShieldCheck, SlidersHorizontal, Sparkles, Terminal, Trash2, TriangleAlert, Upload, UsersRound, X } from 'lucide-react';
import type { LucideIcon } from 'lucide-react';
import { api, currentConnection, initializeConnection, post } from './api';
import type { Memory, Profile, Project, Route, Task, WorkbenchState } from './types';
import { Badge, Empty, formatTime, kindLabel, LinkButton, modeLabel, PageTitle, SectionHeading, shortHash, TabBar, TaskBadge } from './ui';
import { ConnectionDialog, MemoryDialog, ProfileDialog, ProjectDialog, RouteDialog, TaskDialog } from './dialogs';
import { lazyPanel } from './lazyPanel';
import { ProfileImport } from './ProfileImport';
import Appearance from './Appearance';
import { SidebarLayout, SidebarToggle } from './SidebarLayout';
import { readBrowserValue, writeBrowserValue } from './browser-storage';
import { startPagePolling } from './page-polling';
import type { RetrievalTaskDraft } from './RetrievalSelection';
import { version as clientVersion } from '../package.json';

const TaskDetail = lazyPanel('任务详情', () => import('./TaskDetail').then(module => module.TaskDetail));
const SessionWorkspace = lazyPanel('协作会话', () => import('./SessionWorkspace').then(module => module.SessionWorkspace));
const AgentDefinitions = lazyPanel('动态副 Agent', () => import('./AgentDefinitions').then(module => module.AgentDefinitions));
const WorkflowLibrary = lazyPanel('流程模板', () => import('./WorkflowLibrary').then(module => module.WorkflowLibrary));
const ScheduleManager = lazyPanel('每日计划', () => import('./ScheduleManager').then(module => module.ScheduleManager));
const UsageTrends = lazyPanel('用量趋势', () => import('./UsageTrends').then(module => module.UsageTrends));
const ExecutionResources = lazyPanel('执行节点与仓库', () => import('./ExecutionResources').then(module => module.ExecutionResources));
const ResourceDiagnostics = lazyPanel('资源诊断', () => import('./ResourceDiagnostics').then(module => module.ResourceDiagnostics));
const StageResourceRegistry = lazyPanel('阶段资源', () => import('./StageResourceRegistry').then(module => module.StageResourceRegistry));
const McpPanel = lazyPanel('MCP 工具', () => import('./McpPanel').then(module => module.McpPanel));
const ProjectQuery = lazyPanel('项目检索', () => import('./ProjectQuery').then(module => module.ProjectQuery));

type Page = 'home' | 'sessions' | 'tasks' | 'usage' | 'schedules' | 'inbox' | 'knowledge' | 'settings';
type Dialog = { type: 'project' | 'connection' } | { type: 'task'; sessionId?: string; retrieval?: RetrievalTaskDraft } | { type: 'memory'; memory?: Memory } | { type: 'route'; route?: Route } | { type: 'profile'; profile?: Profile } | null;
type Notice = { message: string; error?: boolean; id: number };
const initialState: WorkbenchState = { projects: [], tasks: [], routes: [], memories: [], profiles: [], system: {} };
const attentionStates = ['DRAFT', 'WAITING_INPUT', 'UNKNOWN', 'AWAITING_ACCEPTANCE', 'FAILED'];
const activeStates = ['RUNNING', 'QUEUED', 'WAITING_RESOURCE', 'PAUSING', 'CANCELLING'];

export default function App() {
  const [state, setState] = useState<WorkbenchState>(initialState);
  const [page, setPage] = useState<Page>('home'); const [projectId, setProjectId] = useState(() => readBrowserValue('localStorage', 'workbench-project') || '');
  const [taskId, setTaskId] = useState(''); const [dialog, setDialog] = useState<Dialog>(null);
  const [connected, setConnected] = useState(false); const [connecting, setConnecting] = useState(true); const [connectionError, setConnectionError] = useState('');
  const [connectionAttempt, setConnectionAttempt] = useState(0);
  const connectionReady = useRef(false), stopConnection = useRef<(() => void) | null>(null);
  const [notice, setNotice] = useState<Notice | null>(null);
  const [taskSearch, setTaskSearch] = useState(''); const [taskFilter, setTaskFilter] = useState('all');
  const [searchFocus, setSearchFocus] = useState(0);
  const openSearch = useCallback(() => {
    if (!projectId || !connected || dialog) return;
    setPage('sessions'); setTaskId(''); setSearchFocus(value => value + 1);
  }, [projectId, connected, dialog]);
  useEffect(() => {
    function shortcut(event: KeyboardEvent) {
      if ((event.ctrlKey || event.metaKey) && !event.altKey && !event.isComposing && event.key.toLowerCase() === 'k' && projectId && connected && !dialog) {
        event.preventDefault(); openSearch();
      }
    }
    window.addEventListener('keydown', shortcut);
    return () => window.removeEventListener('keydown', shortcut);
  }, [openSearch, projectId, connected, dialog]);
  const noticeTimeout = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const refresh = useCallback(async (signal?: AbortSignal) => {
    const requestedConnection = currentConnection();
    try {
      const data = await api<WorkbenchState>('/state', { signal });
      if (signal?.aborted || currentConnection() !== requestedConnection) return;
      setState({ ...initialState, ...data }); setConnected(true); setConnectionError('');
      setProjectId(old => data.projects?.some(p => p.id === old) ? old : data.projects?.[0]?.id || '');
    } catch (error) { if (!signal?.aborted && currentConnection() === requestedConnection) { setConnected(false); setConnectionError((error as Error).message || '无法连接本地核心'); } }
    finally { if (!signal?.aborted && currentConnection() === requestedConnection) setConnecting(false); }
  }, []);
  useEffect(() => {
    setConnecting(true); setConnectionError('');
    const stop = startPagePolling(async signal => {
      try {
        if (!connectionReady.current) await initializeConnection(signal);
        if (signal.aborted) return;
        connectionReady.current = true; await refresh(signal);
      } catch (error) {
        if (!signal.aborted) { setConnected(false); setConnecting(false); setConnectionError((error as Error).message); return false; }
      }
    }, 3000, {
      onResume: () => { setConnecting(true); setConnectionError(''); },
    });
    stopConnection.current = stop; return stop;
  }, [refresh, connectionAttempt]);
  useEffect(() => { writeBrowserValue('localStorage', 'workbench-project', projectId); }, [projectId]);
  const notify = useCallback((message: string, error = false) => {
    clearTimeout(noticeTimeout.current); setNotice({ message, error, id: Date.now() });
    noticeTimeout.current = setTimeout(() => setNotice(null), error ? 8000 : 4000);
  }, []);
  async function act(id: string, action: string, body?: { expectedTaskExecutionId: string }) {
    try { await post(`/tasks/${id}/${action}`, body); await refresh(); notify({ approve: '已确认计划，任务进入调度队列', pause: '已请求暂停，正在核验执行状态', resume: '已请求核验并继续', cancel: '已请求取消，正在停止相关执行', accept: '已记录人工验收' }[action] || '操作已完成'); }
    catch (e) { notify((e as Error).message, true); }
  }
  const selectedProject = state.projects.find(p => p.id === projectId);
  const projectTasks = state.tasks.filter(t => !projectId || t.projectId === projectId);
  const inbox = state.tasks.filter(t => attentionStates.includes(t.state));
  const selectedTask = state.tasks.find(t => t.id === taskId);
  function navigate(next: Page) { setPage(next); setTaskId(''); }
  function openTask(task: Task) { setPage('tasks'); setTaskId(task.id); }
  const onClose = useCallback(() => setDialog(null), []);
  const retrievalDraft = dialog?.type === 'task' ? dialog.retrieval : undefined;
  useEffect(() => {
    if (!retrievalDraft) return;
    const close = () => setDialog(current => current?.type === 'task' && current.retrieval === retrievalDraft ? null : current);
    if (retrievalDraft.signal.aborted) { close(); return; }
    retrievalDraft.signal.addEventListener('abort', close);
    return () => retrievalDraft.signal.removeEventListener('abort', close);
  }, [retrievalDraft]);
  const saved = useCallback(() => { void refresh(); notify('已保存'); }, [refresh, notify]);
  const connectionSaved = useCallback(() => {
    connectionReady.current = true; stopConnection.current?.();
    setConnecting(true); setConnectionAttempt(value => value + 1); notify('连接已更新');
  }, [notify]);
  const navigation: { id: Page; title: string; icon: LucideIcon; count?: number }[] = [
    { id: 'home', title: '项目总览', icon: LayoutDashboard }, { id: 'sessions', title: '协作会话', icon: Network }, { id: 'tasks', title: '研发任务', icon: Layers3 },
    { id: 'usage', title: '用量趋势', icon: ChartNoAxesCombined },
    { id: 'schedules', title: '每日计划', icon: Clock3 },
    { id: 'inbox', title: '需要我处理', icon: ListTodo, count: inbox.length }, { id: 'knowledge', title: '上下文与记忆', icon: BookOpen },
  ];
  const connectionLabel = connecting ? '正在连接核心…' : connected ? '本地核心已连接' : '本地核心未连接';
  return <SidebarLayout>
    <aside id="workbench-sidebar" className="sidebar" aria-label="工作空间侧栏"><div className="brand"><div className="brand-mark"><Network size={23} strokeWidth={1.9} /></div><div className="brand-word"><strong>Agent Studio<span>BETA</span></strong><small>多 Agent 研发工作台</small></div></div>
      <div className="workspace-switch"><div className="workspace-avatar">{selectedProject?.name?.slice(0, 1) || 'W'}</div><div className="workspace-info"><span>当前工作空间</span><select aria-label="选择项目" value={projectId} onChange={e => { setProjectId(e.target.value); setTaskId(''); }}>{state.projects.length ? state.projects.map(p => <option value={p.id} key={p.id}>{p.name}</option>) : <option value="">尚未导入项目</option>}</select></div><ChevronDown size={14} /></div>
      <div className="nav-label">工作空间</div><nav className="main-nav">{navigation.map(item => <button key={item.id} aria-label={item.title} className={page === item.id ? 'active' : ''} title={item.title} onClick={() => navigate(item.id)}><item.icon size={19} /><span>{item.title}</span>{!!item.count && <b>{item.count}</b>}</button>)}</nav>
      <div className="sidebar-projects"><div className="nav-label">我的项目<button aria-label="导入项目" title="导入项目" disabled={!connected} onClick={() => setDialog({ type: 'project' })}><Plus size={15} /></button></div>{state.projects.length ? state.projects.slice(0, 8).map((project, i) => <button key={project.id} className={project.id === projectId ? 'selected' : ''} onClick={() => { setProjectId(project.id); navigate('home'); }}><i className={`project-dot tone-${i % 4}`} /><span>{project.name}</span>{project.id === projectId && <span className="selected-dot" />}</button>) : <p>导入你的第一个项目<br />开始构建持续的项目上下文</p>}</div>
      <div className="sidebar-bottom"><div className="local-mode"><div><ShieldCheck size={17} /><b>本地优先，成果可追溯</b></div><p>项目隔离 · 明确授权 · 独立审查</p></div><button aria-label="资源与设置" className={`settings-nav ${page === 'settings' ? 'active' : ''}`} onClick={() => navigate('settings')}><Settings2 size={18} /><span>资源与设置</span></button><button className="connection-status" aria-label={connectionLabel} title={connectionLabel} onClick={() => setDialog({ type: 'connection' })}><span className={`connection-dot ${connected ? 'online' : ''}`} /><span>{connectionLabel}</span><Link2 size={13} /></button></div>
    </aside>
    <div className="main-shell"><header className="topbar"><div className="breadcrumb"><SidebarToggle /><span>工作空间</span><ChevronRight size={13} /><strong>{selectedProject?.name || '项目工作台'}</strong></div><div className="topbar-right"><button className="icon-button" aria-label="全局搜索会话" title="搜索当前项目会话 (Ctrl/⌘ K)" disabled={!connected || !selectedProject || !!dialog} onClick={openSearch}><Search size={18} /></button><span className="local-pill"><span />本地运行</span><button className="icon-button" title="需要我处理" aria-label="需要我处理" onClick={() => navigate('inbox')}><Bell size={18} />{!!inbox.length && <i className="notification-dot" />}</button><span className="user-avatar">你</span></div></header>
    <main className="main-content">
      {!connected && <div className="connection-banner"><div><span className="connection-dot" /><b>{connecting ? '正在连接本地执行核心' : '连接本地核心后，开始你的研发任务'}</b><p>{connecting ? '正在读取项目、任务与运行器状态…' : connectionError || '请启动 Java 核心，或在连接设置中输入访问令牌。'}</p></div><div className="connection-actions"><button className="button secondary small" disabled={connecting} onClick={() => { setConnecting(true); setConnectionAttempt(value => value + 1); }}><RefreshCw size={14} />重试连接</button><button className="button secondary small" onClick={() => setDialog({ type: 'connection' })}><Link2 size={14} />连接设置</button></div></div>}
      {page === 'home' && <Home state={state} project={selectedProject} tasks={projectTasks} connected={connected} onImport={() => setDialog({ type: 'project' })} onCreate={() => setDialog({ type: 'task' })} onTask={openTask} onTasks={() => navigate('tasks')} onSettings={() => navigate('settings')} onScan={async () => { if (!selectedProject) return; try { await post(`/projects/${selectedProject.id}/scan`); await refresh(); notify('项目索引已更新'); } catch (e) { notify((e as Error).message, true); } }} />}
      {page === 'sessions' && (selectedProject ? <><div hidden={!!selectedTask}><SessionWorkspace key={`${currentConnection().baseUrl}:${selectedProject.id}`} projectId={selectedProject.id} tasks={projectTasks} connected={connected} previewVisible={!selectedTask && !dialog} focusRequest={searchFocus} onTask={task => setTaskId(task.id)} onCreate={sessionId => setDialog({ type: 'task', sessionId })} /></div>{selectedTask && <TaskDetail key={selectedTask.id} task={selectedTask} connected={connected} project={selectedProject} routes={state.routes} backLabel="返回会话" onBack={() => setTaskId('')} onAction={act} onNotice={notify} />}</> : <section className="card"><Empty icon={<Network size={28} />} title="请先选择一个项目" description="会话、任务与活动按项目分别保存。" /></section>)}
      {page === 'tasks' && (selectedTask ? <TaskDetail key={selectedTask.id} task={selectedTask} connected={connected} project={state.projects.find(p => p.id === selectedTask.projectId)} routes={state.routes} onBack={() => setTaskId('')} onAction={act} onNotice={notify} /> : <><PageTitle eyebrow="DEVELOPMENT TASKS" title="研发任务" description="从目标到交付，让每一次协作都有清晰的进展。"><button className="button primary" disabled={!connected || !selectedProject} onClick={() => setDialog({ type: 'task' })}><Plus size={17} />新建任务</button></PageTitle><div className="tasks-toolbar"><div className="segmented">{[{ id: 'all', label: '全部任务' }, { id: 'active', label: '执行中' }, { id: 'attention', label: '待处理' }, { id: 'completed', label: '已完成' }].map(f => <button key={f.id} className={taskFilter === f.id ? 'active' : ''} onClick={() => setTaskFilter(f.id)}>{f.label}</button>)}</div><div className="search-input"><Search size={16} /><input aria-label="搜索任务" value={taskSearch} onChange={e => setTaskSearch(e.target.value)} placeholder="搜索任务…" /></div></div><TaskTable tasks={projectTasks.filter(t => (taskFilter === 'all' || taskFilter === 'active' && activeStates.includes(t.state) || taskFilter === 'attention' && attentionStates.includes(t.state) || taskFilter === 'completed' && t.state === 'COMPLETED') && `${t.title} ${t.goal}`.toLowerCase().includes(taskSearch.toLowerCase()))} projects={state.projects} onTask={openTask} /></>)}
      {page === 'inbox' && <><PageTitle eyebrow="YOUR ATTENTION" title="需要我处理" description="关键决定集中在这里，普通进度留在任务时间线。" /><div className="inbox-summary"><div className="inbox-summary-icon"><ListTodo size={23} /></div><div><b>{inbox.length} 个事项需要你的关注</b><p>确认计划、处理阻塞，以及验收已完成的成果。</p></div></div>{inbox.length ? <div className="inbox-list">{inbox.map(task => <button className="inbox-card" key={task.id} onClick={() => openTask(task)}><div className={`inbox-icon ${task.state === 'AWAITING_ACCEPTANCE' ? 'green' : ''}`}>{task.state === 'AWAITING_ACCEPTANCE' ? <CheckCheck size={22} /> : task.state === 'DRAFT' ? <GitBranch size={22} /> : <TriangleAlert size={22} />}</div><div><div className="inline-meta"><Badge state={task.state} /><span>{state.projects.find(p => p.id === task.projectId)?.name}</span></div><h3>{task.title}</h3><p>{task.error || (task.state === 'DRAFT' ? '协作计划已准备，请检查完成约定与预算后确认执行。' : task.state === 'AWAITING_ACCEPTANCE' ? '查看最终差异、验证证据和独立审查，确认是否接受交付。' : '查看执行记录与恢复条件，再决定后续处理。')}</p></div><ArrowUpRight size={20} /></button>)}</div> : <section className="card"><Empty icon={<CheckCheck size={30} />} title="当前没有待处理事项" description="任务需要你做决定时，会出现在这里。" /></section>}</>}
      {page === 'knowledge' && <Knowledge project={selectedProject} memories={state.memories.filter(m => m.projectId === projectId)} onAdd={() => setDialog({ type: 'memory' })} onEdit={memory => setDialog({ type: 'memory', memory })} onCreateTask={retrieval => setDialog({ type: 'task', retrieval })} onRefresh={refresh} onNotice={notify} connected={connected} connectionAttempt={connectionAttempt} />}
      {page === 'settings' && <Settings state={state} connected={connected} onRoute={route => setDialog({ type: 'route', route })} onProfile={profile => setDialog({ type: 'profile', profile })} onNotice={notify} onRefresh={refresh} onConnection={() => setDialog({ type: 'connection' })} />}
      {page === 'usage' && (selectedProject ? <UsageTrends projectId={selectedProject.id} tasks={projectTasks} connected={connected} /> : <section className="card"><Empty icon={<ChartNoAxesCombined size={28} />} title="请先选择一个项目" description="用量趋势按项目统计，导入或选择项目后可查看。" /></section>)}
      {page === 'schedules' && <ScheduleManager projects={state.projects} routes={state.routes} connected={connected} onNotice={notify} onTask={id => { setPage('tasks'); setTaskId(id); void refresh(); }} />}
      <div className="page-footer"><span>AGENT STUDIO</span><span>让协作有序，让结果可信。</span><span>本地研发预览版 · {state.system.version || clientVersion}</span></div>
    </main></div>
    {notice && <div className={`toast ${notice.error ? 'error' : ''}`} role={notice.error ? 'alert' : 'status'}>{notice.error ? <TriangleAlert size={18} /> : <Check size={18} />}<span>{notice.message}</span><button className="icon-button" aria-label="关闭提示" onClick={() => setNotice(null)}><X size={15} /></button></div>}
    {dialog?.type === 'project' && <ProjectDialog onClose={onClose} onSaved={saved} />}
    {dialog?.type === 'task' && (!retrievalDraft || (connected && retrievalDraft.projectId === projectId && !retrievalDraft.signal.aborted)) && <TaskDialog projects={state.projects} tasks={state.tasks} routes={state.routes} bindings={state.repositoryBindings || []} nodes={state.executionNodes || []} selectedProject={projectId} sessionId={dialog.sessionId} retrieval={retrievalDraft} onClose={onClose}
      onDuplicate={refresh} onOpenExisting={task => { setProjectId(task.projectId); openTask(task); }}
      onCreated={task => { setState(old => ({ ...old, tasks: [task, ...old.tasks] })); if (dialog.sessionId) { setPage('sessions'); setTaskId(task.id); } else openTask(task); void refresh(); notify('任务计划已生成，请检查并确认执行'); }} />}
    {dialog?.type === 'route' && <RouteDialog route={dialog.route} onClose={onClose} onSaved={saved} />}
    {dialog?.type === 'memory' && <MemoryDialog memory={dialog.memory} projectId={projectId} onClose={onClose} onSaved={saved} />}
    {dialog?.type === 'profile' && <ProfileDialog profile={dialog.profile} onClose={onClose} onSaved={saved} />}
    {dialog?.type === 'connection' && <ConnectionDialog onClose={onClose} onSaved={connectionSaved} />}
  </SidebarLayout>;
}

function Home({ state, project, tasks, connected, onImport, onCreate, onTask, onTasks, onSettings, onScan }: { state: WorkbenchState; project?: Project; tasks: Task[]; connected: boolean; onImport: () => void; onCreate: () => void; onTask: (task: Task) => void; onTasks: () => void; onSettings: () => void; onScan: () => void }) {
  const active = tasks.filter(t => activeStates.includes(t.state)).length;
  const attention = tasks.filter(t => attentionStates.includes(t.state)).length;
  const finished = tasks.filter(acceptedDelivery).length;
  const memoryCount = state.memories.filter(m => m.projectId === project?.id && m.status !== 'DISABLED').length;
  return <><PageTitle eyebrow="PROJECT OVERVIEW" title={project ? `${project.name}，一览全局` : '开始下一次出色的交付'} description="连接你的项目，让多个 Agent 围绕同一个目标协作。"><button className="button secondary" disabled={!connected} onClick={onImport}><FolderOpen size={16} />导入项目</button><button className="button primary" disabled={!connected || !project} onClick={onCreate}><Plus size={17} />新建任务</button></PageTitle>
    <div className="overview-grid"><section className="workspace-hero"><div className="hero-grid-pattern" /><div className="hero-top"><span className="hero-kicker"><span />YOUR DEVELOPMENT SPACE</span><span className="hero-badge">LOCAL FIRST</span></div><div className="hero-content"><div className="hero-project-icon"><FolderGit2 size={29} /></div><h2>{project?.name || '你的项目，即将有一支 Agent 团队'}</h2><p>{project?.path || '从本地代码出发，连接目标、知识与执行。'}</p><div className="hero-meta">{project ? <><span><GitBranch size={14} />{project.branch || 'HEAD'}</span><span>{project.fileCount ?? project.files?.length ?? 0} 个文件</span><span>{project.dirty ? '含未提交改动' : '工作区干净'}</span></> : <><span><Code2 size={14} />理解项目</span><span><Network size={14} />有序协作</span><span><ShieldCheck size={14} />可信交付</span></>}</div></div><div className="hero-bottom"><span>{project ? `索引更新于 ${formatTime(project.indexedAt)}` : '导入一个可信的 Git 仓库，即可开始'}</span><button onClick={project ? onScan : onImport} disabled={!connected}>{project ? <><RefreshCw size={13} />更新项目索引</> : <>连接第一个项目<ArrowRight size={15} /></>}</button></div><div className="hero-orbit"><div /><div /><div /><Network size={52} strokeWidth={1} /></div></section>
      <section className="card runtime-summary"><div className="section-heading"><h3>执行资源</h3><span className="small-tag">共享容量</span></div><div className="capacity-readout"><strong>{state.system.activeModels ?? 0}<span>/ {state.system.modelCapacity ?? 2}</span></strong><span>模型执行槽位</span></div><div className="capacity-slots">{Array.from({ length: Math.min(state.system.modelCapacity ?? 2, 12) }, (_, i) => <div className={i < (state.system.activeModels || 0) ? 'occupied' : ''} key={i}><span />{i < (state.system.activeModels || 0) ? '执行中' : '可用'}</div>)}</div><div className="runtime-foot"><span><i className="tiny-dot" />{state.routes.filter(r => r.enabled !== false).length} 个已启用运行器</span><button className="text-button" onClick={onSettings}>管理<ArrowUpRight size={13} /></button></div></section></div>
    <div className="stats-grid">{[{ value: active, title: '执行中的任务', sub: '跨模式统一调度', icon: Activity, color: 'emerald' }, { value: attention, title: '需要我处理', sub: '决定与验收集中呈现', icon: ListTodo, color: 'amber' }, { value: finished, title: '已验收交付', sub: '保留完整验证依据', icon: CheckCheck, color: 'blue' }, { value: memoryCount, title: '有效项目记忆', sub: '有来源、可核验的知识', icon: BookOpen, color: 'purple' }].map(item => <section className="stat-card" key={item.title}><div><span>{item.title}</span><strong>{item.value.toString().padStart(2, '0')}</strong><small>{item.sub}</small></div><div className={`stat-icon ${item.color}`}><item.icon size={20} /></div></section>)}</div>
    {!project && <section className="setup-section"><SectionHeading title="三步，建立你的研发工作空间" subtitle="明确的目标、可控的执行，以及能被验证的结果。" /><div className="setup-grid">{[{ number: '01', icon: FolderGit2, title: '连接本地项目', body: '导入代码仓库，建立项目地图和版本基线。', action: onImport, done: false, button: '导入项目' }, { number: '02', icon: Bot, title: '配置执行资源', body: '接入已授权的 API、Codex 或 Claude Code。', action: onSettings, done: state.routes.length > 0, button: '连接运行器' }, { number: '03', icon: Sparkles, title: '发起第一个任务', body: '约定交付目标与检查，确认计划后开始协作。', action: onCreate, done: false, button: '创建任务' }].map(item => <article className="card setup-card" key={item.number}><span className="setup-number">{item.number}</span><item.icon size={26} /><h3>{item.title}</h3><p>{item.body}</p><button className="text-button" disabled={!connected || item.number === '03'} onClick={item.action}>{item.button}<ArrowRight size={14} /></button></article>)}</div></section>}
    <section className="recent-section"><SectionHeading title="最近任务" subtitle="每一步都有记录，每份成果都可追溯。" action={<LinkButton onClick={onTasks}>查看全部任务</LinkButton>} /><TaskTable tasks={tasks.slice(0, 5)} projects={state.projects} onTask={onTask} compact /></section>
    {project && <div className="bottom-grid"><section className="card"><SectionHeading title="项目地图" subtitle="基于当前索引的目录与模块。" action={<span className="small-tag">{project.fileCount ?? project.files?.length ?? 0} 文件</span>} /><div className="module-grid">{project.modules?.length ? project.modules.slice(0, 12).map((module, i) => <div className="module-item" key={module}><div className={`module-icon tone-${i % 4}`}><Boxes size={18} /></div><div><b>{module}</b><small>项目模块</small></div><ChevronRight size={14} /></div>) : <div className="map-empty"><FolderOpen size={21} /><p>重新索引以查看项目结构。</p></div>}</div></section><section className="card flow-card"><SectionHeading title="每次交付的共同约定" /><div className="delivery-flow"><span><GitBranch size={17} />确认计划</span><ChevronRight size={15} /><span><Code2 size={17} />协作实现</span><ChevronRight size={15} /><span><ShieldCheck size={17} />验证审查</span><ChevronRight size={15} /><span><CheckCheck size={17} />人工验收</span></div><p>任务在独立工作目录内执行，所有验证绑定明确版本。最终交付由你确认。</p></section></div>}
  </>;
}

function acceptedDelivery(task: Task) {
  // 历史任务可能只有人工验收时间，组合验证只保存执行结果。
  return task.state === 'COMPLETED' && !task.integrationValidation
    && typeof task.acceptedAt === 'string' && Number.isFinite(Date.parse(task.acceptedAt))
    && (task.outcome === undefined || task.outcome === 'SUCCESS');
}

function TaskTable({ tasks, projects, onTask, compact = false }: { tasks: Task[]; projects: Project[]; onTask: (task: Task) => void; compact?: boolean }) {
  return <section className={`card task-table-card ${compact ? 'compact-table' : ''}`}>{tasks.length ? <table className="task-table"><thead><tr><th>任务</th><th>协作方式</th><th>状态</th><th>最近更新</th><th /></tr></thead><tbody>{tasks.map(task => <tr key={task.id} onClick={() => onTask(task)}><td><button className="task-cell" onClick={e => { e.stopPropagation(); onTask(task); }}><span className={`task-symbol ${acceptedDelivery(task) ? 'completed' : ''}`}>{acceptedDelivery(task) ? <CheckCheck size={17} /> : <Layers3 size={17} />}</span><span><strong>{task.title}</strong><small>{projects.find(p => p.id === task.projectId)?.name || '项目'}<span>·</span>{task.id.slice(0, 8)}</small></span></button></td><td><span className="table-mode">{task.mode === 'ROUNDTABLE' ? <UsersRound size={14} /> : task.mode === 'PIPELINE' ? <GitBranch size={14} /> : <Network size={14} />}{modeLabel(task.mode)}</span></td><td><TaskBadge task={task} /></td><td className="table-time">{formatTime(task.updatedAt || task.createdAt)}</td><td><ArrowUpRight size={16} /></td></tr>)}</tbody></table> : <Empty icon={<Layers3 size={29} />} title="还没有研发任务" description="把一个清晰的目标交给 Agent，从计划开始推进到交付。" />}</section>;
}

function Knowledge({ project, memories, onAdd, onEdit, onCreateTask, onRefresh, onNotice, connected, connectionAttempt }: { project?: Project; memories: Memory[]; onAdd: () => void; onEdit: (memory: Memory) => void; onCreateTask: (draft: RetrievalTaskDraft) => void; onRefresh: () => Promise<void>; onNotice: (message: string, error?: boolean) => void; connected: boolean; connectionAttempt: number }) {
  const [tab, setTab] = useState('memories');
  const [filter, setFilter] = useState('ALL');
  const filtered = memories.filter(memory => filter === 'ALL' || memory.kind === filter);
  async function toggle(memory: Memory) {
    try { await api(`/memories/${memory.id}`, { method: 'PATCH', body: JSON.stringify({ status: memory.status === 'DISABLED' ? 'ACTIVE' : 'DISABLED' }) }); await onRefresh(); onNotice(memory.status === 'DISABLED' ? '记忆已启用' : '记忆已停用，后续上下文将不再使用'); } catch (e) { onNotice((e as Error).message, true); }
  }
  async function remove(memory: Memory) {
    if (!window.confirm('删除此条记忆？后续检索与上下文将不再使用，历史任务记录会按核心规则保留。')) return;
    try { await api(`/memories/${memory.id}`, { method: 'DELETE' }); await onRefresh(); onNotice('记忆已删除'); } catch (e) { onNotice((e as Error).message, true); }
  }
  return <><PageTitle eyebrow="CONTEXT & KNOWLEDGE" title="上下文与记忆" description="让项目知识持续积累，也始终保留纠错的入口。"><button className="button primary" disabled={!connected || !project} onClick={onAdd}><Plus size={17} />添加记忆</button></PageTitle>
    <div className="knowledge-overview"><div><BookOpen size={22} /><span><b>{memories.filter(m => m.status !== 'DISABLED').length} 条有效记忆</b><small>仅用于当前项目</small></span></div><div><FingerprintIcon /><span><b>{shortHash(project?.head)}</b><small>索引代码基线</small></span></div><div><Clock3 size={22} /><span><b>{formatTime(project?.indexedAt)}</b><small>最近索引时间</small></span></div></div>
    <TabBar><button className={tab === 'memories' ? 'active' : ''} onClick={() => setTab('memories')}><BookOpen size={16} />项目记忆</button><button className={tab === 'search' ? 'active' : ''} onClick={() => setTab('search')}><Search size={16} />统一检索</button></TabBar>
    {tab === 'memories' && <>
      <div className="memory-toolbar"><div className="filter-chips">{['ALL', 'FACT', 'DECISION', 'EXPERIENCE', 'RULE'].map(k => <button key={k} className={filter === k ? 'active' : ''} onClick={() => setFilter(k)}>{k === 'ALL' ? '全部知识' : kindLabel(k)}</button>)}</div><span className="subtle">资料有来源，结论有边界</span></div>
      {filtered.length ? <div className="memory-grid">{filtered.map(memory => {
        const disabled = memory.status === 'DISABLED';
        return <article className={`card memory-card ${disabled ? 'disabled' : ''}`} key={memory.id}>
          <div className="memory-card-top"><span className={`knowledge-kind ${memory.kind.toLowerCase()}`}>{kindLabel(memory.kind)}</span><Badge state={memory.status || 'ACTIVE'} /></div>
          <p>{memory.content}</p><div className="memory-source"><Link2 size={13} /><span>{memory.source || '未提供来源'}</span></div>
          <footer><span>v{memory.version || 1}<i>·</i>{formatTime(memory.createdAt)}</span><div>
            <button className="icon-button" title="编辑记忆" aria-label="编辑记忆" disabled={!connected} onClick={() => onEdit(memory)}><Pencil size={14} /></button>
            <button className="icon-button" title={disabled ? '启用记忆' : '停用记忆'} aria-label={disabled ? '启用记忆' : '停用记忆'} disabled={!connected} onClick={() => void toggle(memory)}><Power size={14} /></button>
            <button className="icon-button danger-icon" title="删除记忆" aria-label="删除记忆" disabled={!connected} onClick={() => void remove(memory)}><Trash2 size={14} /></button>
          </div></footer>
        </article>;
      })}</div> : <section className="card"><Empty icon={<BookOpen size={29} />} title="知识从可靠的观察开始" description="添加项目事实、架构决策、已验证经验与必须遵守的规则。" /></section>}
    </>}
    <ProjectQuery key={JSON.stringify([project?.id, connectionAttempt, connected])} projectId={project?.id} memories={memories} connected={connected} visible={tab === 'search'} onCreateTask={onCreateTask} />
  </>;
}

function FingerprintIcon() { return <GitBranch size={22} />; }

function Settings({ state, connected, onRoute, onProfile, onNotice, onRefresh, onConnection }: { state: WorkbenchState; connected: boolean; onRoute: (route?: Route) => void; onProfile: (profile?: Profile) => void; onNotice: (message: string, error?: boolean) => void; onRefresh: () => Promise<void>; onConnection: () => void }) {
  const [tab, setTab] = useState('runners'); const [probing, setProbing] = useState('');
  const [probes, setProbes] = useState<Record<string, { available?: boolean; version?: string; capabilities?: unknown; message?: string }>>({});
  const fileInput = useRef<HTMLInputElement>(null);
  const [importProfiles, setImportProfiles] = useState<Profile[] | null>(null);
  async function probe(route: Route) {
    setProbing(route.id); try { const value = await post<{ available?: boolean; version?: string; capabilities?: unknown; message?: string }>(`/routes/${route.id}/probe`); setProbes(old => ({ ...old, [route.id]: value })); await onRefresh(); onNotice(value.available ? '能力探测完成，运行器可用' : value.message || '当前运行器不可用', !value.available); } catch (e) { onNotice((e as Error).message, true); } finally { setProbing(''); }
  }
  function exportProfiles() {
    const url = URL.createObjectURL(new Blob([JSON.stringify({ version: 1, profiles: state.profiles }, null, 2)], { type: 'application/json' }));
    const a = document.createElement('a'); a.href = url; a.download = 'agent-profiles.json'; a.click(); setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
  return <><PageTitle eyebrow="RESOURCES & SETTINGS" title="让合适的 Agent，做合适的事" description="连接执行资源、定义职责，并查看平台实际具备的能力。"><button className="button secondary" onClick={onConnection}><Link2 size={16} />核心连接</button>{!['agents', 'nodes', 'workflows', 'appearance'].includes(tab) && <button className="button primary" disabled={!connected} onClick={() => tab === 'profiles' ? onProfile() : onRoute()}><Plus size={17} />{tab === 'profiles' ? '新建模板' : '连接运行器'}</button>}</PageTitle>
    <TabBar><button className={tab === 'runners' ? 'active' : ''} onClick={() => setTab('runners')}><Bot size={16} />运行器与模型</button><button className={tab === 'nodes' ? 'active' : ''} onClick={() => setTab('nodes')}><FolderGit2 size={16} />执行节点与仓库</button><button className={tab === 'profiles' ? 'active' : ''} onClick={() => setTab('profiles')}><UsersRound size={16} />职责模板</button><button className={tab === 'agents' ? 'active' : ''} onClick={() => setTab('agents')}><Network size={16} />动态副 Agent</button><button className={tab === 'workflows' ? 'active' : ''} onClick={() => setTab('workflows')}><GitBranch size={16} />流程模板</button><button className={tab === 'mcp' ? 'active' : ''} onClick={() => setTab('mcp')}><Link2 size={16} />MCP 工具</button><button className={tab === 'appearance' ? 'active' : ''} onClick={() => setTab('appearance')}><Settings2 size={16} />外观</button><button className={tab === 'system' ? 'active' : ''} onClick={() => setTab('system')}><SlidersHorizontal size={16} />资源与运行状态</button></TabBar>
    {tab === 'appearance' && <Appearance />}
    {tab === 'nodes' && <ExecutionResources nodes={state.executionNodes || []} bindings={state.repositoryBindings || []} workers={state.workers || []} projects={state.projects} recovery={state.processRecovery} onRefresh={onRefresh} />}
    {tab === 'agents' && <AgentDefinitions definitions={state.agentDefinitions || []} projects={state.projects} routes={state.routes} connected={connected} onRefresh={onRefresh} />}
    {tab === 'workflows' && <WorkflowLibrary projects={state.projects} definitions={state.agentDefinitions || []} connected={connected} onNotice={onNotice} />}
    {tab === 'runners' && <><div className="info-banner"><ShieldCheck size={19} /><span>路由使用你预先授权的 API 或本地登录。密钥仅在本次核心会话内使用，能力以探测结果为准。</span></div>{state.routes.length ? <div className="route-grid">{state.routes.map(route => <article className="card route-card" key={route.id}><header><div className={`engine-icon ${route.engine.toLowerCase()}`}>{route.engine === 'API' ? <Network size={24} /> : <Terminal size={24} />}</div><div><h3>{route.name}</h3><span>{route.engine === 'API' ? '自研 Java Agent' : route.engine === 'CODEX' ? 'Codex CLI' : 'Claude Code'}</span></div><Badge state={route.enabled === false ? 'DISABLED' : 'ACTIVE'} /></header><dl className="route-metadata"><dt>模型</dt><dd className="mono">{route.model || '工具默认模型'}</dd><dt>供应商 / 资源组</dt><dd>{route.provider || '未单独配置'}</dd><dt>{route.engine === 'API' ? 'API 地址' : '可执行文件'}</dt><dd className="mono">{route.engine === 'API' ? route.baseUrl : route.executable || route.engine.toLowerCase()}</dd></dl>{probes[route.id] && <div className={`probe-result ${probes[route.id].available ? 'available' : ''}`}><b>{probes[route.id].available ? '探测通过' : '需要配置'}</b><p>{probes[route.id].message || probes[route.id].version}</p>{!!probes[route.id].capabilities && <details><summary>实际能力声明</summary><pre>{typeof probes[route.id].capabilities === 'string' ? String(probes[route.id].capabilities) : JSON.stringify(probes[route.id].capabilities, null, 2)}</pre></details>}</div>}<footer><button className="button secondary small" disabled={!!probing} onClick={() => probe(route)}>{probing === route.id ? <LoaderCircle size={14} className="spin" /> : <Activity size={14} />}能力探测</button><button className="text-button" onClick={() => onRoute(route)}>编辑配置<Pencil size={13} /></button></footer></article>)}</div> : <section className="card"><Empty icon={<Bot size={32} />} title="连接你的第一个 Agent" description="使用支持工具调用的模型 API，或接入已安装的 Codex、Claude Code。" action={<button className="button primary" disabled={!connected} onClick={() => onRoute()}><Plus size={16} />连接运行器</button>} /></section>}<div className="runner-notes"><div><Terminal size={18} /><div><b>本地编程工具</b><p>使用已安装的命令与现有登录，探测后展示停止、恢复与观察边界。</p></div></div><div><Network size={18} /><div><b>自研工具循环</b><p>模型通过平台工具层操作项目，按请求记录预算与执行结果。</p></div></div></div></>}
    {tab === 'profiles' && <><div className="tasks-toolbar"><p className="muted-text">版本化保存职责，模型更换后仍遵守原有交付要求。</p><div className="title-actions"><input type="file" hidden ref={fileInput} accept=".json" onChange={async e => { const file = e.target.files?.[0]; if (!file) return; try { if (file.size > 1024 * 1024) throw new Error('模板文件不能超过 1 MB'); const data = JSON.parse(await file.text()); const candidates = Array.isArray(data.profiles) ? data.profiles : [data]; if (!candidates.length || candidates.length > 100 || candidates.some((candidate: Profile) => typeof candidate.name !== 'string' || typeof candidate.role !== 'string' || typeof candidate.instructions !== 'string' || (candidate.capabilities && (!Array.isArray(candidate.capabilities) || candidate.capabilities.some(cap => typeof cap !== 'string'))))) throw new Error('文件应包含 1 至 100 个有效模板，提供 name、role、instructions 和 capabilities 数组'); setImportProfiles(candidates); } catch (error) { onNotice((error as Error).message, true); } e.target.value = ''; }} /><button className="button secondary small" disabled={!connected} onClick={() => fileInput.current?.click()}><Upload size={14} />导入模板</button><button className="button secondary small" disabled={!state.profiles.length} onClick={exportProfiles}><ArrowDownToLine size={14} />导出模板</button></div></div>{state.profiles.length ? <div className="profile-grid">{state.profiles.map(profile => <article className="card profile-card" key={profile.id}><div className="profile-heading"><div className="profile-avatar"><Bot size={23} /></div><span className="version-badge">v{profile.version || 1}</span></div><h3>{profile.name}</h3><span className="profile-role">{profile.role}</span><p>{profile.instructions}</p><div className="chips">{profile.capabilities?.map(cap => <span className="chip" key={cap}>{cap}</span>)}</div><footer><span>权限以任务授权为上限</span><button className="text-button" onClick={() => onProfile(profile)}>编辑新版本<Pencil size={13} /></button></footer></article>)}</div> : <section className="card"><Empty icon={<UsersRound size={30} />} title="建立可复用的职责分工" description="将实现、调查或审查的交付要求保存为版本化职责模板。" /></section>}</>}
    {importProfiles && <ProfileImport profiles={importProfiles} onClose={() => setImportProfiles(null)} onSaved={onRefresh} />}
    {tab === 'mcp' && <McpPanel projects={state.projects} connected={connected} onNotice={onNotice} />}
    {tab === 'system' && <><StageResourceRegistry connected={connected} projects={state.projects} /><ResourceDiagnostics connected={connected} /></>}
    {tab === 'system' && <div className="system-grid"><section className="card compact"><h3>核心运行状态</h3><dl className="system-kv"><dt>服务连接</dt><dd><Badge state={connected ? 'ACTIVE' : 'FAILED'}>{connected ? '已连接' : '未连接'}</Badge></dd><dt>持久存储</dt><dd>{state.system.storageHealthy === undefined ? '未提供健康信息' : <Badge state={state.system.storageHealthy ? 'ACTIVE' : 'FAILED'}>{state.system.storageHealthy ? '可用' : '异常'}</Badge>}</dd><dt>核心版本</dt><dd className="mono">{state.system.version || '未知'}</dd><dt>模型并发容量</dt><dd>{state.system.activeModels ?? 0} / {state.system.modelCapacity ?? 2}</dd><dt>已导入项目</dt><dd>{state.projects.length}</dd><dt>持久任务</dt><dd>{state.tasks.length}</dd></dl></section><section className="card compact"><h3>当前执行策略</h3><div className="policy-list"><div><ShieldCheck size={19} /><span><b>确认计划后执行</b><small>任务修改范围与完成约定先固定，再开始自动执行。</small></span></div><div><Database size={19} /><span><b>根预算与验证预留</b><small>在每个任务中配置，所有阶段共同遵守。</small></span></div><div><CheckCheck size={19} /><span><b>由用户最终验收</b><small>保留代码差异、验证证据与独立审查记录。</small></span></div><div><Activity size={19} /><span><b>有界界面订阅</b><small>按事件游标续读，详情最多显示 500 条活动记录。</small></span></div></div></section><section className="card compact full-width"><h3>核心能力声明</h3>{state.system.capabilities?.length ? <div className="capability-grid">{state.system.capabilities.map((cap, i) => <div key={i}><span className="capability-dot" /><div><b>{typeof cap === 'string' ? cap : cap.name}</b>{typeof cap !== 'string' && <p>{cap.message || (cap.available ? '可用' : '未就绪')}</p>}</div></div>)}</div> : <p className="muted-text">核心尚未返回能力声明。每个运行器的边界可在「能力探测」中检查。</p>}</section></div>}
  </>;
}
