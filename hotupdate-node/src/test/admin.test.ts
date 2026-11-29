import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { AdminAuthError, HotUpdateAdmin } from "../admin.js";
import { HotUpdateClient } from "../client.js";
import { createHotUpdateServer, type PatchRecord, type ReleaseRecord } from "../server.js";

test("真实管理 SDK 对接参考服务：发布、编辑、放量、补丁、配置及鉴权", async () => {
  const dataDir = mkdtempSync(join(tmpdir(), "hotupdate-admin-"));
  const server = createHotUpdateServer({ port: 0, adminToken: "admin-test", dataDir });
  await server.listen();
  const address = server.node.address();
  assert.ok(address && typeof address === "object");
  const base = `http://127.0.0.1:${address.port}`;
  const admin = new HotUpdateAdmin(`${base}/`).withToken("admin-test");
  const client = new HotUpdateClient(base, "AdminTest/1.0");
  const apk = Buffer.from("actual-apk-bytes");
  const patch = Buffer.from("actual-patch-dex");
  const apkPath = join(dataDir, "input.apk");
  const patchPath = join(dataDir, "input-patch.apk");
  writeFileSync(apkPath, apk);
  writeFileSync(patchPath, patch);
  try {
    await assert.rejects(new HotUpdateAdmin(base).listReleases(), AdminAuthError);
    await assert.rejects(new HotUpdateAdmin(base).withToken("wrong").publishRelease({
      apkPath, versionCode: 80, versionName: "1.0.80",
    }), AdminAuthError);

    await admin.publishRelease({ apkPath, versionCode: 80, versionName: "1.0.80", rollout: 0, note: "initial" });
    await admin.editRelease({ versionCode: 80, releaseNote: "edited" });
    let releases = await admin.listReleases() as ReleaseRecord[];
    assert.equal(releases[0].release_note, "edited");
    assert.equal(releases[0].rollout_percent, 0);
    assert.equal(releases[0].apk_sha256, createHash("sha256").update(apk).digest("hex"));
    assert.deepEqual(Buffer.from(await (await fetch(`${base}/api/v1/app/apk/80`)).arrayBuffer()), apk);

    await admin.rollout("release", 80, 100);
    await admin.minVersion("release", 80);
    const update = await client.check({ versionCode: 79, sdk: 35, deviceId: "admin-test" });
    assert.equal(update.result.release?.versionCode, 80);
    assert.equal(update.result.forced, true);
    assert.equal(update.result.release?.releaseNote, "edited");

    await admin.editRelease({ versionCode: 80, apkUrl: "https://cdn.example.com/80.apk" });
    const redirect = await fetch(`${base}/api/v1/app/apk/80`, { redirect: "manual" });
    assert.equal(redirect.status, 302);
    assert.equal(redirect.headers.get("location"), "https://cdn.example.com/80.apk");
    await admin.editRelease({ versionCode: 80, apkUrl: "" });
    assert.deepEqual(Buffer.from(await (await fetch(`${base}/api/v1/app/apk/80`)).arrayBuffer()), apk);

    await admin.linkRelease({
      channel: "beta", versionCode: 81, versionName: "1.0.81", apkUrl: "https://cdn.example.com/81.apk", rollout: 100,
    });
    await assert.rejects(admin.editRelease({ channel: "beta", versionCode: 81, apkUrl: "" }), /不能清空/);
    await assert.rejects(admin.editRelease({ versionCode: 999, releaseNote: "missing" }), /版本不存在/);
    releases = await admin.listReleases("beta") as ReleaseRecord[];
    assert.equal(releases.length, 1);
    assert.equal(releases[0].version_code, 81);

    await admin.publishPatch({ patchPath, targetVersionCode: 80, patchVersion: 1, note: "fix" });
    await admin.patchRollout({ targetVersionCode: 80, patchVersion: 1, percent: 100 });
    const patched = await client.check({ versionCode: 80, sdk: 35, deviceId: "admin-test" });
    assert.equal(patched.result.patch?.patchVersion, 1);
    assert.deepEqual(Buffer.from(await (await fetch(patched.result.patch!.url)).arrayBuffer()), patch);
    const patches = await admin.listPatches() as PatchRecord[];
    assert.equal(patches[0].note, "fix");
    await admin.patchRollout({ targetVersionCode: 80, patchVersion: 1, percent: 100, enabled: false });
    assert.equal((await client.check({ versionCode: 80, sdk: 35, deviceId: "admin-test" })).result.patch, null);

    await admin.setConfig({ key: "notice", value: "hello", minVersionCode: 80, maxVersionCode: 90 });
    assert.equal((await admin.listConfig() as { key: string }[])[0].key, "notice");
    assert.equal((await client.check({ versionCode: 80, sdk: 35, deviceId: "admin-test" })).result.config.notice, "hello");
    await admin.setConfig({ key: "notice", value: null });
    assert.deepEqual(await admin.listConfig(), []);

    // 旧版参考服务路由与 SDK 的主服务路由共享同一份数据。
    const legacy = await fetch(`${base}/api/v1/admin/releases`, { headers: { Authorization: "Bearer admin-test" } });
    assert.equal(legacy.status, 200);
    assert.equal((await legacy.json() as { data: ReleaseRecord[] }).data[0].version_code, 80);
  } finally {
    await server.close();
    rmSync(dataDir, { recursive: true, force: true });
  }
});

test("上传 SDK 拒绝 HTTP 200 中的业务错误", async () => {
  const { createServer } = await import("node:http");
  const server = createServer((request, response) => {
    request.resume();
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ code: 4005, message: "上传校验失败" }));
  });
  await new Promise<void>((resolve) => server.listen(0, resolve));
  const address = server.address();
  assert.ok(address && typeof address === "object");
  const dataDir = mkdtempSync(join(tmpdir(), "hotupdate-admin-error-"));
  const patchPath = join(dataDir, "patch.apk");
  writeFileSync(patchPath, "patch");
  try {
    const admin = new HotUpdateAdmin(`http://127.0.0.1:${address.port}`).withToken("token");
    await assert.rejects(admin.publishPatch({ patchPath, targetVersionCode: 80, patchVersion: 1 }), /上传校验失败/);
  } finally {
    await new Promise<void>((resolve) => server.close(() => resolve()));
    rmSync(dataDir, { recursive: true, force: true });
  }
});
