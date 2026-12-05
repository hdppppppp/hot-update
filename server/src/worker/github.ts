import { bodyObject, fail, flag, HttpError, identifier, integer, json, sha256, text } from "./http.ts";
import type { App } from "./models.ts";

type Integration = {
  app_id: string; repository: string; secret: string; enabled: number;
  release_channel: string; prerelease_channel: string; rollout_percent: number; revision: string;
};
type Delivery = { payload_sha256: string; status: "synced" | "failed" };
type Asset = { name: string; url: string; size: number; digest?: string };
type Publication = {
  kind: "release" | "patch"; version: number; target?: number; name?: string; minSdk?: number;
  asset: Asset; checksum: string; note: string; activationMode?: "immediate" | "restart";
};
const repoPattern = /^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,38})\/[a-zA-Z0-9_.-]{1,100}$/;
const webhookPath = (appId: string) => `/api/v1/apps/${appId}/webhooks/github`;
const encoder = new TextEncoder();

export async function manageGithub(request: Request, db: D1Database, appId: string): Promise<Response> {
  if (request.method === "POST") {
    const body = await bodyObject(request);
    const repository = text(body.repository, "GitHub 仓库", 140).trim().toLowerCase();
    if (!repoPattern.test(repository) || repository.split("/")[1] === "." || repository.split("/")[1] === "..") fail(400, "仓库格式应为 owner/repo");
    const previous = await integration(db, appId);
    const secret = body.secret === undefined ? previous?.secret : text(body.secret, "Webhook Secret", 256);
    if (!secret || secret.length < 32 || secret.trim() !== secret) fail(400, "Webhook Secret 至少 32 字符，且不能包含首尾空白");
    const releaseChannel = identifier(body.releaseChannel ?? "release", "releaseChannel");
    const prereleaseChannel = identifier(body.prereleaseChannel ?? "beta", "prereleaseChannel");
    const rollout = integer(body.rollout ?? 0, "rollout", 0, 100);
    const enabled = flag(body.enabled, false);
    await db.prepare(
      `INSERT INTO github_integrations(app_id, repository, secret, enabled, release_channel, prerelease_channel, rollout_percent, revision)
       VALUES(?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(app_id) DO UPDATE SET repository = excluded.repository,
       secret = excluded.secret, enabled = excluded.enabled, release_channel = excluded.release_channel,
       prerelease_channel = excluded.prerelease_channel, rollout_percent = excluded.rollout_percent, revision = excluded.revision`,
    ).bind(appId, repository, secret, enabled, releaseChannel, prereleaseChannel, rollout, crypto.randomUUID()).run();
  } else if (request.method !== "GET") fail(405, "请求方法不支持");
  const config = await integration(db, appId);
  const deliveries = (await db.prepare(
    `SELECT delivery_id AS deliveryId, release_tag AS releaseTag, status, message, created_at AS createdAt
     FROM github_deliveries WHERE app_id = ? ORDER BY created_at DESC LIMIT 10`,
  ).bind(appId).all()).results;
  return json({
    repository: config?.repository ?? "", enabled: Boolean(config?.enabled),
    releaseChannel: config?.release_channel ?? "release", prereleaseChannel: config?.prerelease_channel ?? "beta",
    rollout: config?.rollout_percent ?? 0, hasSecret: Boolean(config?.secret), webhookPath: webhookPath(appId), deliveries,
  });
}

