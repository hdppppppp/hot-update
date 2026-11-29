import { fail, integer } from "./http.ts";

/** 保持低于 Cloudflare Free/Pro 的 100 MB 请求体上限；更大的 APK 使用外链登记。 */
export const MAX_UPLOAD_BYTES = 90 * 1024 * 1024;

export async function upload(bucket: R2Bucket, request: Request, key: string, checksum: string): Promise<number> {
  const length = request.headers.get("Content-Length");
  if (length === null) fail(411, "上传必须提供 Content-Length；大文件可先上传对象存储再登记外链");
  const size = integer(length, "Content-Length", 1);
  if (size > MAX_UPLOAD_BYTES) fail(413, "直接上传最多 90 MiB，请使用外链登记");
  if (!request.body) fail(400, "文件不能为空");
  try {
    // R2 校验流的 SHA-256。不要在 Worker 中 arrayBuffer() 整个 APK（128 MB 内存限制）。
    await bucket.put(key, request.body, {
      sha256: checksum,
      httpMetadata: { contentType: "application/vnd.android.package-archive" },
    });
  } catch (error) {
    if (error instanceof Error && /checksum|digest|length|size|sha-?256/i.test(error.message)) {
      return fail(400, "上传长度或 sha256 校验失败");
    }
    throw error;
  }
  return size;
}

type ByteRange = { offset: number; length: number };

function rangeOf(header: string, size: number): ByteRange | null {
  const match = /^bytes=(\d*)-(\d*)$/.exec(header);
  if (!match || (!match[1] && !match[2]) || size === 0) return null;
  if (!match[1]) {
    const suffix = Number(match[2]);
    if (!Number.isSafeInteger(suffix) || suffix <= 0) return null;
    const length = Math.min(suffix, size);
    return { offset: size - length, length };
  }
  const offset = Number(match[1]);
  const end = match[2] ? Math.min(Number(match[2]), size - 1) : size - 1;
  if (!Number.isSafeInteger(offset) || !Number.isSafeInteger(end) || offset >= size || end < offset) return null;
  return { offset, length: end - offset + 1 };
}

export async function download(bucket: R2Bucket, request: Request, key: string, checksum: string): Promise<Response> {
  const object = await bucket.head(key);
  if (!object) fail(404, "文件缺失");
  const etag = `"${checksum}"`;
  const headers = new Headers({
    "ETag": etag,
    "Accept-Ranges": "bytes",
    "Content-Type": "application/vnd.android.package-archive",
    "Cache-Control": "private, no-cache",
    "X-Content-Type-Options": "nosniff",
  });
  // 每次都先通过 D1 的 enabled 状态检查，因此下架后的文件不会从此路由继续分发。
  const condition = request.headers.get("If-None-Match");
  if (condition?.split(",").some((entry) => ["*", etag, `W/${etag}`].includes(entry.trim()))) {
    return new Response(null, { status: 304, headers });
  }
  if (request.method === "HEAD") {
    headers.set("Content-Length", String(object.size));
    return new Response(null, { headers });
  }
  const rawRange = request.headers.get("Range");
  const ifRange = request.headers.get("If-Range");
  let range: ByteRange | undefined;
  if (rawRange && (!ifRange || ifRange === etag)) {
    const parsed = rangeOf(rawRange, object.size);
    if (!parsed) {
      headers.set("Content-Range", `bytes */${object.size}`);
      return new Response(null, { status: 416, headers });
    }
    range = parsed;
    headers.set("Content-Range", `bytes ${range.offset}-${range.offset + range.length - 1}/${object.size}`);
  }
  const body = await bucket.get(key, range ? { range } : undefined);
  if (!body) fail(404, "文件缺失");
  headers.set("Content-Length", String(range?.length ?? body.size));
  return new Response(body.body, { status: range ? 206 : 200, headers });
}
