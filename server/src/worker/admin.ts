import { upload } from "./files.ts";
import { bodyObject, fail, flag, httpsUrl, identifier, integer, json, sha256, text } from "./http.ts";
import type { App, Config, Env, Patch, Release } from "./models.ts";
import { manageGithub } from "./github.ts";

export async function manageApps(request: Request, db: D1Database): Promise<Response> {
  if (request.method === "GET") {
    return json((await db.prepare("SELECT * FROM apps ORDER BY app_id").all<App>()).results);
  }
  if (request.method !== "POST") fail(405, "请求方法不支持");
  const body = await bodyObject(request);
  const appId = identifier(body.appId, "appId");
  const name = text(body.name, "name", 128).trim();
  const packageName = text(body.packageName, "packageName", 255);
  if (!name || packageName.trim() !== packageName || !/^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/.test(packageName)) {
    fail(400, "name/packageName 不合法");
  }
  const result = await db.prepare(
    `INSERT INTO apps(app_id, name, package_name, created_at) VALUES(?, ?, ?, ?)
     ON CONFLICT(app_id) DO UPDATE SET name = excluded.name WHERE apps.package_name = excluded.package_name`,
  ).bind(appId, name, packageName, Date.now()).run();
  if (!result.meta.changes) fail(409, "appId 已绑定其他包名；请为不同应用注册新的 appId");
  return json(await db.prepare("SELECT * FROM apps WHERE app_id = ?").bind(appId).first<App>(), 201);
}

export async function appAdmin(request: Request, env: Env, appId: string, path: string, url: URL): Promise<Response> {
  if (path === "github") return manageGithub(request, env.DB, appId);
  if (request.method === "GET") {
    const channel = identifier(url.searchParams.get("channel") ?? "release", "channel");
    if (path === "policy") {
      const policy = await env.DB.prepare(
        "SELECT min_supported_version_code, config_version FROM channels WHERE app_id = ? AND channel = ?",
      ).bind(appId, channel).first<{ min_supported_version_code: number; config_version: number }>();
      return json({
        minSupportedVersionCode: policy?.min_supported_version_code ?? 0,
        configVersion: policy?.config_version ?? 0,
      });
    }
    if (path === "releases") return json((await env.DB.prepare(
      "SELECT * FROM releases WHERE app_id = ? AND channel = ? ORDER BY version_code DESC",
    ).bind(appId, channel).all<Release>()).results);
    if (path === "patches") return json((await env.DB.prepare(
      "SELECT * FROM patches WHERE app_id = ? AND channel = ? ORDER BY target_version_code DESC, patch_version DESC",
    ).bind(appId, channel).all<Patch>()).results);
    if (path === "config") return json((await env.DB.prepare(
      "SELECT key, value, min_version_code, max_version_code FROM remote_config WHERE app_id = ? AND channel = ? ORDER BY key",
    ).bind(appId, channel).all<Config>()).results);
    return fail(404, "管理接口不存在");
  }
  if (request.method !== "POST") fail(405, "请求方法不支持");
  if (path === "releases" || path === "patches") {
    const params: Record<string, unknown> = Object.fromEntries(url.searchParams);
    if (params.enabled !== undefined) {
      if (params.enabled !== "true" && params.enabled !== "false") fail(400, "enabled 不合法");
      params.enabled = params.enabled === "true";
    }
    return path === "releases" ? publishRelease(request, env, appId, params, false) : publishPatch(request, env, appId, params, false);
  }
  const body = await bodyObject(request);
  const channel = identifier(body.channel ?? "release", "channel");
  switch (path) {
    case "releases/link": return publishRelease(request, env, appId, body, true);
    case "patches/link": return publishPatch(request, env, appId, body, true);
    case "rollout": {
      const versionCode = integer(body.versionCode, "versionCode");
      const percent = integer(body.percent, "percent", 0, 100);
      const enabled = body.enabled === undefined ? null : flag(body.enabled);
      await changed(env.DB.prepare(
        "UPDATE releases SET rollout_percent = ?, enabled = COALESCE(?, enabled) WHERE app_id = ? AND channel = ? AND version_code = ?",
      ).bind(percent, enabled, appId, channel, versionCode));
      return json(null);
    }
    case "patch-rollout": {
      const target = integer(body.targetVersionCode, "targetVersionCode"), version = integer(body.patchVersion, "patchVersion", 1, 2_147_483_647);
      const percent = integer(body.percent, "percent", 0, 100);
      const enabled = body.enabled === undefined ? null : flag(body.enabled);
      await changed(env.DB.prepare(
        "UPDATE patches SET rollout_percent = ?, enabled = COALESCE(?, enabled) WHERE app_id = ? AND channel = ? AND target_version_code = ? AND patch_version = ?",
      ).bind(percent, enabled, appId, channel, target, version));
      return json(null);
    }
    case "min-version": {
      const version = integer(body.versionCode, "versionCode", 0);
      if (version > 0) {
        const available = await env.DB.prepare(
          "SELECT id FROM releases WHERE app_id = ? AND channel = ? AND enabled = 1 AND rollout_percent = 100 AND version_code >= ? LIMIT 1",
        ).bind(appId, channel, version).first();
        if (!available) fail(409, "设置强更下限前，须先发布并全量放开满足下限的整包");
      }
      await env.DB.prepare(
        `INSERT INTO channels(app_id, channel, min_supported_version_code) VALUES(?, ?, ?)
         ON CONFLICT(app_id, channel) DO UPDATE SET min_supported_version_code = excluded.min_supported_version_code`,
      ).bind(appId, channel, version).run();
      return json(null);
    }
    case "releases/edit": {
      const version = integer(body.versionCode, "versionCode");
      const record = await env.DB.prepare(
        "SELECT * FROM releases WHERE app_id = ? AND channel = ? AND version_code = ?",
      ).bind(appId, channel, version).first<Release>();
      if (!record) fail(404, "版本不存在");
      const note = body.releaseNote === undefined ? record.release_note : text(body.releaseNote, "releaseNote");
      const link = body.apkUrl === undefined ? record.apk_url : body.apkUrl === "" ? "" : httpsUrl(body.apkUrl);
      if (!link && !record.apk_file) fail(400, "外链版本没有 R2 安装包，不能清空 apkUrl");
      await env.DB.prepare(
        "UPDATE releases SET release_note = ?, apk_url = ? WHERE app_id = ? AND channel = ? AND version_code = ?",
      ).bind(note, link, appId, channel, version).run();
      return json(null);
    }
    case "config": return setConfig(env.DB, appId, channel, body);
    default: return fail(404, "管理接口不存在");
  }
}

