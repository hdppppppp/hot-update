# Cloudflare Workers 部署与使用

一套 Workers 同时提供网页管理后台和多个 Android App 的更新接口。
管理后台使用 React 19 + Ant Design 6，由 Vite 8 构建静态资源。
D1 保存应用、版本、补丁、渠道策略与配置，数据按 **appId + channel** 隔离。Worker 不存储或代理 APK / 补丁字节，客户端直接从公开 HTTPS 地址下载。
应用之间可以使用相同的版本号和补丁号。

```text
管理员浏览器 ── 网页后台 / Bearer ADMIN_TOKEN ─┐
App A (appId=music) ─┐                       │
App B (appId=reader) ├── HTTPS ── Workers ────┼→ D1：更新清单与配置
App C (appId=tools) ─┘                       └→ 公共 HTTPS 文件地址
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
本地 D1 状态位于忽略提交的 `.wrangler/`；`.dev.vars` 只供本地使用，不提交到仓库。
Android 补丁下载要求 HTTPS，真机补丁联调使用 HTTPS 测试域名。

```powershell
npm run verify # React 构建、两端类型检查、部署预演与本地 D1 集成测试
```

验证不需要 Cloudflare 账号或线上资源，不连接远端数据库。
前端源码位于 [web/index.html](./web/index.html) 和 [web/src/](./web/src/)，由 [vite.config.ts](./vite.config.ts) 与
[tsconfig.web.json](./tsconfig.web.json) 配置。`npm run build:web` 输出 `public/`，Workers 部署预演输出 `dist/`；两者均忽略提交。
`build` 仅构建和预演部署；真正发布使用 `npm run deploy`。单独执行 `npm test` 前，先运行 `npm run build:web`；`verify` 会自动完成。

需要前端热重载时，保持本地 Workers 在 8787 端口运行，另开终端执行 `npm run dev:web`。
打开 `http://127.0.0.1:5173`，Vite 将 `/api` 请求代理到 `http://127.0.0.1:8787`。

## 部署到 Cloudflare

首次部署先登录并创建 D1 数据库：

```powershell
npx wrangler login
npx wrangler d1 create hotupdate
```

把创建 D1 返回的真实 `database_id` 写入 [wrangler.jsonc](./wrangler.jsonc)，**替换全零占位值**。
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
如需让服务返回的下载跳转地址使用固定域名，可在配置中增加：

```jsonc
"vars": {
  "PUBLIC_ENDPOINT": "https://updates.example.com"
}
```

未配置时使用当前请求的 origin。固定地址必须是无凭据、查询参数和片段的 HTTPS 地址。

## 文件托管与旧记录迁移

整包和补丁只登记 HTTPS 下载地址，不提供文件上传或代理。可以通过 GitHub Release Webhook 自动登记**公开 GitHub 仓库**中的 Release 资产，也可以先把文件托管在可公开访问的 HTTPS 地址，再从后台手动登记链接。客户端直接访问登记的地址并校验 SHA-256；GitHub 资产不会经过 Workers 转发。

部署此版本前，如果已有版本或补丁只存储在 R2 中，需先取回文件并发布到公开 GitHub Release 或其他 HTTPS 文件托管，再重新登记对应链接。仅有旧 R2 存储记录无法继续提供文件；确认迁移并完成新链接验证后，才可移除旧 R2 bucket。

## 网页管理流程

1. 打开服务根地址并输入 `ADMIN_TOKEN`。令牌只保存在页面内存，刷新后重新登录；退出登录会清除页面中的令牌。
2. 注册应用，填写显示名称和 Android 包名；`appId` 由服务端随机生成。已有应用可以修改名称，ID 和包名保持不变。
3. 选择应用及渠道（默认 `release`），在版本或补丁页面登记 HTTPS 外链；也可由 GitHub Release Webhook 自动登记。
4. 先以 0% 放量登记，确认产物与应用匹配后逐步调整比例；需要时停用记录，或设置强制更新下限。
5. 在配置页维护键值与适用版本范围，删除配置后修订号同样递增。

