import { applyD1Migrations, env, reset, SELF } from "cloudflare:test";
import { beforeEach, describe, expect, it } from "vitest";

const ORIGIN = "https://updates.example.com";
const SHA = "a".repeat(64);
const OTHER_SHA = "b".repeat(64);
const APP = "music";
const appPath = (app = APP) => `/api/v1/apps/${app}`;

type Envelope<T = unknown> = { code: number; data: T; message?: string };
type Bootstrap = {
  update: {
    available: boolean;
    forced: boolean;
    versionCode?: number;
    apkUrl?: string;
    apkSha256?: string;
    minSupportedVersionCode: number;
  };
  patch: {
    available: boolean;
    patchVersion?: number;
    targetVersionCode?: number;
    url?: string;
    sha256?: string;
  };
  config: Record<string, string>;
  configVersion: number;
};

async function request(path: string, init: RequestInit = {}) {
  return SELF.fetch(new URL(path, ORIGIN).href, init);
}

async function admin(path: string, body?: unknown, method = "POST") {
  const headers: Record<string, string> = { Authorization: "Bearer test-admin" };
  if (body !== undefined) headers["Content-Type"] = "application/json";
  return request(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
}

async function successful<T = unknown>(response: Response): Promise<T> {
  const payload = await response.json() as Envelope<T>;
  expect(response.status, JSON.stringify(payload)).toBeGreaterThanOrEqual(200);
  expect(response.status, JSON.stringify(payload)).toBeLessThan(300);
  expect(payload.code).toBe(0);
  return payload.data;
}

async function createApp(appId = APP, packageName = `com.example.${appId}`) {
  await successful(await admin("/api/v1/admin/apps", { appId, name: appId, packageName }));
}

async function linkRelease(input: Record<string, unknown> = {}, app = APP) {
  return admin(`${appPath(app)}/admin/releases/link`, {
    versionCode: 2, versionName: "2.0", apkUrl: "https://cdn.example.com/app.apk",
    apkSize: 10, sha256: SHA, rollout: 100, ...input,
  });
}

async function linkPatch(input: Record<string, unknown> = {}, app = APP) {
  return admin(`${appPath(app)}/admin/patches/link`, {
    targetVersionCode: 1, patchVersion: 1, patchUrl: "https://cdn.example.com/patch.zip",
    patchSize: 10, sha256: SHA, rollout: 100, ...input,
  });
}

async function bootstrap(input: Record<string, string | number> = {}, app = APP) {
  const query = new URLSearchParams({ versionCode: "1", sdk: "35", deviceId: "test-device", ...Object.fromEntries(Object.entries(input).map(([key, value]) => [key, String(value)])) });
  return successful<Bootstrap>(await request(`${appPath(app)}/bootstrap?${query}`));
}

async function sha256(bytes: Uint8Array) {
  const hash = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(hash), (byte) => byte.toString(16).padStart(2, "0")).join("");
}

async function bytesText(response: Response) {
  return new TextDecoder().decode(await response.arrayBuffer());
}

async function upload(kind: "releases" | "patches", bytes: Uint8Array, query: Record<string, string> = {}, app = APP) {
  const defaults: Record<string, string> = kind === "releases"
    ? { versionCode: "2", versionName: "2.0" }
    : { targetVersionCode: "1", patchVersion: "1" };
  const params = new URLSearchParams({ ...defaults, rollout: "100", sha256: await sha256(bytes), ...query });
  return request(`${appPath(app)}/admin/${kind}?${params}`, {
    method: "POST",
    headers: { Authorization: "Bearer test-admin", "Content-Type": "application/octet-stream", "Content-Length": String(bytes.byteLength) },
    body: bytes,
  });
}

beforeEach(async () => {
  await reset();
  await applyD1Migrations(env.DB, env.TEST_MIGRATIONS);
});

