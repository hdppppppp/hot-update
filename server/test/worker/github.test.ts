import { applyD1Migrations, env, reset, SELF } from "cloudflare:test";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const ORIGIN = "https://updates.example.com";
const APP = "music";
const REPOSITORY = "example/mobile";
const SECRET = "test-github-webhook-secret-32-characters";
const APK_SHA = "a".repeat(64);
const PATCH_SHA = "b".repeat(64);
const OTHER_SHA = "c".repeat(64);
const base = (app = APP) => `/api/v1/apps/${app}`;

type Envelope<T = unknown> = { code: number; message?: string; data: T };
type Delivery = { deliveryId: string; releaseTag: string; status: "synced" | "failed"; message: string; createdAt: number };
type Configuration = {
  repository: string; enabled: boolean; releaseChannel: string; prereleaseChannel: string; rollout: number;
  hasSecret: boolean; webhookPath: string; deliveries: Delivery[];
};
type Asset = { id: number; name: string; browser_download_url: string; size: number; state: string; digest?: string };
type Manifest = {
  schemaVersion: number; appId: string; packageName: string;
  release?: { asset: string; versionCode: number; versionName: string; minSdk?: number; sha256?: string; releaseNote?: string };
  patches?: Array<{ asset: string; targetVersionCode: number; patchVersion: number; sha256?: string; note?: string; activationMode?: "immediate" | "restart" }>;
};
type Event = {
  action: string;
  repository: { id: number; full_name: string; private: boolean };
  release: { id: number; tag_name: string; prerelease: boolean; draft: boolean; body: string; assets: Asset[] };
};
type Publication = { event: Event; manifest: Manifest; text: string; manifestUrl: string };
type Release = { version_code: number; version_name: string; apk_url: string; apk_sha256: string; apk_size: number; release_note: string; rollout_percent: number; min_sdk: number; enabled: number };
type Patch = { target_version_code: number; patch_version: number; patch_url: string; patch_sha256: string; patch_size: number; note: string; activation_mode: "immediate" | "restart"; rollout_percent: number; enabled: number };

async function request(path: string, init: RequestInit = {}) {
  return SELF.fetch(new URL(path, ORIGIN).href, init);
}

async function admin(path: string, body?: unknown) {
  return request(path, {
    method: body === undefined ? "GET" : "POST",
    headers: { Authorization: "Bearer test-admin", ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
}

async function success<T = unknown>(response: Response): Promise<T> {
  const result = await response.json() as Envelope<T>;
  expect(response.status, JSON.stringify(result)).toBeGreaterThanOrEqual(200);
  expect(response.status, JSON.stringify(result)).toBeLessThan(300);
  expect(result.code).toBe(0);
  return result.data;
}

async function rejected(response: Response, status?: number) {
  const result = await response.json() as Envelope;
  if (status !== undefined) expect(response.status, JSON.stringify(result)).toBe(status);
  else expect(response.status, JSON.stringify(result)).toBeGreaterThanOrEqual(400);
  expect(response.status).toBeLessThan(600);
  expect(result.code).not.toBe(0);
}

async function createApp(app = APP) {
  await success(await admin("/api/v1/admin/apps", { appId: app, name: app, packageName: `com.example.${app}` }));
}

async function configure(overrides: Record<string, unknown> = {}, app = APP) {
  await success(await admin(`${base(app)}/admin/github`, {
    repository: REPOSITORY, secret: SECRET, enabled: true,
    releaseChannel: "release", prereleaseChannel: "beta", rollout: 100, ...overrides,
  }));
}

async function configuration(app = APP) {
  return success<Configuration>(await admin(`${base(app)}/admin/github`));
}

async function releases(channel = "release", app = APP) {
  return success<Release[]>(await admin(`${base(app)}/admin/releases?channel=${channel}`));
}

async function patches(channel = "release", app = APP) {
  return success<Patch[]>(await admin(`${base(app)}/admin/patches?channel=${channel}`));
}

async function digest(value: string) {
  const bytes = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value)));
  return Array.from(bytes, (byte) => byte.toString(16).padStart(2, "0")).join("");
}

async function signature(value: string, secret = SECRET) {
  const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const bytes = new Uint8Array(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(value)));
  return `sha256=${Array.from(bytes, (byte) => byte.toString(16).padStart(2, "0")).join("")}`;
}

