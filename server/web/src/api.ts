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

export function upload(token: string, path: string, file: File, onProgress: (percent: number) => void, register: (xhr: XMLHttpRequest) => void, unregister: (xhr: XMLHttpRequest) => void): Promise<void> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest(); register(xhr); xhr.open("POST", path); xhr.timeout = 180_000;
    xhr.setRequestHeader("Accept", "application/json"); xhr.setRequestHeader("Authorization", `Bearer ${token}`);
    xhr.upload.onprogress = (event) => { if (event.lengthComputable) onProgress(Math.round(event.loaded / event.total * 100)); };
    xhr.onload = () => {
      let payload: { code?: number; message?: string } | null = null;
      try { payload = JSON.parse(xhr.responseText); } catch { /* 通用错误 */ }
      if (xhr.status >= 200 && xhr.status < 300 && payload?.code === 0) resolve();
      else reject(new ApiError(payload?.message || `上传失败（HTTP ${xhr.status}）`, xhr.status));
    };
    xhr.onerror = () => reject(new Error("上传连接中断，请检查网络后重试。"));
    xhr.ontimeout = () => reject(new Error("上传超时，请重试或改用 HTTPS 外链。"));
    xhr.onabort = () => reject(new DOMException("上传已取消", "AbortError"));
    xhr.onloadend = () => unregister(xhr);
    // 直接发送 File，浏览器自行计算 Content-Length；该请求头不能手动设置。
    xhr.send(file);
  });
}

export async function checksum(file: File): Promise<string> {
  if (!crypto.subtle) throw new Error("浏览器需要 HTTPS 安全连接才能计算文件校验值。");
  return Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", await file.arrayBuffer())), (byte) => byte.toString(16).padStart(2, "0")).join("");
}

export function https(value: string): string {
  let url: URL; try { url = new URL(value); } catch { throw new Error("请填写完整的 HTTPS 下载地址。"); }
  if (url.protocol !== "https:" || url.username || url.password || url.hash) throw new Error("下载地址须使用 HTTPS，且不含账号密码或片段。");
  return url.href;
}
