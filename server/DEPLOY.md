# Cloudflare Workers 部署与使用

一套 Workers 同时提供网页管理后台和多个 Android App 的更新接口。
管理后台使用 React 19 + Ant Design 6，由 Vite 8 构建静态资源。
D1 保存应用、版本、补丁、渠道策略与配置，R2 保存 APK / 补丁字节，数据按 **appId + channel** 隔离。
应用之间可以使用相同的版本号和补丁号。

```text
管理员浏览器 ── 网页后台 / Bearer ADMIN_TOKEN ─┐
App A (appId=music) ─┐                       │
App B (appId=reader) ├── HTTPS ── Workers ────┼→ D1：更新清单与配置
App C (appId=tools) ─┘                       └→ R2：APK / 补丁
```

Node.js 22.12+（建议 24 LTS）只用于本地开发、测试和部署工具，线上无需运行 Node 进程。
以下命令均在 [server/](./README.md) 目录执行。

## 本地启动

```powershell
npm ci
Copy-Item .dev.vars.example .dev.vars
# 将 .dev.vars 中的 ADMIN_TOKEN 改为自己的本地管理令牌
npm run db:local
npm run dev
```

打开 `http://localhost:8787`，使用本地 `ADMIN_TOKEN` 登录网页后台。
`npm run dev` / `npm start` 会先构建 React 页面，再运行 `wrangler dev`，网页和 API 使用同一地址。
本地 D1 / R2 状态位于忽略提交的 `.wrangler/`；`.dev.vars` 只供本地使用，不提交到仓库。
Android 补丁下载要求 HTTPS，真机补丁联调使用 HTTPS 测试域名。

```powershell
npm run verify # React 构建、两端类型检查、部署预演与本地 D1 / R2 集成测试
```

验证不需要 Cloudflare 账号或线上资源，不连接远端数据库。
前端源码位于 [web/index.html](./web/index.html) 和 [web/src/](./web/src/)，由 [vite.config.ts](./vite.config.ts) 与
[tsconfig.web.json](./tsconfig.web.json) 配置。`npm run build:web` 输出 `public/`，Workers 部署预演输出 `dist/`；两者均忽略提交。
`build` 仅构建和预演部署；真正发布使用 `npm run deploy`。单独执行 `npm test` 前，先运行 `npm run build:web`；`verify` 会自动完成。

需要前端热重载时，保持本地 Workers 在 8787 端口运行，另开终端执行 `npm run dev:web`。
打开 `http://127.0.0.1:5173`，Vite 将 `/api` 请求代理到 `http://127.0.0.1:8787`。

## 部署到 Cloudflare

首次部署先登录并创建资源：

```powershell
npx wrangler login
npx wrangler d1 create hotupdate
npx wrangler r2 bucket create hotupdate-files
```

把创建 D1 返回的真实 `database_id` 写入 [wrangler.jsonc](./wrangler.jsonc)，**替换全零占位值**。
R2 bucket 名称也必须与自己账号中的资源一致。
如使用其他数据库名称，同时修改配置和 [package.json](./package.json) 中的迁移命令。

```powershell
npm run db:remote
npx wrangler secret put ADMIN_TOKEN
npm run deploy
```

`ADMIN_TOKEN` 使用长随机字符串，通过命令提示输入。未设置该 secret 时，所有管理接口返回 401；
公开更新与下载接口不使用管理员令牌。不要将令牌写进 Android 应用或提交到仓库。
`npm run deploy` 会先完成 React 构建，再同时发布网页静态资源和 Workers API，无需额外部署前端。
后续有新增 migration 时，先迁移数据库，再发布服务。

部署后的 `https://hotupdate.<你的子域>.workers.dev` 同时是管理页面地址和 Android `endpoint`，也可以绑定自定义域名。
如需让 R2 下载地址始终使用固定域名，可在配置中增加：

```jsonc
"vars": {
  "PUBLIC_ENDPOINT": "https://updates.example.com"
}
```

未配置时使用当前请求的 origin。固定地址必须是无凭据、查询参数和片段的 HTTPS 地址。
R2 bucket 保持私有，文件通过 Workers 路由下载；不要另开公开 bucket URL 绕过启停检查。

## 网页管理流程

1. 打开服务根地址并输入 `ADMIN_TOKEN`。令牌只保存在页面内存，刷新后重新登录；退出登录会清除页面中的令牌。
2. 注册应用，填写固定 `appId`、显示名称和 Android 包名。已有应用可以修改名称，ID 和包名保持不变。
3. 选择应用及渠道（默认 `release`），在版本或补丁页面上传文件，或登记 HTTPS 外链。
4. 先以 0% 放量登记，确认产物与应用匹配后逐步调整比例；需要时停用记录，或设置强制更新下限。
5. 在配置页维护键值与适用版本范围，删除配置后修订号同样递增。

登录页和控制台顶部均可切换亮色、暗色或跟随系统。浏览器只保存主题偏好，不保存管理令牌。

