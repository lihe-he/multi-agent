import { lazy, Suspense } from 'react';
import type { FunctionComponent } from 'react';

// 每个面板独立加载，切换页面或资源加载失败时仍可使用侧栏和其他已打开的面板。
export function lazyPanel<Props extends object>(name: string, load: () => Promise<FunctionComponent<Props>>) {
  const Panel = lazy<FunctionComponent<Props>>(async () => {
    try {
      return { default: await load() };
    } catch {
      return { default: () => <section className="card loading-content" role="alert">
        <p>{name}加载失败，请重新加载工作台后再打开。</p>
        <button className="button secondary small" onClick={() => window.location.reload()}>重新加载工作台</button>
      </section> };
    }
  });
  return function DeferredPanel(props: Props) {
    return <Suspense fallback={<div className="loading-content" role="status">正在打开{name}…</div>}>
      <Panel {...props} />
    </Suspense>;
  };
}