登录页和控制台顶部均可切换亮色、暗色或跟随系统。浏览器只保存主题偏好，不保存管理令牌。

版本号和版本名应从实际 APK 本次构建的 `output-metadata.json` 读取，不要使用构建后已自增的版本配置。
补丁必须来自所选应用的对应基线 APK，`targetVersionCode` 必须与客户端已安装版本完全相等。
包名用于登记身份；服务不解析 APK Manifest，发布时须选对应用和产物。

文件链接必须使用 HTTPS 并填写完整 SHA-256，文件大小可按产物填写。链接必须允许客户端直接访问；外链文件由客户端下载并校验，Workers 不代理其字节。
同一应用、渠道、版本（或基线与补丁号）的 SHA 不可替换，修改代码应增加版本号。

## GitHub Release 自动同步

同步为每个应用单独配置，只支持**公开 GitHub 仓库及公开 Release 资产**。服务读取 Release 中的清单，
将资产的 GitHub 下载直链登记为整包 / 补丁。客户端直接访问该地址并校验 SHA-256；Workers 不代理 GitHub 资产内容。

### 绑定应用和 Webhook

1. 在网页后台选择应用，进入「GitHub 同步」，填写公开仓库 `owner/repo`。
2. 设置至少 **32 字符**的随机 Webhook Secret；这是 GitHub 回调验签密钥，须与 GitHub 配置一致。
3. 分别设置正式 Release 与预发布的目标渠道，并设置新记录的初始放量比例。默认 0%，同步后检查产物，再从版本 / 补丁页逐步放量。
4. 在 GitHub 仓库进入 **Settings → Webhooks → Add webhook**，按下表填写并启用。

| GitHub 设置 | 值 |
| --- | --- |
| Payload URL | `https://你的服务域名/api/v1/apps/你的appId/webhooks/github` |
| Content type | `application/json` |
| Secret | 与后台保存的 Webhook Secret 完全相同，至少 32 字符 |
| Which events | `Let me select individual events`，只勾选 `Releases` |
| Active | 启用 |

仅处理 `release` 事件中的 **`action: published` 且 `draft: false`**；草稿编辑、删除等事件不发布更新。
`prerelease: false` 使用配置的正式渠道，`prerelease: true` 使用预发布渠道。渠道与初始放量以后台绑定配置为准，清单不指定它们。
多应用的绑定、密钥、渠道和同步日志独立；清单的 `appId` / `packageName` 必须匹配回调路径及应用登记信息。

### Release 清单

每次发布附带固定名称 **`hotupdate.json`** 的 Release 资产，结构如下。`release` 与 `patches` 至少提供一个；可同时发布整包和最多 20 个补丁。

```json
{
  "schemaVersion": 1,
  "appId": "my-app",
  "packageName": "com.example.myapp",
  "release": {
    "asset": "app-release.apk",
    "versionCode": 120,
    "versionName": "1.2.0",
    "minSdk": 24,
    "releaseNote": "修复播放问题"
  },
  "patches": [
    {
      "asset": "patch-3.apk",
      "targetVersionCode": 119,
      "patchVersion": 3,
      "activationMode": "restart",
      "note": "修复 119 基线的播放问题"
    }
  ]
}
```

`asset` 必须精确引用**同一个 Release** 已上传资产的文件名，整包只接受 `.apk`，补丁接受 `.apk` / `.zip` / `.dex` / `.jar`。
`versionCode`、`targetVersionCode` 为正整数，`patchVersion` 为 1–2147483647，同一基线内递增。
补丁须针对所选应用的准确基线生成，只有与客户端已安装 `versionCode` 完全相等时才下发。
`activationMode` 可选 `immediate`（默认）或 `restart`。前者必须上传即时分发引擎生成的补丁；后者必须上传带 `META-INF/hotupdate-engine` 标记的整类 DEX 覆盖包。生效模式与补丁文件绑定，同一基线的同一 `patchVersion` 不可切换模式；修改格式或内容须递增补丁号。

