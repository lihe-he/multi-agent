import type { Connection } from './types';
import { readBrowserValue, writeBrowserValue } from './browser-storage';

export class ApiError extends Error {
  constructor(message: string, readonly status: number, readonly existingTaskId?: string) { super(message); }
}

let connection: Connection = {
  baseUrl: import.meta.env.VITE_API_BASE || '',
  token: readBrowserValue('sessionStorage', 'workbench-token') || '',
};
let runtimeConfigRead: Promise<Connection> | null = null;

function abortable<T>(operation: Promise<T>, signal?: AbortSignal) {
  if (!signal) return operation;
  if (signal.aborted) return Promise.reject(signal.reason || new DOMException('The operation was aborted.', 'AbortError'));
  return new Promise<T>((resolve, reject) => {
    const cancel = () => reject(signal.reason || new DOMException('The operation was aborted.', 'AbortError'));
    signal.addEventListener('abort', cancel, { once: true });
    operation.then(resolve, reject).finally(() => signal.removeEventListener('abort', cancel)).catch(() => {});
  });
}

async function readRuntimeConnection(): Promise<Connection> {
  const startedAt = performance.now(), timeoutMs = 5000;
  const timeout = AbortSignal.timeout(timeoutMs);
  let phase = 'request', status: number | undefined;
  try {
    const response = await fetch('./workbench-config.json', { cache: 'no-store', signal: timeout });
    status = response.status; phase = 'response';
    if (!response.ok) throw new Error('无法读取工作台运行时配置，请检查 workbench-config.json。');
    phase = 'response-body';
    const config: unknown = await response.json();
    phase = 'validation';
    if (!config || typeof config !== 'object' || Array.isArray(config) || Object.keys(config).some(key => key !== 'apiBaseUrl')) throw new Error('运行时配置仅允许 apiBaseUrl，不能包含令牌或凭据。');
    const baseUrl = (config as { apiBaseUrl?: unknown }).apiBaseUrl;
    if (baseUrl !== undefined && typeof baseUrl !== 'string') throw new Error('apiBaseUrl 必须为字符串。');
    return { ...connection, baseUrl: validateApiBase(baseUrl as string | undefined ?? connection.baseUrl) };
  } catch (failure) {
    const reason = failure instanceof Error ? `${failure.name}: ${failure.message}` : '无法读取运行时配置';
    const elapsedMs = Math.round(performance.now() - startedAt);
    throw new Error(`${reason}（workbench-config.json，配置阶段 ${phase}，HTTP ${status ?? '未收到响应头'}，已用 ${elapsedMs} ms，原期限 ${timeoutMs} ms）`, { cause: failure });
  }
}

export async function initializeConnection(signal?: AbortSignal) {
  const original = connection;
  let next: Connection;
  if (window.workbench) next = await window.workbench.getConnection();
  else {
    if (!runtimeConfigRead) {
      runtimeConfigRead = readRuntimeConnection().finally(() => { runtimeConfigRead = null; });
    }
    next = await abortable(runtimeConfigRead, signal);
  }
  signal?.throwIfAborted();
  if (connection === original) connection = next;
  return connection;
}

export function validateApiBase(value: string) {
  const base = value.trim().replace(/\/+$/, '');
  if (!base) return '';
  if (base.startsWith('/') && !base.startsWith('//') && !/[?#\\]/.test(base)) return base;
  const url = new URL(base);
  if (!['http:', 'https:'].includes(url.protocol) || !['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname) || url.username || url.password || url.search || url.hash || url.pathname !== '/') throw new Error('核心地址必须是本机回环地址或同源代理路径。');
  return url.origin;
}

export function currentConnection() { return connection; }
export function setConnection(next: Connection) {
  connection = { baseUrl: validateApiBase(next.baseUrl), token: next.token };
  writeBrowserValue('sessionStorage', 'workbench-token', next.token);
}

export async function api<T>(path: string, options: RequestInit = {}, timeoutMs = 30000): Promise<T> {
  const deadline = AbortSignal.timeout(timeoutMs);
  const response = await fetch(`${connection.baseUrl}/api${path}`, {
    ...options,
    headers: {
      ...(options.body ? { 'Content-Type': 'application/json' } : {}),
      ...(connection.token ? { Authorization: `Bearer ${connection.token}` } : {}),
      ...options.headers,
    },
    signal: options.signal ? AbortSignal.any([options.signal, deadline]) : deadline,
  });
  if (!response.ok) {
    let message = response.status === 401 ? '连接令牌无效，请在连接设置中更新。' : `请求未完成（${response.status}）`;
    let existingTaskId: string | undefined;
    try {
      const data = await response.json();
      message = data.message || data.error || message;
      if (typeof message !== 'string') message = JSON.stringify(message);
      if (response.status === 409 && data.code === 'DUPLICATE_TASK_GOAL' && typeof data.existingTaskId === 'string') {
        existingTaskId = data.existingTaskId.trim();
      }
    } catch { /* A failed proxy may return an empty response. */ }
    throw new ApiError(message, response.status, existingTaskId);
  }
  if (response.status === 204) return undefined as T;
  const text = await response.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

export function post<T>(path: string, body: unknown = {}) {
  return api<T>(path, { method: 'POST', body: JSON.stringify(body) });
}

export async function downloadTask(taskId: string) {
  const response = await fetch(`${connection.baseUrl}/api/tasks/${encodeURIComponent(taskId)}/export`, {
    headers: connection.token ? { Authorization: `Bearer ${connection.token}` } : {},
  });
  if (!response.ok) {
    const data = await response.json().catch(() => ({}));
    throw new Error(data.message || data.error || '交付包导出失败');
  }
  const url = URL.createObjectURL(await response.blob());
  const a = document.createElement('a');
  a.href = url; a.download = `agent-task-${taskId}.zip`; a.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 1000);
}