export async function githubWebhook(request: Request, db: D1Database, app: App): Promise<Response> {
  if (request.method !== "POST") fail(405, "请求方法不支持");
  const config = await integration(db, app.app_id);
  if (!config?.enabled) fail(404, "GitHub 同步未启用");
  const raw = await readBytes(request, 1_048_576);
  const signature = /^sha256=([a-f0-9]{64})$/i.exec(request.headers.get("X-Hub-Signature-256") ?? "");
  if (!signature) fail(401, "GitHub 签名缺失或格式错误");
  const key = await crypto.subtle.importKey("raw", encoder.encode(config.secret), { name: "HMAC", hash: "SHA-256" }, false, ["verify"]);
  const signed = Uint8Array.from(signature[1]!.match(/../g)!, (part) => parseInt(part, 16));
  if (!await crypto.subtle.verify("HMAC", key, signed, raw)) fail(401, "GitHub 签名无效");
  const payload = parseObject(raw, "Webhook");
  const repository = object(payload.repository, "repository");
  if (typeof repository.full_name !== "string" || repository.full_name.toLowerCase() !== config.repository) fail(403, "GitHub 仓库与当前应用绑定不符");
  if (repository.private !== false) fail(400, "只支持公开仓库的 Release 下载资产");
  const event = request.headers.get("X-GitHub-Event");
  if (event === "ping") return json({ status: "pong" });
  if (event !== "release" || payload.action !== "published") return json({ status: "ignored" });
  const release = object(payload.release, "release");
  if (release.draft !== false) return json({ status: "ignored", reason: "draft" });
  if (typeof release.prerelease !== "boolean") fail(400, "release.prerelease 必须是布尔值");
  integer(release.id, "release.id");
  const tag = text(release.tag_name, "release.tag_name", 256);
  if (!tag.trim()) fail(400, "Release 标签不能为空");
  const deliveryId = text(request.headers.get("X-GitHub-Delivery"), "X-GitHub-Delivery", 128);
  if (!/^[a-zA-Z0-9_-]{1,128}$/.test(deliveryId)) fail(400, "X-GitHub-Delivery 不合法");
  const payloadHash = hex(await crypto.subtle.digest("SHA-256", raw));
  const previous = await delivery(db, app.app_id, deliveryId);
  if (previous && previous.payload_sha256 !== payloadHash) fail(409, "相同 Delivery ID 的内容不可改变");
  if (previous?.status === "synced") return json({ status: "synced", duplicate: true });
  try {
    const assets = releaseAssets(release.assets, config.repository, tag);
    const manifestAsset = assets.get("hotupdate.json");
    if (!manifestAsset) fail(422, "Release 缺少 hotupdate.json；需在发布前上传完整更新清单和资产");
    if (manifestAsset.size > 65_536) fail(413, "更新清单过大");
    const manifest = await fetchManifest(manifestAsset);
    const publications = parseManifest(manifest, assets, app, release.body);
    const channel = release.prerelease ? config.prerelease_channel : config.release_channel;
    // 先反馈可读冲突；事务中的 NOT NULL 约束同时防止并发同版本替换。
    await checkConflicts(db, app.app_id, channel, publications);
    const message = `${channel}：已同步 ${publications.filter((item) => item.kind === "release").length} 个整包、${publications.filter((item) => item.kind === "patch").length} 个补丁`;
    const receipt = db.prepare(
      `INSERT INTO github_deliveries(app_id, delivery_id, payload_sha256, release_tag, status, message, created_at)
       VALUES((SELECT app_id FROM github_integrations WHERE app_id = ? AND revision = ? AND enabled = 1), ?, ?, ?, 'synced', ?, ?)
       ON CONFLICT(app_id, delivery_id) DO UPDATE SET
       payload_sha256 = CASE WHEN github_deliveries.payload_sha256 = excluded.payload_sha256 THEN excluded.payload_sha256 ELSE NULL END,
       status = 'synced', message = excluded.message, created_at = excluded.created_at`,
    ).bind(app.app_id, config.revision, deliveryId, payloadHash, tag, message, Date.now());
    const updateVersion = db.prepare(
      `INSERT INTO channels(app_id, channel, update_version) VALUES(?, ?, 1)
       ON CONFLICT(app_id, channel) DO UPDATE SET update_version = channels.update_version + 1`,
    ).bind(app.app_id, channel);
    try {
      await db.batch([receipt, ...publications.map((item) => insertPublication(db, app.app_id, channel, config.rollout_percent, item)), updateVersion]);
    } catch (error) {
      const current = await integration(db, app.app_id);
      if (!current?.enabled || current.revision !== config.revision) fail(409, "同步配置已改变，请重新投递");
      await checkConflicts(db, app.app_id, channel, publications);
      const concurrent = await delivery(db, app.app_id, deliveryId);
      if (concurrent && concurrent.payload_sha256 !== payloadHash) fail(409, "相同 Delivery ID 的内容不可改变");
      throw error;
    }
    return json({ status: "synced", channel, publications: publications.length });
  } catch (error) {
    const message = error instanceof HttpError ? error.message : "同步失败，请稍后在 GitHub 重新投递";
    // 失败不占用成功去重标记，修复资产后可使用相同 Delivery ID 重试。
    await db.prepare(
      `INSERT INTO github_deliveries(app_id, delivery_id, payload_sha256, release_tag, status, message, created_at)
       VALUES(?, ?, ?, ?, 'failed', ?, ?) ON CONFLICT(app_id, delivery_id) DO UPDATE SET
       message = excluded.message, created_at = excluded.created_at
       WHERE github_deliveries.status = 'failed' AND github_deliveries.payload_sha256 = excluded.payload_sha256`,
    ).bind(app.app_id, deliveryId, payloadHash, tag, message, Date.now()).run();
    throw error;
  }
}

