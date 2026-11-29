export class HttpError extends Error {
  readonly status: number;
  constructor(status: number, message: string) { super(message); this.status = status; }
}

export function json(data: unknown, status = 200): Response {
  return Response.json({ code: 0, message: "ok", data }, {
    status, headers: { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" },
  });
}

export function fail(status: number, message: string): never { throw new HttpError(status, message); }

export const identifierPattern = /^[a-z0-9][a-z0-9._-]{0,63}$/;
export function identifier(value: unknown, label: string): string {
  if (typeof value !== "string" || value.trim() !== value || !identifierPattern.test(value)) fail(400, `${label} 不合法`);
  return value;
}

export function integer(value: unknown, label: string, min = 1, max = Number.MAX_SAFE_INTEGER): number {
  // 查询参数是字符串；不接受空白、指数或小数来隐式改变版本号。
  if (typeof value === "string" && (value.trim() !== value || !/^\d+$/.test(value))) fail(400, `${label} 不合法`);
  if (typeof value !== "string" && typeof value !== "number") fail(400, `${label} 不合法`);
  const parsed = Number(value);
  if (!Number.isSafeInteger(parsed) || parsed < min || parsed > max) fail(400, `${label} 不合法`);
  return parsed;
}

export function text(value: unknown, label: string, max = 16_384): string {
  if (typeof value !== "string" || value.length > max) fail(400, `${label} 必须是长度不超过 ${max} 的字符串`);
  return value;
}

export function flag(value: unknown, fallback = true): number {
  if (value === undefined) return fallback ? 1 : 0;
  if (value !== true && value !== false) fail(400, "enabled 必须是布尔值");
  return value ? 1 : 0;
}

export function sha256(value: unknown): string {
  if (typeof value !== "string" || value.length !== 64 || !/^[a-fA-F0-9]{64}$/.test(value)) fail(400, "sha256 必须是 64 位十六进制校验值");
  return value.toLowerCase();
}

export function httpsUrl(value: unknown): string {
  const raw = text(value, "下载地址", 4096);
  try {
    const url = new URL(raw);
    if (url.protocol === "https:" && !url.username && !url.password && !url.hash) return url.href;
  } catch { /* 转换为统一的输入错误 */ }
  return fail(400, "下载地址必须是无凭据、片段的 HTTPS 地址");
}

export async function bodyObject(request: Request): Promise<Record<string, unknown>> {
  const length = request.headers.get("content-length");
  if (length && Number(length) > 65_536) fail(413, "JSON 请求体过大");
  // 管理 JSON 也限量读取，避免未知 Content-Length 时把整个大文件读入内存。
  const reader = request.body?.getReader();
  if (!reader) return fail(400, "JSON 请求体必填");
  const chunks: Uint8Array[] = [];
  let total = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > 65_536) { await reader.cancel(); fail(413, "JSON 请求体过大"); }
      chunks.push(value);
    }
  } finally { reader.releaseLock(); }
  const bytes = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.byteLength; }
  let parsed: unknown;
  try { parsed = JSON.parse(new TextDecoder().decode(bytes)); } catch { return fail(400, "JSON 不合法"); }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) fail(400, "请求体必须是 JSON 对象");
  return parsed as Record<string, unknown>;
}

export async function requireAdmin(request: Request, secret: string | undefined): Promise<void> {
  if (!secret) fail(401, "管理接口未启用");
  const auth = request.headers.get("Authorization") ?? "";
  // 对摘要做恒定长度比较，避免把管理员 secret 的前缀逐字符暴露。
  const digest = async (s: string) => new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s)));
  const [actual, expected] = await Promise.all([digest(auth), digest(`Bearer ${secret}`)]);
  let different = 0;
  for (let i = 0; i < actual.length; i++) different |= actual[i]! ^ expected[i]!;
  if (different !== 0) fail(401, "管理员令牌无效");
}
