export class ApiError extends Error {
  readonly status: number;
  constructor(message: string, status: number) { super(message); this.status = status; this.name = "ApiError"; }
}

export async function request<T>(token: string, path: string, options: { body?: unknown; signal?: AbortSignal } = {}): Promise<T> {
  const response = await fetch(path, {
    method: options.body === undefined ? "GET" : "POST",
    headers: { Accept: "application/json", Authorization: `Bearer ${token}`, ...(options.body === undefined ? {} : { "Content-Type": "application/json" }) },
    body: options.body === undefined ? undefined : JSON.stringify(options.body), signal: options.signal, cache: "no-store",
  });
  const payload = await response.json().catch(() => null) as { code?: number; message?: string; data?: T } | null;
  if (!response.ok || payload?.code !== 0) throw new ApiError(payload?.message || `请求失败（HTTP ${response.status}）`, response.status);
  return payload.data as T;
}

export function https(value: string): string {
  let url: URL; try { url = new URL(value); } catch { throw new Error("请填写完整的 HTTPS 下载地址。"); }
  if (url.protocol !== "https:" || url.username || url.password || url.hash) throw new Error("下载地址须使用 HTTPS，且不含账号密码或片段。");
  return url.href;
}