版本号和版本名应从实际 APK 本次构建的 `output-metadata.json` 读取，不要使用构建后已自增的版本配置。
补丁必须来自所选应用的对应基线 APK，`targetVersionCode` 必须与客户端已安装版本完全相等。
包名用于登记身份；服务不解析 APK Manifest，发布时须选对应用和产物。

直接上传最多 **90 MiB**，网页上传会计算文件 SHA-256；更大的 APK 使用外链登记。
外链必须使用 HTTPS 并填写完整 SHA-256，文件大小可按产物填写。外链文件由客户端下载并校验，Workers 不代理其字节。
同一应用、渠道、版本（或基线与补丁号）的 SHA 不可替换，修改代码应增加版本号。

## Android 接入

在宿主 `UpdateHost` 中设置服务地址与网页登记的应用 ID：

```kotlin
override val endpoint = "https://updates.example.com"
override val appId = "my-app"
```

`appId` 必须匹配 `[a-z0-9][a-z0-9._-]{0,63}`，不同应用使用不同 ID，运行中不要切换。
调用 `HotUpdate.create(..., channel = "release")` 选择发布渠道；未指定时默认正式渠道。
客户端访问公开 `GET /api/v1/apps/:appId/bootstrap`，不需要 `ADMIN_TOKEN`。
初始化、权限、FileProvider 与补丁确认说明见 [Android 文档](../hotupdate/README.md)。

## API

JSON 使用 `{ code, message, data }` 信封，`code=0` 表示成功；错误 HTTP 状态与 `code` 一致。
管理接口需要 `Authorization: Bearer <ADMIN_TOKEN>`。除注册应用外，路径中的应用 ID 须先登记。

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/` | 网页管理后台 |
| GET | `/health` | 服务存活 |
| GET / POST | `/api/v1/admin/apps` | 应用列表 / 注册或修改显示名称 |
| GET | `/api/v1/apps/:appId/bootstrap` | 公开检查更新、补丁与配置 |
| GET / HEAD | `/api/v1/apps/:appId/apk/:versionCode` | R2 整包下载或外链 302 |
| GET / HEAD | `/api/v1/apps/:appId/patch/:target/:patchVersion` | 补丁下载 |
| GET | `/api/v1/apps/:appId/admin/policy` | 渠道的 `minSupportedVersionCode` / `configVersion` |
| GET / POST | `/api/v1/apps/:appId/admin/releases` | 版本列表 / 上传 APK |
| POST | `/api/v1/apps/:appId/admin/releases/link` | 登记 APK 外链 |
| POST | `/api/v1/apps/:appId/admin/releases/edit` | 修改说明或同内容下载外链 |
| POST | `/api/v1/apps/:appId/admin/rollout` | 整包放量 / 启用 / 停用 |
| POST | `/api/v1/apps/:appId/admin/min-version` | 设置强更下限，0 表示取消 |
| GET / POST | `/api/v1/apps/:appId/admin/patches` | 补丁列表 / 上传补丁 |
| POST | `/api/v1/apps/:appId/admin/patches/link` | 登记补丁外链 |
| POST | `/api/v1/apps/:appId/admin/patch-rollout` | 补丁放量 / 启用 / 停用 |
| GET / POST | `/api/v1/apps/:appId/admin/config` | 配置列表 / 写入；`value:null` 删除 |

`bootstrap` 参数为 `channel`、`versionCode`、`sdk`、`deviceId`。
列表、策略和下载接口用查询参数 `channel`，JSON 写入接口在 body 带 `channel`；均默认 `release`。
文件上传 body 是原始字节，不使用 multipart/form-data；查询参数携带元数据与 `sha256`，并须提供 `Content-Length`。
浏览器对文件请求自动设置长度。文件 URL 由 bootstrap 返回，客户端无需自行拼接。

## 发布规则

- 整包只选择版本更高、兼容设备 Android SDK、已启用且命中灰度的记录。
- 强更仅选择 100% 放量并满足下限的版本；设置下限前须有满足条件的全量包，设备不兼容时不会返回无法安装的包。
- 补丁仅在没有整包更新时下发，并精确匹配基线版本；客户端另做目标版本、HTTPS 和 SHA 校验。
- 停用阻止后续下发及 R2 下载，无法撤回已加载的补丁或已经公布的外链。已生效补丁有问题时发布更高补丁号，或由启动自愈机制停用。
- 配置按应用、渠道和版本范围过滤，写入 / 删除与渠道修订号原子提交，删除最后一项也会同步清空客户端缓存。
- R2 下载支持单段 Range、HEAD、ETag / If-None-Match 与 If-Range，每次访问先检查启用状态。

Cloudflare 文档：[D1](https://developers.cloudflare.com/d1/)、[R2 Workers API](https://developers.cloudflare.com/r2/api/workers/workers-api-reference/)、
[Workers 限制](https://developers.cloudflare.com/workers/platform/limits/)、[本地测试](https://developers.cloudflare.com/workers/testing/vitest-integration/)。
