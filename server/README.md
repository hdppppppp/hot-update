# server · 多应用热更新管理服务

Cloudflare Workers + D1 / R2 为多个 Android App 提供整包更新、DEX 补丁、灰度发布、强制更新和远程配置。
网页管理后台使用 React 19 + Ant Design 6，由 Vite 8 构建，与 API 一起部署。打开服务根地址即可管理应用，无需另建前端服务。

[部署与完整接口](./DEPLOY.md) · [Android 客户端接入](../hotupdate/README.md)

## 网页管理后台

打开部署后的服务地址，在登录页输入 `ADMIN_TOKEN`。令牌只保存在当前页面内存，刷新页面后需要重新登录。
Android 客户端只调用公开检查和下载接口，不持有管理令牌。

后台支持：

- 注册应用、修改显示名称，按应用和渠道分别管理。
- 上传 APK 或登记 HTTPS 外链，填写版本、说明、最低 Android SDK 和灰度比例。
- 上传补丁或登记外链，精确选择基线 `versionCode` 与补丁号。
- 调整整包 / 补丁放量比例、启用或停用发布。
- 查看并设置渠道的强制更新下限。
- 查看、写入、删除远程配置，并设置适用版本范围。
- 亮色、暗色及跟随系统主题；保存外观偏好，管理令牌仍只留在内存。

每个应用固定使用独立 `appId`，格式为 `[a-z0-9][a-z0-9._-]{0,63}`。
同一应用内部按 `channel` 区分正式版和测试版；不同应用可以使用相同版本号或补丁号。
应用创建后，`appId` 与绑定包名不变，只能修改显示名称。

## 本地启动

需要 Node.js 22.12+，建议使用 24 LTS。Node.js 用于运行 Vite、Wrangler、TypeScript 和测试工具；线上服务运行在 Cloudflare Workers。
在仓库根目录执行：

```powershell
cd server
npm ci
Copy-Item .dev.vars.example .dev.vars
# 修改 .dev.vars 中的 ADMIN_TOKEN 为自己的本地令牌
npm run db:local
npm run dev
```

浏览器打开 `http://localhost:8787`，使用刚配置的令牌登录。
`dev` / `start` 会先构建 React 页面，再启动 Workers。修改前端后可重新执行 `npm run build:web`，或使用下面的热重载模式。
本地 D1 / R2 状态保存在忽略提交的 `.wrangler/`，测试使用独立的本地资源，无需 Cloudflare 凭据。

```powershell
npm run verify
```

需要前端热重载时，保持上述 Workers 在 8787 端口运行，另开终端执行：

```powershell
cd server
npm run dev:web
```

打开 `http://127.0.0.1:5173`。Vite 会将 `/api` 请求代理到本地 `http://127.0.0.1:8787`，应用与数据仍由 Workers 提供。

## 命令

| 命令 | 用途 |
| --- | --- |
| `npm run dev` / `npm start` | 构建 React 页面，再启动本地 Workers 与网页后台 |
| `npm run dev:web` | 启动 Vite 前端热重载，API 代理到已运行的本地 Workers |
| `npm run typecheck` | Workers 与 React 前端的 TypeScript 类型检查 |
| `npm run build:web` | 检查前端类型并通过 Vite 构建至 `public/` |
| `npm run build` | 构建前端、检查 Workers 类型并预演部署，输出至 `dist/`，不部署 |
| `npm test` | 运行 Workers 本地 D1 / R2 集成测试；单独运行前须先 `npm run build:web` |
| `npm run verify` | 自动构建前端、预演部署并运行全部测试 |
| `npm run db:local` / `npm run db:remote` | 应用本地 / 远端 D1 迁移 |
| `npm run deploy` | 构建 React 页面，一次部署 Workers API 和网页静态资源 |

## 工程结构

| 路径 | 用途 |
| --- | --- |
| [web/index.html](./web/index.html) | React 网页入口 |
| [web/src/](./web/src/) | React 管理页面、Ant Design 组件与样式源码 |
| `public/` | Vite 生成的网页静态资源，忽略提交，由 Workers 提供 |
| [vite.config.ts](./vite.config.ts) | Vite 构建与本地 API 代理配置 |
| [tsconfig.web.json](./tsconfig.web.json) | React 前端的独立 TypeScript 配置 |
| [src/worker/index.ts](./src/worker/index.ts) | Workers HTTP 入口 |
| [src/worker/admin.ts](./src/worker/admin.ts) | 应用、版本、补丁、渠道策略与配置管理 |
| [src/worker/files.ts](./src/worker/files.ts) | R2 流式上传与条件 / 分段下载 |
| [src/worker/protocol.ts](./src/worker/protocol.ts) | 客户端响应类型 |
| [test/worker/](./test/worker/) | Workers 本地集成测试 |
| [migrations/](./migrations/) | D1 数据库迁移 |
| [wrangler.jsonc](./wrangler.jsonc) | Workers、静态资源、D1 与 R2 配置 |
| [DEPLOY.md](./DEPLOY.md) | Cloudflare 部署与 API 说明 |

修改网页时编辑 [web/](./web/)，不要直接编辑构建生成的 `public/`。`public/`、`dist/` 与本地状态均不提交；本地启动、完整验证和部署命令会自动生成需要的前端资源。

## 客户端协议

Android 宿主在 `UpdateHost` 中设置相同的服务地址和各自的应用 ID：

```kotlin
override val endpoint = "https://updates.example.com"
override val appId = "my-app"
```

客户端通过 `GET /api/v1/apps/:appId/bootstrap` 一次取得整包更新、补丁和远程配置。
文件地址由响应中的 `apkUrl` / `patch.url` 提供，包含对应应用和渠道，无需客户端拼接。
本服务所有应用接口都需要 `appId`；完整接入说明见 [Android 文档](../hotupdate/README.md)。

协议字段由 [Workers 入口](./src/worker/index.ts) 与
[Kotlin AppUpdateApi](../hotupdate/src/main/java/com/taotao/music/update/AppUpdateApi.kt) 共同约定；修改时同步更新两端及测试。
测试覆盖应用 / 渠道隔离、灰度与强更、基线补丁匹配、配置修订、管理鉴权、SHA 校验及 Range / HEAD / 条件下载。