整包的 `minSdk`、`sha256`、`releaseNote` 及补丁的 `sha256`、`note` 可省略。
省略 `sha256` 时，从 GitHub 对应资产的 `digest`（`sha256:...`）读取；清单与 GitHub 均未提供 SHA-256 时拒绝同步。
下文脚本总会计算并写入 SHA-256，不依赖 GitHub 是否提供摘要。服务不解析 APK Manifest，不用标签名推测版本号。

### 在 Android 宿主 CI 生成并发布

[github-manifest.py](./scripts/github-manifest.py)仅用 Python 标准库。可将脚本复制到宿主仓库；下面示例在本仓库的 `server` 目录执行，
APK 与 AGP 元数据路径替换为宿主构建的真实路径：

```powershell
python scripts/github-manifest.py --app-id my-app --package-name com.example.myapp --apk ../android-host/app/build/outputs/apk/release/app-release.apk --output-metadata ../android-host/app/build/outputs/apk/release/output-metadata.json --output hotupdate.json
```

脚本按 `outputFile` 匹配选定 APK，优先精确路径，复制到发布目录时可匹配唯一同名项；多个匹配或没有匹配都会报错。
读取所选 element 的实际 `versionCode` 与 `versionName`，存在 `applicationId` 时还会核对包名，避免使用构建后已自增的配置。
`--output-metadata` 与手动 `--version-code` / `--version-name` 互斥。有明确版本信息且没有 AGP 元数据时，可以手动填写：

```powershell
python scripts/github-manifest.py --app-id my-app --package-name com.example.myapp --apk app-release.apk --version-code 120 --version-name 1.2.0 --min-sdk 24 --output hotupdate.json
```

补丁可单独生成；在整包命令后附加相同补丁参数，则生成同时包含整包和一个补丁的清单：

```powershell
python scripts/github-manifest.py --app-id my-app --package-name com.example.myapp --patch patch-3.apk --target-version-code 119 --patch-version 3 --activation-mode restart --output hotupdate.json
```

`--release-note` / `--patch-note` 可添加说明。脚本流式读取本地文件计算 SHA-256，清单中的 `asset` 使用文件名；
上传时须保留同名文件。需要多个补丁时可自行组合 `patches` 数组并保留各文件摘要。

先创建草稿，再上传清单及其**全部引用资产**，最后发布，确保 `published` 回调拿到完整 Release。
下面以包含一个整包和一个补丁的清单为例，使用已完成 GitHub CLI 登录的宿主 CI：

```powershell
gh release create v1.2.0 --repo owner/android-host --draft --title v1.2.0 --notes "更新内容"
gh release upload v1.2.0 hotupdate.json app-release.apk patch-3.apk --repo owner/android-host
gh release edit v1.2.0 --repo owner/android-host --draft=false
```

预发布草稿在创建时加 `--prerelease`。此流程用于**实际 Android 宿主的 APK / 补丁发布**；本仓库 SDK 的 Release 工作流不负责宿主 APK。

### 查看日志和重试

在后台「GitHub 同步」查看该应用的成功 / 失败日志；失败时检查清单、包名、资产名称、SHA 和仓库可见性。
也可到 GitHub 的 **Settings → Webhooks → 对应 Webhook → Recent Deliveries** 查看响应。
网络或临时下载失败时，可选择该次 `published` 投递的 **Redeliver** 重试；不要重放草稿编辑事件。
服务使用签名事件中携带的资产信息及摘要，重投不会读取后来新增的资产元信息。
所有清单和文件须在草稿阶段上传完整；若原事件缺少清单 / 引用资产，或携带的元信息有误，须使用新的发布事件 / 新版本，或通过后台手动登记，补传资产后重投旧事件无法修复。