async function deliver(event: Event | string, options: {
  deliveryId?: string; event?: string; secret?: string; signature?: string | null; app?: string;
} = {}) {
  const body = typeof event === "string" ? event : JSON.stringify(event);
  const headers: Record<string, string> = {
    "Content-Type": "application/json", "X-GitHub-Event": options.event ?? "release",
    "X-GitHub-Delivery": options.deliveryId ?? crypto.randomUUID(),
  };
  if (options.signature !== null) headers["X-Hub-Signature-256"] = options.signature ?? await signature(body, options.secret);
  return request(`${base(options.app)}/webhooks/github`, { method: "POST", headers, body });
}

function manifest(overrides: Partial<Manifest> = {}): Manifest {
  return {
    schemaVersion: 1, appId: APP, packageName: "com.example.music",
    release: { asset: "app.apk", versionCode: 2, versionName: "2.0", minSdk: 26, releaseNote: "安装包更新" },
    patches: [{ asset: "patch.apk", targetVersionCode: 1, patchVersion: 1, note: "修复播放问题" }],
    ...overrides,
  };
}

async function publication(document = manifest(), options: { tag?: string; prerelease?: boolean } = {}): Promise<Publication> {
  const tag = options.tag ?? "v2.0.0";
  const url = `https://github.com/${REPOSITORY}/releases/download/${encodeURIComponent(tag)}`;
  const text = JSON.stringify(document);
  const manifestUrl = `${url}/hotupdate.json`;
  return {
    manifest: document, text, manifestUrl,
    event: {
      action: "published", repository: { id: 123, full_name: REPOSITORY, private: false },
      release: {
        id: 456, tag_name: tag, prerelease: options.prerelease ?? false, draft: false, body: "GitHub 发布说明",
        assets: [
          { id: 1001, name: "hotupdate.json", browser_download_url: manifestUrl, size: new TextEncoder().encode(text).length, state: "uploaded", digest: `sha256:${await digest(text)}` },
          { id: 1002, name: "app.apk", browser_download_url: `${url}/app.apk`, size: 1234, state: "uploaded", digest: `sha256:${APK_SHA}` },
          { id: 1003, name: "patch.apk", browser_download_url: `${url}/patch.apk`, size: 567, state: "uploaded", digest: `sha256:${PATCH_SHA}` },
        ],
      },
    },
  };
}

// The installed cloudflare:test version exposes SELF in the test's isolate but
// no longer exports fetchMock. Only outbound HTTP is mocked; D1 and routing run
// in the actual Workers runtime for every request below.
function upstream(item: Publication) {
  return vi.spyOn(globalThis, "fetch").mockImplementation(async (input) => {
    const url = input instanceof Request ? input.url : String(input);
    expect(url).toBe(item.manifestUrl);
    return new Response(item.text, { headers: { "Content-Type": "application/json" } });
  });
}

beforeEach(async () => {
  await reset();
  await applyD1Migrations(env.DB, env.TEST_MIGRATIONS);
  await createApp();
});

afterEach(() => { vi.restoreAllMocks(); });

describe("GitHub Release webhook configuration", () => {
  it("requires admin authentication and an initial secret, redacts secrets, and isolates app configurations", async () => {
    for (const method of ["GET", "POST"]) {
      await rejected(await request(`${base()}/admin/github`, {
        method, headers: { "Content-Type": "application/json" }, body: method === "POST" ? "{}" : undefined,
      }), 401);
    }
    await rejected(await admin(`${base()}/admin/github`, {
      repository: REPOSITORY, enabled: true, releaseChannel: "release", prereleaseChannel: "beta", rollout: 0,
    }), 400);
    for (const secret of ["short", "s".repeat(257)]) {
      await rejected(await admin(`${base()}/admin/github`, {
        repository: REPOSITORY, secret, enabled: true, releaseChannel: "release", prereleaseChannel: "beta", rollout: 0,
      }), 400);
    }
    await configure();
    await createApp("reader");
    await configure({ repository: "example/reader", secret: "a-separate-reader-secret-of-32-characters", rollout: 17 }, "reader");
    const music = await configuration();
    const reader = await configuration("reader");
    expect(music).toMatchObject({ repository: REPOSITORY, enabled: true, releaseChannel: "release", prereleaseChannel: "beta", rollout: 100, hasSecret: true, webhookPath: `${base()}/webhooks/github`, deliveries: [] });
    expect(reader).toMatchObject({ repository: "example/reader", rollout: 17, hasSecret: true });
    expect(music).not.toHaveProperty("secret");
    expect(JSON.stringify(music)).not.toContain(SECRET);
    expect(JSON.stringify(reader)).not.toContain("a-separate-reader-secret-of-32-characters");
    await success(await admin(`${base()}/admin/github`, {
      repository: REPOSITORY, enabled: true, releaseChannel: "release", prereleaseChannel: "beta", rollout: 23,
    }));
    expect((await configuration()).rollout).toBe(23);
    const item = await publication();
    await success(await deliver(item.event, { event: "ping" }));
    expect(await releases()).toEqual([]);
  });

  it("validates repository identifiers, channel names, and rollout boundaries", async () => {
    for (const invalid of [
      { repository: "https://github.com/example/mobile" }, { repository: "example/mobile/extra" },
      { releaseChannel: "../release" }, { prereleaseChannel: "Beta" }, { rollout: -1 }, { rollout: 101 },
    ]) {
      await rejected(await admin(`${base()}/admin/github`, {
        repository: REPOSITORY, secret: SECRET, enabled: true, releaseChannel: "release", prereleaseChannel: "beta", rollout: 0, ...invalid,
      }), 400);
    }
  });
});