async function publishRelease(request: Request, env: Env, appId: string, body: Record<string, unknown>, external: boolean) {
  const channel = identifier(body.channel ?? "release", "channel");
  const version = integer(body.versionCode, "versionCode");
  const versionName = text(body.versionName, "versionName", 128).trim();
  if (!versionName) fail(400, "versionName 必填");
  const checksum = sha256(body.sha256);
  const minSdk = integer(body.minSdk ?? 24, "minSdk", 1, 10_000);
  const rollout = integer(body.rollout ?? 0, "rollout", 0, 100);
  const enabled = flag(body.enabled);
  const note = text((external ? body.releaseNote : body.note) ?? "", "releaseNote");
  const link = external ? httpsUrl(body.apkUrl) : "";
  let size = external ? integer(body.apkSize ?? 0, "apkSize", 0) : 0;
  const key = external ? "" : `apps/${appId}/${channel}/releases/${version}/${checksum}.apk`;
  const existing = await env.DB.prepare(
    "SELECT apk_sha256 FROM releases WHERE app_id = ? AND channel = ? AND version_code = ?",
  ).bind(appId, channel, version).first<{ apk_sha256: string }>();
  if (existing && existing.apk_sha256 !== checksum) fail(409, "同一版本的文件不可替换，请增加 versionCode");
  if (!external) size = await upload(env.FILES, request, key, checksum);
  const result = await env.DB.prepare(
    `INSERT INTO releases(app_id, channel, version_code, version_name, apk_file, apk_url, apk_size, apk_sha256,
       release_note, rollout_percent, min_sdk, enabled, published_at) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
     ON CONFLICT(app_id, channel, version_code) DO UPDATE SET
       version_name = excluded.version_name, apk_file = CASE WHEN excluded.apk_file = '' THEN releases.apk_file ELSE excluded.apk_file END,
       apk_url = excluded.apk_url, apk_size = excluded.apk_size, release_note = excluded.release_note,
       min_sdk = excluded.min_sdk, enabled = excluded.enabled
     WHERE releases.apk_sha256 = excluded.apk_sha256`,
  ).bind(appId, channel, version, versionName, key, link, size, checksum, note, rollout, minSdk, enabled, Date.now()).run();
  if (!result.meta.changes) fail(409, "同一版本的文件不可替换，请增加 versionCode");
  return json(null, 201);
}