describe("multi-app metadata and update selection", () => {
  it("authenticates policy reads and isolates each app and channel's policy", async () => {
    await createApp();
    await createApp("reader");
    for (const headers of [{}, { Authorization: "Bearer wrong-secret" }]) {
      const unauthorized = await request(`${appPath()}/admin/policy`, { headers });
      expect(unauthorized.status).toBe(401);
      await unauthorized.text();
    }
    expect(await successful(await admin(`${appPath()}/admin/policy`, undefined, "GET"))).toEqual({
      minSupportedVersionCode: 0, configVersion: 0,
    });
    await successful(await linkRelease({ channel: "beta", versionCode: 5 }));
    await successful(await admin(`${appPath()}/admin/min-version`, { channel: "beta", versionCode: 5 }));
    await successful(await admin(`${appPath()}/admin/config`, { channel: "beta", key: "feature", value: "beta" }));
    await successful(await admin(`${appPath()}/admin/config`, { key: "feature", value: "release" }));
    await successful(await admin(`${appPath()}/admin/config`, { key: "feature", value: null }));
    expect(await successful(await admin(`${appPath()}/admin/policy?channel=beta`, undefined, "GET"))).toEqual({
      minSupportedVersionCode: 5, configVersion: 1,
    });
    expect(await successful(await admin(`${appPath()}/admin/policy`, undefined, "GET"))).toEqual({
      minSupportedVersionCode: 0, configVersion: 2,
    });
    expect(await successful(await admin(`${appPath("reader")}/admin/policy?channel=beta`, undefined, "GET"))).toEqual({
      minSupportedVersionCode: 0, configVersion: 0,
    });
  });

  it("requires the administrator secret and validates app identities", async () => {
    for (const headers of [{}, { Authorization: "Bearer wrong-secret" }]) {
      const response = await request("/api/v1/admin/apps", { headers });
      expect(response.status).toBe(401);
      expect((await response.json() as Envelope).code).not.toBe(0);
    }
    for (const appId of ["../escape", "with/slash", "", "Music", "a".repeat(65)]) {
      const response = await admin("/api/v1/admin/apps", { appId, name: "invalid", packageName: "com.example.invalid" });
      expect(response.status).toBe(400);
      await response.text();
    }
    await createApp();
    const changedPackage = await admin("/api/v1/admin/apps", { appId: APP, name: "renamed", packageName: "com.example.other" });
    expect(changedPackage.status).toBe(409);
    await changedPackage.text();
    const list = await successful<Array<{ app_id: string; package_name: string }>>(await admin("/api/v1/admin/apps", undefined, "GET"));
    expect(list).toHaveLength(1);
    expect(list[0]).toMatchObject({ app_id: APP, package_name: "com.example.music" });
    expect((await request(`${appPath("missing")}/bootstrap?versionCode=1&sdk=35`)).status).toBe(404);
  });

  it("isolates releases, config, and minimum versions by both app and channel", async () => {
    await createApp();
    await createApp("reader");
    await successful(await linkRelease({ channel: "release", versionCode: 2 }));
    await successful(await linkRelease({ channel: "beta", versionCode: 7, apkUrl: "https://cdn.example.com/beta.apk" }));
    await successful(await linkRelease({ versionCode: 3, apkUrl: "https://cdn.example.com/reader.apk" }, "reader"));
    await successful(await admin(`${appPath()}/admin/config`, { key: "theme", value: "music-release" }));
    await successful(await admin(`${appPath()}/admin/config`, { channel: "beta", key: "theme", value: "music-beta" }));
    await successful(await admin(`${appPath()}/admin/min-version`, { channel: "beta", versionCode: 7 }));
    const release = await bootstrap();
    const beta = await bootstrap({ channel: "beta" });
    const reader = await bootstrap({}, "reader");
    expect(release.update).toMatchObject({ versionCode: 2, forced: false, minSupportedVersionCode: 0 });
    expect(release.config).toEqual({ theme: "music-release" });
    expect(beta.update).toMatchObject({ versionCode: 7, forced: true, minSupportedVersionCode: 7 });
    expect(beta.config).toEqual({ theme: "music-beta" });
    expect(reader.update).toMatchObject({ versionCode: 3, forced: false });
    expect(reader.config).toEqual({});
    const rows = await successful<unknown[]>(await admin(`${appPath()}/admin/releases?channel=beta`, undefined, "GET"));
    expect(rows).toHaveLength(1);
    const invalidChannel = await linkRelease({ channel: "../../reader" });
    expect(invalidChannel.status).toBe(400);
    await invalidChannel.text();
  });

  it("keeps grey rollout stable and only forces a fully released compatible APK", async () => {
    await createApp();
    await successful(await linkRelease({ rollout: 0 }));
    expect((await bootstrap()).update.available).toBe(false);
    await successful(await admin(`${appPath()}/admin/rollout`, { versionCode: 2, percent: 50 }));
    const first = await bootstrap();
    expect((await bootstrap()).update.available).toBe(first.update.available);
    const prematureFloor = await admin(`${appPath()}/admin/min-version`, { versionCode: 2 });
    expect(prematureFloor.status).toBe(409);
    await prematureFloor.text();
    await successful(await admin(`${appPath()}/admin/rollout`, { versionCode: 2, percent: 100 }));
    await successful(await admin(`${appPath()}/admin/min-version`, { versionCode: 2 }));
    await successful(await admin(`${appPath()}/admin/rollout`, { versionCode: 2, percent: 50 }));
    expect((await bootstrap()).update.available).toBe(false);
    await successful(await admin(`${appPath()}/admin/rollout`, { versionCode: 2, percent: 100 }));
    await successful(await linkRelease({ versionCode: 3, minSdk: 40 }));
    const forced = await bootstrap();
    expect(forced.update).toMatchObject({ available: true, forced: true, versionCode: 2 });
    expect(forced.patch.available).toBe(false);
    expect((await bootstrap({ versionCode: 2 })).update.available).toBe(false);
    await successful(await admin(`${appPath()}/admin/rollout`, { versionCode: 2, percent: 100, enabled: false }));
    expect((await bootstrap()).update.available).toBe(false);
  });

  it("only selects patches for the exact base version, app, and channel", async () => {
    await createApp();
    await createApp("reader");
    await successful(await linkPatch());
    await successful(await linkPatch({ patchVersion: 2, rollout: 0 }));
    await successful(await linkPatch({ channel: "beta", patchVersion: 8 }));
    expect((await bootstrap()).patch).toMatchObject({ available: true, targetVersionCode: 1, patchVersion: 1, sha256: SHA });
    expect((await bootstrap({ versionCode: 2 })).patch.available).toBe(false);
    expect((await bootstrap({}, "reader")).patch.available).toBe(false);
    expect((await bootstrap({ channel: "beta" })).patch.patchVersion).toBe(8);
    await successful(await admin(`${appPath()}/admin/patch-rollout`, { targetVersionCode: 1, patchVersion: 2, percent: 100 }));
    expect((await bootstrap()).patch.patchVersion).toBe(2);
    await successful(await admin(`${appPath()}/admin/patch-rollout`, { targetVersionCode: 1, patchVersion: 2, percent: 100, enabled: false }));
    expect((await bootstrap()).patch.patchVersion).toBe(1);
    await successful(await linkRelease());
    expect((await bootstrap()).patch.available).toBe(false);
  });

  it("keeps patch versions within Android's positive Int range for publication, rollout, and downloads", async () => {
    await createApp();
    const maximum = 2_147_483_647;
    await successful(await linkPatch({ patchVersion: maximum }));
    expect((await bootstrap()).patch.patchVersion).toBe(maximum);
    const linked = await request(`${appPath()}/patch/1/${maximum}`, { redirect: "manual" });
    expect(linked.status).toBe(302);
    expect(linked.headers.get("location")).toBe("https://cdn.example.com/patch.zip");
    await linked.arrayBuffer();
    await successful(await admin(`${appPath()}/admin/patch-rollout`, {
      targetVersionCode: 1, patchVersion: maximum, percent: 0,
    }));
    expect((await bootstrap()).patch.available).toBe(false);
    const bytes = new TextEncoder().encode("maximum-patch-version");
    await successful(await upload("patches", bytes, { channel: "beta", patchVersion: String(maximum) }));
    const uploaded = await request(`${appPath()}/patch/1/${maximum}?channel=beta`);
    expect(uploaded.status).toBe(200);
    expect(new Uint8Array(await uploaded.arrayBuffer())).toEqual(bytes);
    for (const patchVersion of [0, maximum + 1, 4_294_967_297, Number.MAX_SAFE_INTEGER]) {
      const responses = [
        await linkPatch({ patchVersion }),
        await upload("patches", bytes, { patchVersion: String(patchVersion) }),
        await admin(`${appPath()}/admin/patch-rollout`, { targetVersionCode: 1, patchVersion, percent: 100 }),
        await request(`${appPath()}/patch/1/${patchVersion}`),
      ];
      for (const response of responses) {
        expect(response.status).toBe(400);
        expect((await response.json() as Envelope).message).toContain("patchVersion");
      }
    }
    expect((await env.FILES.list()).objects).toHaveLength(1);
  });

  it("does not force an obsolete version below the minimum after the required release is withdrawn", async () => {
    await createApp();
    await successful(await linkRelease({ versionCode: 2 }));
    await successful(await linkRelease({ versionCode: 3 }));
    await successful(await admin(`${appPath()}/admin/min-version`, { versionCode: 3 }));
    expect((await bootstrap()).update).toMatchObject({ available: true, forced: true, versionCode: 3 });
    await successful(await admin(`${appPath()}/admin/rollout`, { versionCode: 3, percent: 100, enabled: false }));
    expect((await bootstrap()).update).toMatchObject({ available: false, forced: false, minSupportedVersionCode: 3 });
  });

  it("removes config values and advances the revision, including the final deletion", async () => {
    await createApp();
    expect((await bootstrap()).configVersion).toBe(0);
    await successful(await admin(`${appPath()}/admin/config`, { key: "feature", value: "on", minVersionCode: 2, maxVersionCode: 3 }));
    const hidden = await bootstrap();
    expect(hidden.config).toEqual({});
    expect(hidden.configVersion).toBeGreaterThan(0);
    expect((await bootstrap({ versionCode: 2 })).config).toEqual({ feature: "on" });
    expect((await bootstrap({ versionCode: 4 })).config).toEqual({});
    await successful(await admin(`${appPath()}/admin/config`, { key: "feature", value: null }));
    const removed = await bootstrap({ versionCode: 2 });
    expect(removed.config).toEqual({});
    expect(removed.configVersion).toBeGreaterThan(hidden.configVersion);
    expect(await successful(await admin(`${appPath()}/admin/config`, undefined, "GET"))).toEqual([]);
  });

  it("requires HTTPS and complete SHA-256 for both kinds of linked artifact", async () => {
    await createApp();
    for (const invalid of [{ sha256: "" }, { sha256: "abcd" }, { apkUrl: "http://cdn.example.com/app.apk" }, { apkUrl: "file:///tmp/app.apk" }]) {
      const response = await linkRelease(invalid);
      expect(response.status).toBe(400);
      await response.text();
    }
    for (const invalid of [{ sha256: "" }, { sha256: "z".repeat(64) }, { patchUrl: "http://cdn.example.com/patch.zip" }]) {
      const response = await linkPatch(invalid);
      expect(response.status).toBe(400);
      await response.text();
    }
    await successful(await linkRelease({ sha256: SHA.toUpperCase() }));
    expect((await bootstrap()).update.apkSha256).toBe(SHA);
  });

  it("rejects replacing an existing release or patch with different bytes", async () => {
    await createApp();
    await successful(await linkRelease());
    await successful(await linkPatch());
    const release = await linkRelease({ sha256: OTHER_SHA });
    expect(release.status).toBe(409);
    await release.text();
    const patch = await linkPatch({ sha256: OTHER_SHA });
    expect(patch.status).toBe(409);
    await patch.text();
    expect((await bootstrap()).update.apkSha256).toBe(SHA);
  });
});