describe("GitHub Release webhook synchronization", () => {
  it("verifies the original UTF-8 bytes and synchronizes APK and exact-base patch descriptors", async () => {
    await configure();
    const cachedBeforePublish = await request(`${base()}/bootstrap?versionCode=1&sdk=35&deviceId=test-device`);
    expect((await success<{ update: { available: boolean } }>(cachedBeforePublish)).update.available).toBe(false);
    expect(await env.UPDATE_CACHE.get("bootstrap:v1:music:release:0")).not.toBeNull();
    const item = await publication(manifest({
      patches: [{ asset: "patch.apk", targetVersionCode: 1, patchVersion: 1, note: "修复播放问题", activationMode: "restart" }],
    }));
    const fetch = upstream(item);
    const raw = JSON.stringify(item.event, null, 2).replace(/\n/g, "\r\n") + "\r\n";
    const deliveryId = crypto.randomUUID();
    await success(await deliver(raw, { deliveryId }));
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(await releases()).toMatchObject([{
      version_code: 2, version_name: "2.0", apk_url: item.event.release.assets[1]!.browser_download_url,
      apk_sha256: APK_SHA, apk_size: 1234, min_sdk: 26, release_note: "安装包更新", rollout_percent: 100, enabled: 1,
    }]);
    expect(await patches()).toMatchObject([{
      target_version_code: 1, patch_version: 1, patch_url: item.event.release.assets[2]!.browser_download_url,
      patch_sha256: PATCH_SHA, patch_size: 567, note: "修复播放问题", rollout_percent: 100, enabled: 1,
      activation_mode: "restart",
    }]);
    const bootstrap = await success<{ update: { available: boolean; versionCode?: number }; patch: { available: boolean } }>(
      await request(`${base()}/bootstrap?versionCode=1&sdk=35&deviceId=test-device`),
    );
    expect(await env.UPDATE_CACHE.get("bootstrap:v1:music:release:1")).not.toBeNull();
    expect(bootstrap.update).toMatchObject({ available: true, versionCode: 2 });
    expect(bootstrap.patch.available).toBe(false);
    expect((await configuration()).deliveries).toEqual(expect.arrayContaining([
      expect.objectContaining({ deliveryId, releaseTag: "v2.0.0", status: "synced" }),
    ]));
  });

  it("rejects absent, malformed, incorrect, or body-mismatched HMAC signatures before fetching", async () => {
    await configure();
    const item = await publication();
    const fetch = upstream(item);
    for (const value of [null, "invalid", `sha256=${"0".repeat(64)}`, `sha1=${"a".repeat(40)}`]) {
      await rejected(await deliver(item.event, { signature: value }), 401);
    }
    const raw = JSON.stringify(item.event);
    await rejected(await deliver(raw + " ", { signature: await signature(raw) }), 401);
    expect(fetch).not.toHaveBeenCalled();
    expect(await releases()).toEqual([]);
    expect(await patches()).toEqual([]);
  });

  it("publishes a patch-only release using explicit SHA metadata when GitHub omits asset digests", async () => {
    await configure();
    const item = await publication(manifest({
      release: undefined,
      patches: [{ asset: "patch.apk", targetVersionCode: 1, patchVersion: 3, sha256: PATCH_SHA, activationMode: "restart" }],
    }));
    delete item.event.release.assets[0]!.digest;
    delete item.event.release.assets[2]!.digest;
    upstream(item);
    await success(await deliver(item.event));
    expect(await releases()).toEqual([]);
    expect(await patches()).toMatchObject([{ target_version_code: 1, patch_version: 3, patch_sha256: PATCH_SHA }]);
    const bootstrap = await success<{ update: { available: boolean }; patch: { available: boolean; targetVersionCode?: number; patchVersion?: number; sha256?: string; activationMode?: "immediate" | "restart" } }>(
      await request(`${base()}/bootstrap?versionCode=1&sdk=35&deviceId=test-device`),
    );
    expect(bootstrap.update.available).toBe(false);
    expect(bootstrap.patch).toMatchObject({ available: true, targetVersionCode: 1, patchVersion: 3, sha256: PATCH_SHA, activationMode: "restart" });
    const otherBase = await success<{ patch: { available: boolean } }>(await request(`${base()}/bootstrap?versionCode=2&sdk=35&deviceId=test-device`));
    expect(otherBase.patch.available).toBe(false);
  });

  it("ignores ping, unpublished actions, drafts, and disabled integrations without network requests", async () => {
    await configure();
    const item = await publication();
    const fetch = upstream(item);
    await success(await deliver(item.event, { event: "ping" }));
    for (const action of ["edited", "created", "deleted", "unpublished"]) {
      await success(await deliver({ ...item.event, action }));
    }
    await success(await deliver({ ...item.event, release: { ...item.event.release, draft: true } }));
    await configure({ enabled: false });
    const disabled = await deliver(item.event);
    await disabled.arrayBuffer();
    expect(fetch).not.toHaveBeenCalled();
    expect(await releases()).toEqual([]);
    expect(await patches()).toEqual([]);
  });

  it("uses configured stable and prerelease channels and rollout rather than manifest-supplied scope", async () => {
    await configure({ releaseChannel: "production", prereleaseChannel: "preview", rollout: 37 });
    const document = { ...manifest(), channel: "attacker-channel", rollout: 100 };
    const item = await publication(document);
    const fetch = upstream(item);
    await success(await deliver(item.event));
    await success(await deliver({ ...item.event, release: { ...item.event.release, prerelease: true } }));
    expect(fetch).toHaveBeenCalledTimes(2);
    for (const channel of ["production", "preview"]) {
      expect(await releases(channel)).toMatchObject([{ version_code: 2, rollout_percent: 37 }]);
      expect(await patches(channel)).toMatchObject([{ target_version_code: 1, patch_version: 1, rollout_percent: 37 }]);
    }
    expect(await releases("release")).toEqual([]);
    expect(await patches("beta")).toEqual([]);
  });

  it("rejects other repositories and private releases before fetching any manifest", async () => {
    await configure();
    const item = await publication();
    const fetch = upstream(item);
    for (const repository of [
      { ...item.event.repository, full_name: "another/mobile" },
      { ...item.event.repository, private: true },
    ]) {
      await rejected(await deliver({ ...item.event, repository }));
    }
    expect(fetch).not.toHaveBeenCalled();
    expect(await releases()).toEqual([]);
  });

  it("rejects manifests for another application or package without creating records", async () => {
    await configure();
    await createApp("reader");
    for (const invalid of [{ appId: "reader" }, { packageName: "com.example.other" }]) {
      const item = await publication(manifest(invalid));
      const fetch = upstream(item);
      await rejected(await deliver(item.event));
      expect(fetch).toHaveBeenCalledTimes(1);
      fetch.mockRestore();
      expect(await releases()).toEqual([]);
      expect(await patches()).toEqual([]);
      expect(await releases("release", "reader")).toEqual([]);
    }
  });

  it("deduplicates deliveries and preserves manually disabled releases, rollout, and notes on republication", async () => {
    await configure();
    const item = await publication();
    const fetch = upstream(item);
    const deliveryId = crypto.randomUUID();
    await success(await deliver(item.event, { deliveryId }));
    await success(await admin(`${base()}/admin/rollout`, { versionCode: 2, percent: 5, enabled: false }));
    await success(await admin(`${base()}/admin/patch-rollout`, { targetVersionCode: 1, patchVersion: 1, percent: 6, enabled: false }));
    await success(await admin(`${base()}/admin/releases/edit`, { versionCode: 2, releaseNote: "管理员修改的说明" }));
    await success(await deliver(item.event, { deliveryId }));
    expect(fetch).toHaveBeenCalledTimes(1);
    await success(await deliver(item.event));
    expect(await releases()).toMatchObject([{ version_code: 2, enabled: 0, rollout_percent: 5, release_note: "管理员修改的说明" }]);
    expect(await patches()).toMatchObject([{ target_version_code: 1, patch_version: 1, enabled: 0, rollout_percent: 6 }]);
    expect((await configuration()).deliveries.filter((item) => item.deliveryId === deliveryId)).toHaveLength(1);
  });

  it("rejects immutable SHA conflicts and leaves every other descriptor in the batch uncreated", async () => {
    await configure();
    await success(await admin(`${base()}/admin/patches/link`, {
      targetVersionCode: 1, patchVersion: 1, patchUrl: "https://cdn.example.com/original.apk", sha256: OTHER_SHA, rollout: 100,
    }));
    const item = await publication(manifest({ patches: [
      { asset: "patch.apk", targetVersionCode: 1, patchVersion: 2 },
      { asset: "patch.apk", targetVersionCode: 1, patchVersion: 1 },
    ] }));
    upstream(item);
    const deliveryId = crypto.randomUUID();
    await rejected(await deliver(item.event, { deliveryId }), 409);
    expect(await releases()).toEqual([]);
    expect(await patches()).toMatchObject([{ patch_version: 1, patch_sha256: OTHER_SHA }]);
    expect(await patches()).toHaveLength(1);
    expect((await configuration()).deliveries).toEqual(expect.arrayContaining([
      expect.objectContaining({ deliveryId, status: "failed" }),
    ]));
  });

  it("allows a failed delivery to be retried after an upstream failure and retains only ten recent logs", async () => {
    await configure();
    const item = await publication();
    const fetch = upstream(item).mockImplementationOnce(async () => new Response("temporarily unavailable", { status: 503 }));
    const deliveryId = crypto.randomUUID();
    await rejected(await deliver(item.event, { deliveryId }));
    expect(await releases()).toEqual([]);
    expect((await configuration()).deliveries).toEqual(expect.arrayContaining([
      expect.objectContaining({ deliveryId, status: "failed" }),
    ]));
    await success(await deliver(item.event, { deliveryId }));
    expect(fetch).toHaveBeenCalledTimes(2);
    expect(await releases()).toHaveLength(1);
    expect((await configuration()).deliveries).toEqual(expect.arrayContaining([
      expect.objectContaining({ deliveryId, status: "synced" }),
    ]));
    for (let count = 0; count < 11; count++) await success(await deliver(item.event));
    const { deliveries } = await configuration();
    expect(deliveries).toHaveLength(10);
    expect(new Set(deliveries.map((item) => item.deliveryId)).size).toBe(10);
    expect(deliveries.every((item) => item.status === "synced")).toBe(true);
    expect(JSON.stringify(deliveries)).not.toContain(SECRET);
  });

  it("refuses off-repository, non-HTTPS, credentialed, and internal manifest URLs without fetching", async () => {
    await configure();
    const item = await publication();
    const fetch = upstream(item);
    for (const browser_download_url of [
      "https://attacker.example.com/hotupdate.json",
      "http://github.com/example/mobile/releases/download/v2.0.0/hotupdate.json",
      "https://github.com/another/mobile/releases/download/v2.0.0/hotupdate.json",
      "https://github.com/example/mobile/releases/download/another-tag/hotupdate.json",
      "https://user:password@github.com/example/mobile/releases/download/v2.0.0/hotupdate.json",
      "https://169.254.169.254/latest/meta-data",
    ]) {
      const assets = item.event.release.assets.map((asset) => asset.name === "hotupdate.json" ? { ...asset, browser_download_url } : asset);
      await rejected(await deliver({ ...item.event, release: { ...item.event.release, assets } }));
    }
    expect(fetch).not.toHaveBeenCalled();
    expect(await releases()).toEqual([]);
  });

  it("does not follow a manifest redirect to an untrusted host", async () => {
    await configure();
    const item = await publication();
    const fetch = upstream(item).mockImplementationOnce(async () => new Response(null, {
      status: 302, headers: { Location: "https://attacker.example.com/hotupdate.json" },
    }));
    await rejected(await deliver(item.event));
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(await releases()).toEqual([]);
    expect(await patches()).toEqual([]);
  });

  it("follows bounded GitHub CDN redirects with signed queries and supports encoded tags", async () => {
    await configure();
    const item = await publication(manifest(), { tag: "android/v2.0.0" });
    const first = "https://release-assets.githubusercontent.com/github-production-release-asset/file?token=first";
    const second = "https://objects.githubusercontent.com/github-production-release-asset/file?token=second";
    const expectedUrls = [item.manifestUrl, first, second];
    const fetch = vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
      const url = input instanceof Request ? input.url : String(input);
      const index = expectedUrls.indexOf(url);
      expect(index).toBeGreaterThanOrEqual(0);
      expect(init?.redirect).toBe("manual");
      expect(new Headers(init?.headers).get("Authorization")).toBeNull();
      return index < 2
        ? new Response(null, { status: 302, headers: { Location: expectedUrls[index + 1]! } })
        : new Response(item.text, { headers: { "Content-Type": "application/octet-stream" } });
    });
    await success(await deliver(item.event));
    expect(fetch).toHaveBeenCalledTimes(3);
    expect(fetch.mock.calls.map(([input]) => input instanceof Request ? input.url : String(input))).toEqual(expectedUrls);
    expect(await releases()).toMatchObject([{ version_code: 2, apk_sha256: APK_SHA }]);
  });

  it("rejects a reused delivery ID with different signed bytes before making another fetch", async () => {
    await configure();
    const item = await publication();
    const fetch = upstream(item);
    const deliveryId = crypto.randomUUID();
    const raw = JSON.stringify(item.event);
    await success(await deliver(raw, { deliveryId }));
    await rejected(await deliver(raw + "\n", { deliveryId }), 409);
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(await releases()).toHaveLength(1);
    expect((await configuration()).deliveries.filter((item) => item.deliveryId === deliveryId)).toMatchObject([{ status: "synced" }]);
  });

  it("bounds webhook and manifest bodies even when Content-Length is absent or the asset size understates them", async () => {
    await configure();
    const item = await publication();
    const fetch = upstream(item);
    await rejected(await deliver(JSON.stringify(item.event) + " ".repeat(1_048_576)), 413);
    expect(fetch).not.toHaveBeenCalled();
    const assets = item.event.release.assets.map((asset) => asset.name === "hotupdate.json" ? { ...asset, size: 65_537 } : asset);
    await rejected(await deliver({ ...item.event, release: { ...item.event.release, assets } }), 413);
    expect(fetch).not.toHaveBeenCalled();
    fetch.mockImplementationOnce(async () => new Response(" ".repeat(65_537)));
    await rejected(await deliver(item.event), 413);
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(await releases()).toEqual([]);
    expect(await patches()).toEqual([]);
  });

  it("verifies downloaded manifest bytes against the GitHub asset digest before parsing descriptors", async () => {
    await configure();
    const item = await publication();
    const changed = JSON.stringify(manifest({ release: { asset: "app.apk", versionCode: 999, versionName: "changed" } }));
    const fetch = upstream(item).mockImplementationOnce(async () => new Response(changed));
    await rejected(await deliver(item.event), 400);
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(await releases()).toEqual([]);
    expect(await patches()).toEqual([]);
  });

  it("rejects invalid descriptor versions, missing assets, and conflicting checksum metadata atomically", async () => {
    await configure();
    for (const document of [
      manifest({ schemaVersion: 2 }),
      manifest({ release: { asset: "missing.apk", versionCode: 2, versionName: "2.0" } }),
      manifest({ release: { asset: "app.apk", versionCode: 0, versionName: "2.0" } }),
      manifest({ release: { asset: "app.apk", versionCode: 2, versionName: "2.0", sha256: OTHER_SHA } }),
      manifest({ patches: [{ asset: "patch.apk", targetVersionCode: 1, patchVersion: 2_147_483_648 }] }),
      manifest({ patches: [{ asset: "patch.apk", targetVersionCode: 0, patchVersion: 1 }] }),
    ]) {
      const item = await publication(document);
      const fetch = upstream(item);
      await rejected(await deliver(item.event));
      fetch.mockRestore();
      expect(await releases()).toEqual([]);
      expect(await patches()).toEqual([]);
    }
  });
});