重复事件不会新增相同版本，也不会覆盖管理员后来调整的灰度比例或启用 / 停用状态。
同一应用、渠道、版本或补丁号对应的文件 SHA 不可替换；文件改变时增加 `versionCode` / `patchVersion` 后发布新的 Release。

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
GitHub Webhook 使用绑定的 Secret 验签，不携带 `ADMIN_TOKEN`。

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/` | 网页管理后台 |
| GET | `/health` | 服务存活 |
| GET / POST | `/api/v1/admin/apps` | 应用列表 / 注册或修改显示名称 |
| GET | `/api/v1/apps/:appId/bootstrap` | 公开检查更新、补丁与配置 |
| GET / HEAD | `/api/v1/apps/:appId/apk/:versionCode` | 已启用整包的 HTTPS 外链跳转 |
| GET / HEAD | `/api/v1/apps/:appId/patch/:target/:patchVersion` | 已启用补丁的 HTTPS 外链跳转 |
| POST | `/api/v1/apps/:appId/webhooks/github` | GitHub Release 事件接收，使用 Webhook Secret 验签 |
| GET / POST | `/api/v1/apps/:appId/admin/github` | GitHub 仓库绑定、密钥、同步渠道、初始放量与最近投递结果 |
| GET | `/api/v1/apps/:appId/admin/policy` | 渠道的 `minSupportedVersionCode` / `configVersion` |
| GET | `/api/v1/apps/:appId/admin/releases` | 版本列表 |
| POST | `/api/v1/apps/:appId/admin/releases/link` | 登记 APK 外链 |
| POST | `/api/v1/apps/:appId/admin/releases/edit` | 修改说明或同内容下载外链 |
| POST | `/api/v1/apps/:appId/admin/rollout` | 整包放量 / 启用 / 停用 |
| POST | `/api/v1/apps/:appId/admin/min-version` | 设置强更下限，0 表示取消 |
| GET | `/api/v1/apps/:appId/admin/patches` | 补丁列表 |
| POST | `/api/v1/apps/:appId/admin/patches/link` | 登记补丁外链 |
| POST | `/api/v1/apps/:appId/admin/patch-rollout` | 补丁放量 / 启用 / 停用 |
| GET / POST | `/api/v1/apps/:appId/admin/config` | 配置列表 / 写入；`value:null` 删除 |

`bootstrap` 参数为 `channel`、`versionCode`、`sdk`、`deviceId`。
列表、策略和下载接口用查询参数 `channel`，JSON 写入接口在 body 带 `channel`；均默认 `release`。
链接登记接口在 JSON body 中提交元数据与完整 `sha256`。文件 URL 由 bootstrap 返回，客户端无需自行拼接。

## 发布规则

- 整包只选择版本更高、兼容设备 Android SDK、已启用且命中灰度的记录。
- 强更仅选择 100% 放量并满足下限的版本；设置下限前须有满足条件的全量包，设备不兼容时不会返回无法安装的包。
- 补丁仅在没有整包更新时下发，并精确匹配基线版本；客户端另做目标版本、HTTPS 和 SHA 校验。
- 停用阻止后续下发及 Worker 的下载跳转，无法撤回已加载的补丁或已经公布的外链。已生效补丁有问题时发布更高补丁号，或由启动自愈机制停用。
- 配置按应用、渠道和版本范围过滤，写入 / 删除与渠道修订号原子提交，删除最后一项也会同步清空客户端缓存。
- 下载路由在跳转前检查记录是否启用；跳转后的文件传输能力由外部 HTTPS 托管服务决定。

Cloudflare 文档：[D1](https://developers.cloudflare.com/d1/)、
[Workers 限制](https://developers.cloudflare.com/workers/platform/limits/)、[本地测试](https://developers.cloudflare.com/workers/testing/vitest-integration/)。