describe("web administration assets", () => {
  it("serves public HTML, scripts, and styles through the Worker with restrictive browser headers", async () => {
    const home = await request("/");
    expect(home.status).toBe(200);
    expect(home.headers.get("content-type")).toContain("text/html");
    const html = await home.text();
    const scriptPath = /src="(\/assets\/[^"]+\.js)"/.exec(html)?.[1];
    const stylePath = /href="(\/assets\/[^"]+\.css)"/.exec(html)?.[1];
    expect(scriptPath).toBeDefined();
    expect(stylePath).toBeDefined();
    expect(html).not.toContain("test-admin");
    const csp = home.headers.get("content-security-policy")!;
    expect(csp).toContain("script-src 'self'");
    expect(csp).toContain("style-src 'self' 'unsafe-inline'");
    expect(csp).toContain("connect-src 'self'");
    expect(csp).toContain("frame-ancestors 'none'");
    expect(csp.split(";").find((directive) => directive.trim().startsWith("script-src"))).not.toContain("unsafe-inline");
    expect(home.headers.get("x-content-type-options")).toBe("nosniff");
    expect(home.headers.get("x-frame-options")).toBe("DENY");
    expect(home.headers.get("referrer-policy")).toBe("no-referrer");
    expect(home.headers.get("cache-control")).toBe("no-cache");
    const head = await request("/", { method: "HEAD" });
    expect(head.status).toBe(200);
    expect(head.headers.get("content-security-policy")).toBe(csp);
    expect(await head.text()).toBe("");
    for (const path of [scriptPath!, stylePath!]) {
      const asset = await request(path);
      expect(asset.status).toBe(200);
      expect(asset.headers.get("content-security-policy")).toBe(csp);
      expect(asset.headers.get("content-type")).toMatch(path.endsWith(".js") ? /javascript/ : /text\/css/);
      expect((await asset.text()).length).toBeGreaterThan(0);
    }
  });

  it("does not replace missing API routes or assets with the management page", async () => {
    for (const path of ["/api", "/api/v1/missing", "/api/v1/apps/missing/bootstrap?versionCode=1&sdk=35"]) {
      const response = await request(path, {
        headers: { Accept: "text/html", "Sec-Fetch-Mode": "navigate", "Sec-Fetch-Dest": "document" },
      });
      expect(response.status).toBe(404);
      expect(response.headers.get("content-type")).toContain("application/json");
      expect((await response.json() as Envelope).code).toBe(404);
    }
    const missing = await request("/missing-management-route");
    expect(missing.status).toBe(404);
    await missing.arrayBuffer();
    const unsupported = await request("/", { method: "POST" });
    expect(unsupported.status).toBe(405);
    expect((await unsupported.json() as Envelope).code).toBe(405);
  });
});