function integration(db: D1Database, appId: string) {
  return db.prepare("SELECT * FROM github_integrations WHERE app_id = ?").bind(appId).first<Integration>();
}
function delivery(db: D1Database, appId: string, id: string) {
  return db.prepare("SELECT payload_sha256, status FROM github_deliveries WHERE app_id = ? AND delivery_id = ?").bind(appId, id).first<Delivery>();
}
function object(value: unknown, label: string): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) fail(400, `${label} 必须是 JSON 对象`);
  return value as Record<string, unknown>;
}
function parseObject(raw: Uint8Array, label: string) {
  let value: unknown;
  try { value = JSON.parse(new TextDecoder("utf-8", { fatal: true, ignoreBOM: false }).decode(raw)); } catch { return fail(400, `${label} JSON 不合法`); }
  return object(value, label);
}
function hex(bytes: ArrayBuffer): string { return Array.from(new Uint8Array(bytes), (byte) => byte.toString(16).padStart(2, "0")).join(""); }

async function readBytes(source: Request | Response, limit: number): Promise<Uint8Array<ArrayBuffer>> {
  const length = source.headers.get("Content-Length");
  if (length && Number(length) > limit) { await source.body?.cancel(); fail(413, "请求或更新清单过大"); }
  const reader = source.body?.getReader();
  if (!reader) fail(400, "请求或更新清单为空");
  const chunks: Uint8Array[] = []; let size = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      size += value.byteLength;
      if (size > limit) { await reader.cancel(); fail(413, "请求或更新清单过大"); }
      chunks.push(value);
    }
  } finally { reader.releaseLock(); }
  const bytes = new Uint8Array(size); let offset = 0;
  for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.byteLength; }
  return bytes;
}

