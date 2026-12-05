import { appAdmin, manageApps } from "./admin.ts";
import { fail, HttpError, httpsUrl, identifier, integer, json, requireAdmin, text } from "./http.ts";
import type { App, Config, Env, Patch, Release } from "./models.ts";
import type { BootstrapData } from "./protocol.ts";
import { githubWebhook } from "./github.ts";

export type { Env } from "./models.ts";

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    try {
      return await route(request, env);
    } catch (error) {
      const status = error instanceof HttpError ? error.status : 500;
      if (status === 500) console.error("hotupdate request failed", error);
      return Response.json({ code: status, message: error instanceof HttpError ? error.message : "内部错误" }, {
        status, headers: { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" },
      });
    }
  },
} satisfies ExportedHandler<Env>;

async function route(request: Request, env: Env): Promise<Response> {
  const url = new URL(request.url);
  if (request.method === "GET" && url.pathname === "/health") return json({ service: "hotupdate-worker" });
  if (url.pathname !== "/api" && !url.pathname.startsWith("/api/")) {
    if (request.method !== "GET" && request.method !== "HEAD") fail(405, "请求方法不支持");
    return serveAsset(request, env.ASSETS);
  }
  if (url.pathname === "/api/v1/admin/apps") {
    await requireAdmin(request, env.ADMIN_TOKEN);
    return manageApps(request, env.DB);
  }
  const match = /^\/api\/v1\/apps\/([^/]+)\/(.+)$/.exec(url.pathname);
  if (!match) fail(404, "接口不存在；Workers 接口必须指定 appId");
  const appId = identifier(match[1], "appId");
  const path = match[2]!;
  const isAdmin = path.startsWith("admin/");
  if (isAdmin) await requireAdmin(request, env.ADMIN_TOKEN);
  const app = await env.DB.prepare("SELECT * FROM apps WHERE app_id = ?").bind(appId).first<App>();
  if (!app) fail(404, "应用不存在");
  if (isAdmin) return appAdmin(request, env, appId, path.slice(6), url);
  if (path === "webhooks/github") return githubWebhook(request, env.DB, app);
  const channel = identifier(url.searchParams.get("channel") ?? "release", "channel");
  if (request.method === "GET" && path === "bootstrap") return bootstrap(request, env, app, channel, url);
  if (request.method !== "GET" && request.method !== "HEAD") fail(405, "请求方法不支持");
  const apk = /^apk\/(\d+)$/.exec(path);
  if (apk) {
    const version = integer(apk[1], "versionCode");
    const record = await env.DB.prepare(
      "SELECT * FROM releases WHERE app_id = ? AND channel = ? AND version_code = ? AND enabled = 1",
    ).bind(appId, channel, version).first<Release>();
    if (!record) fail(404, "版本不存在");
    if (record.apk_url) return redirect(record.apk_url);
    fail(410, "此版本仅有旧存储文件，已无法下载；请重新发布为 HTTPS 外链");
  }
  const patch = /^patch\/(\d+)\/(\d+)$/.exec(path);
  if (patch) {
    const target = integer(patch[1], "targetVersionCode"), version = integer(patch[2], "patchVersion", 1, 2_147_483_647);
    const record = await env.DB.prepare(
      "SELECT * FROM patches WHERE app_id = ? AND channel = ? AND target_version_code = ? AND patch_version = ? AND enabled = 1",
    ).bind(appId, channel, target, version).first<Patch>();
    if (!record) fail(404, "补丁不存在");
    if (record.patch_url) return redirect(record.patch_url);
    fail(410, "此补丁仅有旧存储文件，已无法下载；请重新发布为 HTTPS 外链");
  }
  return fail(404, "接口不存在");
}

async function serveAsset(request: Request, assets: Fetcher): Promise<Response> {
  const asset = await assets.fetch(request);
  const headers = new Headers(asset.headers);
  headers.set("Content-Security-Policy", [
    // Ant Design 使用运行时样式；脚本仍只允许同源构建产物。
    "default-src 'none'", "script-src 'self'", "style-src 'self' 'unsafe-inline'", "connect-src 'self'",
    "img-src 'self' data:", "base-uri 'none'", "form-action 'self'", "frame-ancestors 'none'",
  ].join("; "));
  headers.set("X-Content-Type-Options", "nosniff");
  headers.set("X-Frame-Options", "DENY");
  headers.set("Referrer-Policy", "no-referrer");
  // 每次访问校验当前部署，避免 HTML 入口引用旧版资源。
  headers.set("Cache-Control", "no-cache");
  return new Response(request.method === "HEAD" ? null : asset.body, {
    status: asset.status, statusText: asset.statusText, headers,
  });
}

function redirect(location: string): Response {
  return new Response(null, { status: 302, headers: { "Location": httpsUrl(location), "Cache-Control": "no-store" } });
}