describe("real R2 file uploads and downloads", () => {
  const bytes = new TextEncoder().encode("0123456789abcdef");

  it("streams uploaded APKs and patches without leaking same-version files across apps or channels", async () => {
    await createApp();
    await createApp("reader");
    const other = new TextEncoder().encode("reader-artifact");
    await successful(await upload("releases", bytes));
    await successful(await upload("releases", other, {}, "reader"));
    await successful(await upload("patches", bytes, { channel: "beta" }));
    const music = await bootstrap();
    const reader = await bootstrap({}, "reader");
    const beta = await bootstrap({ channel: "beta" });
    expect(music.update.apkUrl).toContain(`${appPath()}/apk/2`);
    expect(reader.update.apkUrl).toContain(`${appPath("reader")}/apk/2`);
    expect(beta.patch.url).toContain(`${appPath()}/patch/1/1`);
    expect(beta.patch.url).toContain("channel=beta");
    expect(new Uint8Array(await (await request(music.update.apkUrl!)).arrayBuffer())).toEqual(bytes);
    expect(new Uint8Array(await (await request(reader.update.apkUrl!)).arrayBuffer())).toEqual(other);
    expect(new Uint8Array(await (await request(beta.patch.url!)).arrayBuffer())).toEqual(bytes);
    const missing = await request(`${appPath()}/patch/1/1`);
    expect(missing.status).toBe(404);
    await missing.text();
    const objects = await env.FILES.list();
    expect(objects.objects).toHaveLength(3);
  });

  it("supports GET, HEAD, ETag, conditional requests, and safe byte ranges", async () => {
    await createApp();
    await successful(await upload("releases", bytes));
    const url = (await bootstrap()).update.apkUrl!;
    const full = await request(url);
    expect(full.status).toBe(200);
    expect(full.headers.get("content-length")).toBe(String(bytes.length));
    expect(full.headers.get("accept-ranges")).toBe("bytes");
    const etag = full.headers.get("etag")!;
    expect(etag).toMatch(/^".+"$/);
    expect(await bytesText(full)).toBe("0123456789abcdef");

    const head = await request(url, { method: "HEAD" });
    expect(head.status).toBe(200);
    expect(head.headers.get("content-length")).toBe(String(bytes.length));
    expect(head.headers.get("etag")).toBe(etag);
    expect(await bytesText(head)).toBe("");

    const cached = await request(url, { headers: { "If-None-Match": etag } });
    expect(cached.status).toBe(304);
    expect(await bytesText(cached)).toBe("");

    for (const [range, contentRange, text] of [
      ["bytes=4-", "bytes 4-15/16", "456789abcdef"],
      ["bytes=2-5", "bytes 2-5/16", "2345"],
      ["bytes=13-99", "bytes 13-15/16", "def"],
      ["bytes=-3", "bytes 13-15/16", "def"],
    ]) {
      const partial = await request(url, { headers: { Range: range! } });
      expect(partial.status).toBe(206);
      expect(partial.headers.get("content-range")).toBe(contentRange);
      expect(partial.headers.get("content-length")).toBe(String(text!.length));
      expect(await bytesText(partial)).toBe(text);
    }
    const unsatisfied = await request(url, { headers: { Range: "bytes=16-" } });
    expect(unsatisfied.status).toBe(416);
    expect(unsatisfied.headers.get("content-range")).toBe("bytes */16");
    await unsatisfied.arrayBuffer();

    const matching = await request(url, { headers: { Range: "bytes=4-", "If-Range": etag } });
    expect(matching.status).toBe(206);
    expect(await bytesText(matching)).toBe("456789abcdef");
    const replaced = await request(url, { headers: { Range: "bytes=4-", "If-Range": '"old-version"' } });
    expect(replaced.status).toBe(200);
    expect(await bytesText(replaced)).toBe("0123456789abcdef");
  });

  it("rejects absent or incorrect checksums, unknown lengths, and oversize upload metadata", async () => {
    await createApp();
    const absent = await upload("releases", bytes, { sha256: "" });
    expect(absent.status).toBe(400);
    await absent.text();
    const corrupted = await upload("releases", bytes, { sha256: SHA });
    expect(corrupted.status).toBe(400);
    await corrupted.text();
    const unknownLength = await request(`${appPath()}/admin/releases?versionCode=2&versionName=2&sha256=${SHA}`, {
      method: "POST",
      headers: { Authorization: "Bearer test-admin" },
    });
    expect(unknownLength.status).toBe(411);
    await unknownLength.text();
    const oversized = await request(`${appPath()}/admin/releases?versionCode=2&versionName=2&sha256=${SHA}`, {
      method: "POST",
      headers: { Authorization: "Bearer test-admin", "Content-Length": String(91 * 1024 * 1024) },
      body: bytes,
    });
    expect(oversized.status).toBe(413);
    await oversized.text();
    expect((await env.FILES.list()).objects).toHaveLength(0);
  });
});