function releaseAssets(value: unknown, repository: string, tag: string): Map<string, Asset> {
  if (!Array.isArray(value) || value.length > 1000) fail(400, "release.assets 不合法");
  const assets = new Map<string, Asset>();
  for (const entry of value) {
    const asset = object(entry, "asset");
    const name = text(asset.name, "asset.name", 255);
    if (!name || /[/\\\x00-\x1f]/.test(name) || name === "." || name === ".." || assets.has(name)) fail(400, "Release 资产名称重复或不合法");
    const raw = text(asset.browser_download_url, "asset.browser_download_url", 4096);
    let valid = false;
    try {
      const url = new URL(raw);
      const prefix = `/${repository}/releases/download/`;
      const path = url.pathname;
      const last = path.lastIndexOf("/");
      valid = url.protocol === "https:" && url.hostname === "github.com" && !url.port && !url.username && !url.password && !url.search && !url.hash &&
        path.slice(0, prefix.length).toLowerCase() === prefix &&
        decodeURIComponent(path.slice(prefix.length, last)) === tag && decodeURIComponent(path.slice(last + 1)) === name;
    } catch { /* 只允许本次 Release 的公开下载地址。 */ }
    if (!valid) fail(400, "资产地址必须属于当前 GitHub 仓库和 Release");
    if (asset.state !== "uploaded") fail(422, "Release 资产尚未上传完成");
    const digest = typeof asset.digest === "string" && /^sha256:[a-f0-9]{64}$/i.test(asset.digest) ? asset.digest.slice(7).toLowerCase() : undefined;
    assets.set(name, { name, url: raw, size: integer(asset.size, "asset.size"), digest });
  }
  return assets;
}

async function fetchManifest(asset: Asset): Promise<Record<string, unknown>> {
  let url = asset.url;
  const signal = AbortSignal.timeout(10_000);
  try {
    for (let redirects = 0; redirects <= 3; redirects++) {
      const response = await fetch(url, { redirect: "manual", signal, headers: { Accept: "application/octet-stream", "User-Agent": "hotupdate-server" } });
      if ([301, 302, 303, 307, 308].includes(response.status)) {
        const location = response.headers.get("Location");
        await response.body?.cancel();
        if (!location) fail(502, "GitHub 清单重定向无效");
        const next = new URL(location, url);
        if (next.protocol !== "https:" || next.port || next.username || next.password || next.hash || !["release-assets.githubusercontent.com", "objects.githubusercontent.com"].includes(next.hostname)) fail(502, "GitHub 清单重定向地址不受支持");
        url = next.href;
        continue;
      }
      if (!response.ok) { await response.body?.cancel(); fail(502, "无法下载 hotupdate.json，请检查 Release 资产是否公开"); }
      const bytes = await readBytes(response, 65_536);
      if (asset.digest && hex(await crypto.subtle.digest("SHA-256", bytes)) !== asset.digest) fail(400, "hotupdate.json 与 GitHub 资产摘要不符");
      return parseObject(bytes, "hotupdate.json");
    }
    return fail(502, "GitHub 清单重定向次数过多");
  } catch (error) {
    if (error instanceof HttpError) throw error;
    return fail(502, "下载 hotupdate.json 失败或超时，请重新投递");
  }
}