async function publishPatch(request: Request, env: Env, appId: string, body: Record<string, unknown>, external: boolean) {
  const channel = identifier(body.channel ?? "release", "channel");
  // Android 补丁版本以 Int 存储；超出范围会在 optInt 解析时截断。
  const target = integer(body.targetVersionCode, "targetVersionCode"), version = integer(body.patchVersion, "patchVersion", 1, 2_147_483_647);
  const checksum = sha256(body.sha256);
  const rollout = integer(body.rollout ?? 0, "rollout", 0, 100);
  const enabled = flag(body.enabled);
  const note = text(body.note ?? "", "note");
  const link = external ? httpsUrl(body.patchUrl) : "";
  let size = external ? integer(body.patchSize ?? 0, "patchSize", 0) : 0;
  const key = external ? "" : `apps/${appId}/${channel}/patches/${target}/${version}/${checksum}.apk`;
  const existing = await env.DB.prepare(
    "SELECT patch_sha256 FROM patches WHERE app_id = ? AND channel = ? AND target_version_code = ? AND patch_version = ?",
  ).bind(appId, channel, target, version).first<{ patch_sha256: string }>();
  if (existing && existing.patch_sha256 !== checksum) fail(409, "同一补丁的文件不可替换，请增加 patchVersion");
  if (!external) size = await upload(env.FILES, request, key, checksum);
  const result = await env.DB.prepare(
    `INSERT INTO patches(app_id, channel, target_version_code, patch_version, patch_file, patch_url, patch_size,
       patch_sha256, note, rollout_percent, enabled, published_at) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
     ON CONFLICT(app_id, channel, target_version_code, patch_version) DO UPDATE SET
       patch_file = CASE WHEN excluded.patch_file = '' THEN patches.patch_file ELSE excluded.patch_file END,
       patch_url = excluded.patch_url, patch_size = excluded.patch_size, note = excluded.note, enabled = excluded.enabled
     WHERE patches.patch_sha256 = excluded.patch_sha256`,
  ).bind(appId, channel, target, version, key, link, size, checksum, note, rollout, enabled, Date.now()).run();
  if (!result.meta.changes) fail(409, "同一补丁的文件不可替换，请增加 patchVersion");
  return json(null, 201);
}

async function setConfig(db: D1Database, appId: string, channel: string, body: Record<string, unknown>) {
  const key = text(body.key, "key", 128);
  if (!key.trim() || body.value === undefined) fail(400, "key/value 必填；删除传 value:null");
  const min = body.minVersionCode === undefined ? null : integer(body.minVersionCode, "minVersionCode", 0);
  const max = body.maxVersionCode === undefined ? null : integer(body.maxVersionCode, "maxVersionCode", 0);
  if (min !== null && max !== null && min > max) fail(400, "版本范围不合法");
  const update = body.value === null
    ? db.prepare("DELETE FROM remote_config WHERE app_id = ? AND channel = ? AND key = ?").bind(appId, channel, key)
    : db.prepare(
      `INSERT INTO remote_config(app_id, channel, key, value, min_version_code, max_version_code) VALUES(?, ?, ?, ?, ?, ?)
       ON CONFLICT(app_id, channel, key) DO UPDATE SET value = excluded.value,
         min_version_code = excluded.min_version_code, max_version_code = excluded.max_version_code`,
    ).bind(appId, channel, key, typeof body.value === "string" ? body.value : JSON.stringify(body.value), min, max);
  // 与 revision 一起原子提交；删除最后一个键也会递增，客户端才能清掉旧缓存。
  await db.batch([
    update,
    db.prepare(
      `INSERT INTO channels(app_id, channel, config_version) VALUES(?, ?, 1)
       ON CONFLICT(app_id, channel) DO UPDATE SET config_version = channels.config_version + 1`,
    ).bind(appId, channel),
  ]);
  return json(null);
}

async function changed(statement: D1PreparedStatement) {
  const result = await statement.run();
  if (!result.meta.changes) fail(404, "版本或补丁不存在");
}
