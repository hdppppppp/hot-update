import assert from "node:assert/strict";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { HotUpdateAdmin } from "../admin.js";
import { createHotUpdateServer, type HotUpdateServerOptions } from "../server.js";

async function withArtifacts(
  options: HotUpdateServerOptions,
  run: (base: string, admin: HotUpdateAdmin) => Promise<void>,
): Promise<void> {
  const dataDir = mkdtempSync(join(tmpdir(), "hotupdate-origin-"));
  const server = createHotUpdateServer({ ...options, port: 0, adminToken: "origin", dataDir });
  await server.listen();
  const address = server.node.address();
  assert.ok(address && typeof address === "object");
  const base = `http://127.0.0.1:${address.port}`;
  const file = join(dataDir, "input.apk");
  writeFileSync(file, "artifact");
  try {
    const admin = new HotUpdateAdmin(base).withToken("origin");
    await admin.publishRelease({ apkPath: file, channel: "beta", versionCode: 2, versionName: "1.0.2", rollout: 100 });
    await admin.publishPatch({ patchPath: file, channel: "beta", targetVersionCode: 2, patchVersion: 1 });
    await admin.patchRollout({ channel: "beta", targetVersionCode: 2, patchVersion: 1, percent: 100 });
    await run(base, admin);
  } finally {
    await server.close();
    rmSync(dataDir, { recursive: true, force: true });
  }
}

async function downloadUrls(base: string, headers: Record<string, string> = {}): Promise<[string, string]> {
  const read = async (version: number): Promise<any> => {
    const response = await fetch(`${base}/api/v1/app/bootstrap?channel=beta&versionCode=${version}&sdk=35&deviceId=d`, { headers });
    assert.equal(response.status, 200);
    return response.json();
  };
  const update = await read(1);
  const patch = await read(2);
  return [update.data.update.apkUrl, patch.data.patch.url];
}

test("默认直连使用实际 Host 与 HTTP，忽略未经信任的反代头", async () => {
  await withArtifacts({}, async (base) => {
    const [apk, patch] = await downloadUrls(base, {
      "X-Forwarded-Proto": "https", "X-Forwarded-Host": "untrusted.example.com",
    });
    assert.equal(apk, `${base}/api/v1/app/apk/2?channel=beta`);
    assert.equal(patch, `${base}/api/v1/app/patch/2/1?channel=beta`);
  });
});

test("publicEndpoint 为 APK 与补丁保留 HTTPS 和路径前缀，优先于请求头", async () => {
  await withArtifacts({ publicEndpoint: "https://updates.example.com/mobile/", trustProxy: true }, async (base, admin) => {
    const [apk, patch] = await downloadUrls(base, {
      Host: "internal.example.com", "X-Forwarded-Proto": "ftp", "X-Forwarded-Host": "wrong.example.com",
    });
    assert.equal(apk, "https://updates.example.com/mobile/api/v1/app/apk/2?channel=beta");
    assert.equal(patch, "https://updates.example.com/mobile/api/v1/app/patch/2/1?channel=beta");

    // 已登记的外链保留原值，不把 CDN 地址强行替换成服务端域名。
    await admin.editRelease({ channel: "beta", versionCode: 2, apkUrl: "https://cdn.example.com/app.apk?sig=123" });
    assert.equal((await downloadUrls(base))[0], "https://cdn.example.com/app.apk?sig=123");
  });
});

test("显式信任反代时，下发 X-Forwarded-Proto/Host 描述的外部 HTTPS 地址", async () => {
  await withArtifacts({ trustProxy: true }, async (base) => {
    const [apk, patch] = await downloadUrls(base, {
      "X-Forwarded-Proto": "https, http", "X-Forwarded-Host": "updates.example.com:8443, internal:4730",
    });
    assert.equal(apk, "https://updates.example.com:8443/api/v1/app/apk/2?channel=beta");
    assert.equal(patch, "https://updates.example.com:8443/api/v1/app/patch/2/1?channel=beta");
    const [fromHost] = await downloadUrls(base, { "X-Forwarded-Proto": "https" });
    assert.equal(fromHost, `${base.replace("http:", "https:")}/api/v1/app/apk/2?channel=beta`);

    for (const headers of [
      { "X-Forwarded-Proto": "javascript" },
      { "X-Forwarded-Host": "trusted.example.com/other" },
      { "X-Forwarded-Host": "user@trusted.example.com" },
    ]) {
      const response = await fetch(`${base}/api/v1/app/bootstrap?versionCode=1&sdk=35`, { headers });
      assert.equal(response.status, 400);
    }
  });
});

test("publicEndpoint 启动时拒绝相对地址、非 HTTP 协议和有歧义的基址", () => {
  for (const publicEndpoint of [
    "", "/updates", "ftp://updates.example.com", "https://user:pass@updates.example.com",
    "https://updates.example.com?query=1", "https://updates.example.com#fragment",
    "https://updates.example.com?", "https://updates.example.com#",
  ]) {
    assert.throws(() => createHotUpdateServer({ publicEndpoint }), /publicEndpoint/);
  }
});