function parseManifest(manifest: Record<string, unknown>, assets: Map<string, Asset>, app: App, releaseBody: unknown): Publication[] {
  if (manifest.schemaVersion !== 1) fail(400, "hotupdate.json 的 schemaVersion 必须为 1");
  if (manifest.appId !== app.app_id || manifest.packageName !== app.package_name) fail(403, "更新清单的 appId/packageName 与当前应用不符");
  const publications: Publication[] = [];
  const defaultNote = typeof releaseBody === "string" ? releaseBody.slice(0, 16_384) : "";
  const assetFor = (item: Record<string, unknown>, patch: boolean) => {
    const name = text(item.asset, "asset", 255);
    const asset = assets.get(name);
    if (!asset || !(patch ? /\.(apk|zip|dex|jar)$/i : /\.apk$/i).test(name)) fail(400, "清单引用的安装包或补丁资产不存在，或扩展名不支持");
    const checksum = sha256(item.sha256 ?? asset.digest);
    if (asset.digest && asset.digest !== checksum) fail(400, "清单 SHA-256 与 GitHub 资产摘要不符");
    return { asset, checksum };
  };
  if (manifest.release !== undefined) {
    const item = object(manifest.release, "release");
    const name = text(item.versionName, "versionName", 128).trim();
    if (!name) fail(400, "versionName 必填");
    publications.push({ kind: "release", version: integer(item.versionCode, "versionCode"), name,
      minSdk: integer(item.minSdk ?? 24, "minSdk", 1, 10_000), ...assetFor(item, false), note: text(item.releaseNote ?? defaultNote, "releaseNote") });
  }
  if (manifest.patches !== undefined) {
    if (!Array.isArray(manifest.patches) || manifest.patches.length > 20) fail(400, "patches 必须是最多 20 个补丁的数组");
    for (const entry of manifest.patches) {
      const item = object(entry, "patch");
      const activationMode = item.activationMode ?? "immediate";
      if (activationMode !== "immediate" && activationMode !== "restart") fail(400, "patch.activationMode 必须是 immediate 或 restart");
      publications.push({ kind: "patch", target: integer(item.targetVersionCode, "targetVersionCode"),
        version: integer(item.patchVersion, "patchVersion", 1, 2_147_483_647), ...assetFor(item, true),
        note: text(item.note ?? defaultNote, "note"), activationMode });
    }
  }
  if (!publications.length) fail(400, "更新清单至少需要一个整包或补丁");
  const keys = publications.map((item) => `${item.kind}:${item.target ?? ""}:${item.version}`);
  if (new Set(keys).size !== keys.length) fail(400, "清单含重复版本或补丁");
  return publications;
}

async function checkConflicts(db: D1Database, appId: string, channel: string, publications: Publication[]) {
  for (const item of publications) {
    const statement = item.kind === "release"
      ? db.prepare("SELECT apk_sha256 AS checksum FROM releases WHERE app_id = ? AND channel = ? AND version_code = ?").bind(appId, channel, item.version)
      : db.prepare("SELECT patch_sha256 AS checksum, activation_mode FROM patches WHERE app_id = ? AND channel = ? AND target_version_code = ? AND patch_version = ?").bind(appId, channel, item.target!, item.version);
    const existing = await statement.first<{ checksum: string; activation_mode?: "immediate" | "restart" }>();
    if (existing && existing.checksum !== item.checksum) fail(409, "同版本的文件不可替换，请增加 versionCode 或 patchVersion");
    if (item.kind === "patch" && existing?.activation_mode && existing.activation_mode !== (item.activationMode ?? "immediate")) {
      fail(409, "补丁生效方式不可变更，请增加 patchVersion");
    }
  }
}

function insertPublication(db: D1Database, appId: string, channel: string, rollout: number, item: Publication) {
  // 同 SHA 只保留原值，绝不覆盖管理员已经更改的放量、启停、说明和下载地址。
  if (item.kind === "release") return db.prepare(
    `INSERT INTO releases(app_id, channel, version_code, version_name, apk_url, apk_size, apk_sha256, release_note, rollout_percent, min_sdk, enabled, published_at)
     VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?) ON CONFLICT(app_id, channel, version_code) DO UPDATE SET
     apk_sha256 = CASE WHEN releases.apk_sha256 = excluded.apk_sha256 THEN releases.apk_sha256 ELSE NULL END`,
  ).bind(appId, channel, item.version, item.name!, item.asset.url, item.asset.size, item.checksum, item.note, rollout, item.minSdk!, Date.now());
  return db.prepare(
    `INSERT INTO patches(app_id, channel, target_version_code, patch_version, patch_url, patch_size, patch_sha256, note, activation_mode, rollout_percent, enabled, published_at)
     VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?) ON CONFLICT(app_id, channel, target_version_code, patch_version) DO UPDATE SET
     patch_sha256 = CASE WHEN patches.patch_sha256 = excluded.patch_sha256 THEN patches.patch_sha256 ELSE NULL END`,
  ).bind(appId, channel, item.target!, item.version, item.asset.url, item.asset.size, item.checksum, item.note, item.activationMode ?? "immediate", rollout, Date.now());
}