/** 不把各个 App 的业务 token 当作可信用户身份。独立服务始终使用稳定 deviceId。 */
async function bootstrap(request: Request, env: Env, app: App, channel: string, url: URL): Promise<Response> {
  const versionCode = integer(url.searchParams.get("versionCode"), "versionCode");
  const sdk = integer(url.searchParams.get("sdk"), "sdk", 1, 10_000);
  const deviceId = text(url.searchParams.get("deviceId") ?? "", "deviceId", 256);
  const subject = `device:${deviceId || request.headers.get("CF-Connecting-IP") || "unknown"}`;
  const policy = await env.DB.prepare(
    "SELECT min_supported_version_code, config_version, update_version FROM channels WHERE app_id = ? AND channel = ?",
  ).bind(app.app_id, channel).first<{ min_supported_version_code: number; config_version: number; update_version: number }>();
  const floor = policy?.min_supported_version_code ?? 0;
  const forced = versionCode < floor;
  const snapshot = await bootstrapSnapshot(env, app.app_id, channel, policy?.update_version ?? 0);
  const candidates = snapshot.releases.filter((candidate) => candidate.version_code > versionCode && candidate.min_sdk <= sdk);
  let release: Release | undefined;
  for (const candidate of candidates) {
    if (forced ? candidate.rollout_percent === 100 && candidate.version_code >= floor : await inRollout(candidate, subject)) { release = candidate; break; }
  }
  let patch: Patch | undefined;
  if (!release) {
    for (const candidate of snapshot.patches.filter((item) => item.target_version_code === versionCode)) {
      if (await inRollout(candidate, subject)) { patch = candidate; break; }
    }
  }
  const config = snapshot.config.filter((entry) =>
    (entry.min_version_code === null || entry.min_version_code <= versionCode) &&
    (entry.max_version_code === null || entry.max_version_code >= versionCode));
  const base = downloadBase(request, env, app.app_id, channel);
  const data: BootstrapData = {
    appId: app.app_id,
    packageName: app.package_name,
    update: release ? {
      available: true, forced, minSupportedVersionCode: floor,
      versionCode: release.version_code, versionName: release.version_name,
      apkUrl: release.apk_url || `${base.path}/apk/${release.version_code}${base.query}`,
      apkSize: release.apk_size, apkSha256: release.apk_sha256, releaseNote: release.release_note,
    } : { available: false, forced: false, minSupportedVersionCode: floor },
    patch: patch ? {
      available: true, targetVersionCode: patch.target_version_code, patchVersion: patch.patch_version,
      url: patch.patch_url || `${base.path}/patch/${patch.target_version_code}/${patch.patch_version}${base.query}`,
      size: patch.patch_size, sha256: patch.patch_sha256, note: patch.note,
      activationMode: patch.activation_mode,
    } : { available: false },
    config: Object.fromEntries(config.map((entry) => [entry.key, entry.value])),
    configVersion: policy?.config_version ?? 0,
  };
  return json(data);
}

type BootstrapSnapshot = { releases: Release[]; patches: Patch[]; config: Config[] };

async function bootstrapSnapshot(env: Env, appId: string, channel: string, updateVersion: number): Promise<BootstrapSnapshot> {
  const key = `bootstrap:v1:${encodeURIComponent(appId)}:${encodeURIComponent(channel)}:${updateVersion}`;
  if (env.UPDATE_CACHE) {
    try {
      const cached = await env.UPDATE_CACHE.get(key);
      if (cached) {
        const parsed: unknown = JSON.parse(cached);
        if (isBootstrapSnapshot(parsed)) return parsed;
      }
    } catch {
      // KV is an optimization; fall back to D1 when it is unavailable or contains invalid data.
    }
  }

  const [releases, patches, config] = await Promise.all([
    env.DB.prepare("SELECT * FROM releases WHERE app_id = ? AND channel = ? AND enabled = 1 ORDER BY version_code DESC")
      .bind(appId, channel).all<Release>(),
    env.DB.prepare("SELECT * FROM patches WHERE app_id = ? AND channel = ? AND enabled = 1 ORDER BY target_version_code DESC, patch_version DESC")
      .bind(appId, channel).all<Patch>(),
    env.DB.prepare("SELECT key, value, min_version_code, max_version_code FROM remote_config WHERE app_id = ? AND channel = ? ORDER BY key")
      .bind(appId, channel).all<Config>(),
  ]);
  const snapshot: BootstrapSnapshot = {
    releases: releases.results,
    patches: patches.results,
    config: config.results,
  };
  if (env.UPDATE_CACHE) {
    try {
      await env.UPDATE_CACHE.put(key, JSON.stringify(snapshot), { expirationTtl: 300 });
    } catch {
      // D1 remains authoritative; a cache write failure must not fail update checks.
    }
  }
  return snapshot;
}

function isBootstrapSnapshot(value: unknown): value is BootstrapSnapshot {
  if (!value || typeof value !== "object") return false;
  const snapshot = value as Partial<BootstrapSnapshot>;
  return Array.isArray(snapshot.releases) && Array.isArray(snapshot.patches) && Array.isArray(snapshot.config);
}

async function inRollout(record: { id: number; rollout_percent: number }, subject: string): Promise<boolean> {
  if (record.rollout_percent <= 0) return false;
  if (record.rollout_percent >= 100) return true;
  // SHA-1("id:subject") 前四字节大端取模，与现有 Node 灰度算法一致。
  const digest = await crypto.subtle.digest("SHA-1", new TextEncoder().encode(`${record.id}:${subject}`));
  return new DataView(digest).getUint32(0, false) % 100 < record.rollout_percent;
}

function downloadBase(request: Request, env: Env, appId: string, channel: string) {
  let endpoint = new URL(request.url).origin;
  if (env.PUBLIC_ENDPOINT) {
    try { endpoint = httpsUrl(env.PUBLIC_ENDPOINT).replace(/\/+$/, ""); }
    catch { fail(500, "PUBLIC_ENDPOINT 必须是无凭据、查询或片段的 HTTPS 地址"); }
    if (new URL(endpoint).search) fail(500, "PUBLIC_ENDPOINT 不允许查询参数");
  }
  return { path: `${endpoint}/api/v1/apps/${appId}`, query: channel === "release" ? "" : `?channel=${channel}` };
}
