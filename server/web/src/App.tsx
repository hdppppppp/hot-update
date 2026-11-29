import { useCallback, useEffect, useRef, useState } from "react";
import { App as AntApp, Alert, Button, ConfigProvider, Empty, Form, Input, InputNumber, Modal, Progress, Segmented, Select, Space, Switch, Table, Tag, Upload, theme as antdTheme } from "antd";
import type { TableColumnsType } from "antd";
import zhCN from "antd/locale/zh_CN";
import { ApiError, checksum, https, request, upload } from "./api";
import { Icon } from "./icons";
import type { IconName } from "./icons";
import { useColorTheme } from "./theme";
import type { ThemePreference } from "./theme";

type Application = { app_id: string; name: string; package_name: string; created_at: number };
type Release = { id: number; version_code: number; version_name: string; apk_file: string; apk_url: string; apk_size: number; apk_sha256: string; release_note: string; rollout_percent: number; min_sdk: number; enabled: number; published_at: number };
type Patch = { id: number; target_version_code: number; patch_version: number; patch_file: string; patch_url: string; patch_size: number; patch_sha256: string; note: string; rollout_percent: number; enabled: number; published_at: number };
type Config = { key: string; value: string; min_version_code: number | null; max_version_code: number | null };
type Policy = { minSupportedVersionCode: number; configVersion: number };
type Scope = { appId: string; channel: string; token: string; name: string };
type View = "releases" | "patches" | "config" | "apps" | "github";
type Editor = { scope: Scope } & (
  { kind: "app"; record?: Application } | { kind: "publication"; patch: boolean } | { kind: "edit-release"; record: Release } |
  { kind: "rollout" | "toggle"; record: Release | Patch; patch: boolean } | { kind: "config"; record?: Config } | { kind: "delete-config"; record: Config }
);
type Values = { appId: string; name: string; packageName: string; versionCode: number; versionName: string; targetVersionCode: number; patchVersion: number; rollout: number; minSdk: number; url: string; sha256: string; size: number; note: string; apkUrl: string; percent: number; enabled: "true" | "false"; key: string; value: string; minVersionCode?: number | null; maxVersionCode?: number | null };
const identifier = /^[a-z0-9][a-z0-9._-]{0,63}$/;
const views: Record<View, { title: string; description: string; action: string; icon: IconName }> = {
  releases: { title: "整包版本", description: "管理 APK 安装包、发布状态与灰度放量。", action: "发布版本", icon: "releases" },
  patches: { title: "热修补丁", description: "为指定整包版本发布补丁并控制下发范围。", action: "发布补丁", icon: "patches" },
  config: { title: "远程配置", description: "管理配置内容及其适用的客户端版本范围。", action: "新增配置", icon: "config" },
  apps: { title: "应用管理", description: "注册应用，管理名称与独立的发布空间。", action: "注册应用", icon: "apps" },
  github: { title: "GitHub 同步", description: "接收 GitHub Release 事件，自动登记整包和补丁资产。", action: "保存配置", icon: "github" },
};
const appPath = (scope: Scope, suffix: string) => `/api/v1/apps/${encodeURIComponent(scope.appId)}/admin/${suffix}`;
const sameScope = (a: Scope, b: Scope) => a.token === b.token && a.appId === b.appId && a.channel === b.channel;
const errorText = (error: unknown) => error instanceof Error ? error.message : "操作失败，请稍后重试。";
const sizeText = (bytes: number) => !bytes ? "大小未登记" : bytes >= 1048576 ? `${(bytes / 1048576).toFixed(1)} MB` : `${Math.max(1, Math.round(bytes / 1024))} KB`;
const dateText = (value: number) => new Intl.DateTimeFormat("zh-CN", { month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false }).format(new Date(value));
const integerRule = (min = 1, max = Number.MAX_SAFE_INTEGER) => ({ required: true, validator: (_: unknown, value: unknown) => value !== undefined && value !== null && Number.isSafeInteger(value) && Number(value) >= min && Number(value) <= max ? Promise.resolve() : Promise.reject(new Error(`请输入 ${min} 至 ${max} 的整数`)) });

export default function App() {
  const colorTheme = useColorTheme();
  const dark = colorTheme.resolved === "dark";
  return <ConfigProvider locale={zhCN} theme={{ algorithm: dark ? antdTheme.darkAlgorithm : antdTheme.defaultAlgorithm, cssVar: {}, token: { colorPrimary: dark ? "#7da6ff" : "#2855b9", colorInfo: dark ? "#7da6ff" : "#2855b9", colorBgLayout: dark ? "#0b1220" : "#f4f6fa", colorBgContainer: dark ? "#111c2e" : "#ffffff", colorBgElevated: dark ? "#172338" : "#ffffff", colorText: dark ? "#edf2f9" : "#1e293b", colorTextSecondary: dark ? "#c0ccdc" : "#526176", colorBorder: dark ? "#344257" : "#cbd5e1", borderRadius: 8, fontFamily: 'Inter, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif', fontSize: 14, controlHeight: 38 }, components: { Table: { headerBg: dark ? "#172338" : "#f8fafc", headerColor: dark ? "#c0ccdc" : "#526176", rowHoverBg: dark ? "#18263b" : "#f8faff" }, Modal: { borderRadiusLG: 12 }, Button: { primaryShadow: "none" } } }}><AntApp><Console colorTheme={colorTheme} /></AntApp></ConfigProvider>;
}

function ThemeControl({ value, onChange }: { value: ThemePreference; onChange: (value: ThemePreference) => void }) {
  return <div className="theme-control"><Select<ThemePreference> aria-label="颜色主题" className="theme-select" value={value} onChange={onChange} prefix={<Icon name={value === "system" ? "monitor" : value === "dark" ? "moon" : "sun"} />} suffixIcon={<Icon name="chevronDown" />} options={[{ value: "light", label: "浅色" }, { value: "dark", label: "深色" }, { value: "system", label: "跟随系统" }]} /></div>;
}

type GithubDelivery = { deliveryId: string; releaseTag: string; status: "synced" | "failed"; message: string; createdAt: number };
type GithubConfig = { repository: string; enabled: boolean; releaseChannel: string; prereleaseChannel: string; rollout: number; hasSecret: boolean; webhookPath: string; deliveries: GithubDelivery[] };
type GithubValues = Pick<GithubConfig, "repository" | "enabled" | "releaseChannel" | "prereleaseChannel" | "rollout"> & { secret?: string };

function GithubChannelSelect({ value, onChange, "aria-label": label }: { value?: string; onChange?: (value: string) => void; "aria-label": string }) {
  const [search, setSearch] = useState("");
  const channels = Array.from(new Set(["release", "beta", ...(value ? [value] : []), ...(identifier.test(search) ? [search] : [])]));
  return <Select aria-label={label} value={value} showSearch searchValue={search} onSearch={setSearch} optionFilterProp="label" suffixIcon={<Icon name="chevronDown" />} options={channels.map((channel) => ({ value: channel, label: channel }))} onOpenChange={(open) => { if (!open) setSearch(""); }} onChange={(channel: string) => { setSearch(""); onChange?.(channel); }} notFoundContent="输入合法渠道名称后选择" />;
}

function GithubSettings({ app, token, onUnauthorized }: { app: Application; token: string; onUnauthorized: (expected: string) => void }) {
  const { message } = AntApp.useApp();
  const [form] = Form.useForm<GithubValues>();
  const [data, setData] = useState<GithubConfig | null>(null);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const generation = useRef(0);
  const controller = useRef<AbortController | null>(null);
  const savingRef = useRef(false);
  const active = useRef({ appId: app.app_id, token });
  active.current = { appId: app.app_id, token };
  const secret = Form.useWatch("secret", form) as string | undefined;
  const path = `/api/v1/apps/${encodeURIComponent(app.app_id)}/admin/github`;

  const reload = useCallback(async () => {
    controller.current?.abort();
    const abort = new AbortController(); controller.current = abort;
    const current = ++generation.current;
    const expected = { appId: app.app_id, token };
    const isCurrent = () => current === generation.current && expected.appId === active.current.appId && expected.token === active.current.token;
    setLoading(true); setError("");
    try {
      const next = await request<GithubConfig>(token, path, { signal: abort.signal });
      if (!isCurrent()) return;
      setData(next);
      form.setFieldsValue({ repository: next.repository, enabled: next.enabled, releaseChannel: next.releaseChannel, prereleaseChannel: next.prereleaseChannel, rollout: next.rollout, secret: "" });
    } catch (failure) {
      if (!isCurrent() || abort.signal.aborted) return;
      if (failure instanceof ApiError && failure.status === 401) onUnauthorized(expected.token);
      else setError(errorText(failure));
    } finally { if (isCurrent()) setLoading(false); }
  }, [app.app_id, token, path, form, onUnauthorized]);

  useEffect(() => {
    void reload();
    return () => { generation.current++; controller.current?.abort(); };
  }, [reload]);

  const save = async (values: GithubValues) => {
    if (savingRef.current || loading || !data) return;
    savingRef.current = true; setSaving(true); setError("");
    controller.current?.abort();
    const abort = new AbortController(); controller.current = abort;
    const current = ++generation.current;
    const expected = { appId: app.app_id, token };
    const isCurrent = () => current === generation.current && expected.appId === active.current.appId && expected.token === active.current.token;
    try {
      const body: GithubValues = { repository: values.repository.trim(), enabled: values.enabled, releaseChannel: values.releaseChannel, prereleaseChannel: values.prereleaseChannel, rollout: values.rollout, ...(values.secret ? { secret: values.secret } : {}) };
      const next = await request<GithubConfig>(token, path, { body, signal: abort.signal });
      if (!isCurrent()) return;
      setData(next);
      form.setFieldsValue({ repository: next.repository, enabled: next.enabled, releaseChannel: next.releaseChannel, prereleaseChannel: next.prereleaseChannel, rollout: next.rollout, secret: "" });
      void message.success("GitHub 同步配置已保存");
    } catch (failure) {
      if (!isCurrent() || abort.signal.aborted) return;
      if (failure instanceof ApiError && failure.status === 401) onUnauthorized(expected.token);
      else setError(errorText(failure));
    } finally { if (isCurrent()) { savingRef.current = false; setSaving(false); } }
  };

  const copy = async (value: string, label: string) => {
    try { await navigator.clipboard.writeText(value); void message.success(`${label}已复制`); }
    catch { void message.error("复制失败，请选中内容后手动复制。"); }
  };
  const generateSecret = () => {
    const bytes = crypto.getRandomValues(new Uint8Array(32));
    form.setFieldsValue({ secret: Array.from(bytes, (byte) => byte.toString(16).padStart(2, "0")).join("") });
    void message.info("已生成新密钥，请先复制到 GitHub 的 Secret，再保存配置。");
  };
  let webhookUrl = "";
  try { if (data?.webhookPath) webhookUrl = new URL(data.webhookPath, location.origin).href; } catch { /* 等待有效配置 */ }
  const manifest = JSON.stringify({ schemaVersion: 1, appId: app.app_id, packageName: app.package_name, release: { asset: "app.apk", versionCode: 100, versionName: "1.0.0", minSdk: 24, releaseNote: "本次更新说明" }, patches: [{ asset: "patch.apk", targetVersionCode: 99, patchVersion: 1, note: "修复说明" }] }, null, 2);
  const columns: TableColumnsType<GithubDelivery> = [
    { title: "Release", dataIndex: "releaseTag", width: 140, render: (value: string) => <strong>{value || "—"}</strong> },
    { title: "结果", dataIndex: "status", width: 100, render: (value: GithubDelivery["status"]) => <Tag color={value === "synced" ? "success" : "error"}>{value === "synced" ? "已同步" : "失败"}</Tag> },
    { title: "说明", dataIndex: "message", render: (value: string) => <div className="github-delivery-message">{value || "—"}</div> },
    { title: "时间", dataIndex: "createdAt", width: 145, render: (value: number) => dateText(value) },
    { title: "投递 ID", dataIndex: "deliveryId", width: 220, render: (value: string) => <span className="github-delivery-id" title={value}>{value}</span> },
  ];

  return <div className="github-page">
    {error && <Alert type="error" showIcon title="GitHub 配置操作失败" description={error} />}
    <div className="github-layout">
      <section className="panel github-config"><div className="panel-head"><div><h2 className="panel-title">同步配置</h2><p className="panel-subtitle">此配置属于当前应用，独立于页面所选渠道。</p></div><Button icon={<Icon name="refresh" />} loading={loading} disabled={saving} onClick={() => void reload()}>刷新</Button></div>
        <div className="github-panel-body">
          <div className="github-status"><Tag color={data?.enabled ? "processing" : "default"}>{data?.enabled ? "同步已开启" : "同步未开启"}</Tag><span>{data?.hasSecret ? "已配置 Webhook 密钥" : "尚未配置 Webhook 密钥"}</span></div>
          <Form form={form} layout="vertical" requiredMark={false} onFinish={save} disabled={loading || saving || !data} initialValues={{ repository: "", enabled: false, releaseChannel: "release", prereleaseChannel: "beta", rollout: 0, secret: "" }}>
            <Form.Item name="repository" label="GitHub 仓库" rules={[{ required: true, pattern: /^[A-Za-z0-9][A-Za-z0-9-]{0,38}\/(?!\.{1,2}$)[A-Za-z0-9_.-]{1,100}$/, max: 140, message: "请输入 owner/repo 格式的仓库名称" }]} extra="仅支持公开仓库，例如 example/my-app。"><Input aria-label="GitHub 仓库" placeholder="owner/repo" maxLength={140} /></Form.Item>
            <Form.Item name="enabled" label="自动同步" valuePropName="checked" extra="开启后接收该仓库的 Release 事件，按下方渠道和放量比例登记资产。"><Switch aria-label="自动同步" checkedChildren="开启" unCheckedChildren="关闭" /></Form.Item>
            <div className="form-grid two">
              <Form.Item name="releaseChannel" label="正式版渠道" rules={[{ required: true, pattern: identifier, message: "请输入合法的渠道标识" }]}><GithubChannelSelect aria-label="正式版渠道" /></Form.Item>
              <Form.Item name="prereleaseChannel" label="预发布渠道" rules={[{ required: true, pattern: identifier, message: "请输入合法的渠道标识" }]}><GithubChannelSelect aria-label="预发布渠道" /></Form.Item>
            </div>
            <Form.Item name="rollout" label="初始放量（%）" rules={[integerRule(0, 100)]} extra="新同步的整包或补丁使用此比例；建议先设为 0，再到发布页面逐步放量。"><InputNumber aria-label="GitHub 初始放量" min={0} max={100} precision={0} /></Form.Item>
            <Form.Item label="Webhook 密钥" extra={data?.hasSecret ? "原密钥不回显。留空保留原密钥，输入新值则替换；保存前请复制到 GitHub 的 Secret。" : "首次配置须设置 32–256 字符且无首尾空白的密钥，并填入 GitHub 的 Secret。"}>
              <div className="github-input-row"><Form.Item name="secret" noStyle rules={[{ validator: (_: unknown, value: string | undefined) => !value && data?.hasSecret || value && value.length >= 32 && value.length <= 256 && value.trim() === value ? Promise.resolve() : Promise.reject(new Error("请设置 32–256 字符的密钥，且不能包含首尾空白")) }]}><Input.Password aria-label="Webhook 密钥" autoComplete="new-password" maxLength={256} placeholder={data?.hasSecret ? "留空保留原密钥" : "输入或生成随机密钥"} /></Form.Item><Button icon={<Icon name="key" />} onClick={generateSecret}>随机生成</Button></div>
              <Button type="link" icon={<Icon name="copy" />} disabled={!secret || loading || saving} onClick={() => { if (secret) void copy(secret, "新密钥"); }}>复制新密钥</Button>
            </Form.Item>
            <div className="github-actions"><Button type="primary" htmlType="submit" loading={saving}>保存配置</Button></div>
          </Form>
          <div className="github-webhook"><label htmlFor="github-webhook-url">Webhook URL</label><div className="github-input-row github-url-row"><Input id="github-webhook-url" aria-label="Webhook URL" readOnly value={webhookUrl} placeholder={loading ? "正在加载…" : "加载配置后生成地址"} /><Button icon={<Icon name="copy" />} disabled={!webhookUrl} onClick={() => void copy(webhookUrl, "Webhook URL")}>复制地址</Button></div></div>
          <p className="github-note">APK 与补丁使用 GitHub Release 资产直链，不会镜像到 R2。客户端直接从 GitHub 下载，请确认用户网络可访问。</p>
        </div>
      </section>
      <section className="panel github-guide"><div className="panel-head"><h2 className="panel-title">接入步骤</h2></div><div className="github-panel-body">
        <ol className="github-guide-list">
          <li><strong>保存仓库与密钥</strong><p>填写公开仓库名称，生成或设置 Webhook 密钥，复制后保存配置。</p></li>
          <li><strong>在 GitHub 添加 Webhook</strong><p>进入仓库 <code>Settings → Webhooks → Add webhook</code>，将上方地址填入 <code>Payload URL</code>，选择 <code>Content type: application/json</code>，将相同密钥填入 <code>Secret</code>。</p></li>
          <li><strong>仅订阅 Releases 事件</strong><p>选择 <code>Let me select individual events</code>，仅勾选 <code>Releases</code>。服务使用 HMAC SHA-256 签名验证来源。</p></li>
          <li><strong>上传清单并发布 Release</strong><p>将固定名称 <code>hotupdate.json</code> 与清单中引用的 APK / 补丁文件作为同一次 Release 的资产上传。正式 Release 与预发布分别写入配置的渠道。</p></li>
        </ol>
        <div className="github-code-header"><span>hotupdate.json 示例</span><Button size="small" icon={<Icon name="copy" />} onClick={() => void copy(manifest, "清单示例")}>复制示例</Button></div><pre className="github-code"><code>{manifest}</code></pre>
        <p className="github-note"><code>schemaVersion</code> 固定为 1，<code>appId</code> 与 <code>packageName</code> 须匹配当前应用。<code>release</code> 和 <code>patches</code> 可按需保留，<code>asset</code> 须精确匹配资产文件名。</p>
        <p className="github-note"><code>sha256</code> 可填 64 位十六进制校验值；省略时使用 GitHub 资产的 <code>digest</code>。整包还可设置 <code>minSdk</code>、<code>releaseNote</code>，补丁可设置 <code>note</code>。</p>
      </div></section>
    </div>
    <section className="panel github-deliveries"><div className="panel-head"><div><h2 className="panel-title">最近同步结果</h2><p className="panel-subtitle">显示当前应用最近 10 次 Release 投递结果，刷新配置可更新记录。</p></div></div><Table<GithubDelivery> rowKey="deliveryId" columns={columns} dataSource={data?.deliveries.slice(0, 10) || []} loading={loading} pagination={false} scroll={{ x: 880 }} locale={{ emptyText: <Empty description="暂无同步记录，配置 Webhook 后发布一个 Release 即可开始同步。" /> }} /></section>
  </div>;
}

function Console({ colorTheme }: { colorTheme: ReturnType<typeof useColorTheme> }) {
  const { message } = AntApp.useApp();
  const [token, setToken] = useState(""); const tokenRef = useRef("");
  const [apps, setApps] = useState<Application[]>([]); const appsRef = useRef<Application[]>([]);
  const [appId, setAppId] = useState(""); const [channel, setChannel] = useState("release"); const [channelInput, setChannelInput] = useState("");
  const scopeRef = useRef<Scope>({ appId: "", channel: "release", token: "", name: "" });
  const [view, setView] = useState<View>("releases"); const [mobileOpen, setMobileOpen] = useState(false); const [isMobile, setIsMobile] = useState(() => matchMedia("(max-width: 760px)").matches); const [knownChannels, setKnownChannels] = useState<string[]>(["release", "beta"]);
  const [releases, setReleases] = useState<Release[]>([]); const [patches, setPatches] = useState<Patch[]>([]); const [configs, setConfigs] = useState<Config[]>([]); const [policy, setPolicy] = useState<Policy>({ minSupportedVersionCode: 0, configVersion: 0 });
  const [loading, setLoading] = useState(false); const [loadError, setLoadError] = useState(""); const [refreshing, setRefreshing] = useState(false);
  const [loginBusy, setLoginBusy] = useState(false); const [loginError, setLoginError] = useState("");
  const [editor, setEditor] = useState<Editor | null>(null); const editorRef = useRef<Editor | null>(null); const [form] = Form.useForm<Values>(); const [policyForm] = Form.useForm<{ versionCode: number }>();
  const [busy, setBusy] = useState(false); const busyRef = useRef(false); const [formError, setFormError] = useState(""); const [source, setSource] = useState("file"); const [file, setFile] = useState<File>(); const [progress, setProgress] = useState<{ phase: string; percent: number } | null>(null); const [policyBusy, setPolicyBusy] = useState(false);
  const epoch = useRef(0); const appsEpoch = useRef(0); const controller = useRef<AbortController | null>(null); const uploads = useRef(new Set<XMLHttpRequest>());
  const currentApp = apps.find((app) => app.app_id === appId); const info = views[view];

  const logout = useCallback((reason = "") => {
    controller.current?.abort(); epoch.current++; appsEpoch.current++; for (const xhr of uploads.current) xhr.abort(); uploads.current.clear();
    tokenRef.current = ""; scopeRef.current = { appId: "", channel: "release", token: "", name: "" }; appsRef.current = []; editorRef.current = null; busyRef.current = false;
    setToken(""); setApps([]); setAppId(""); setChannel("release"); setChannelInput(""); setReleases([]); setPatches([]); setConfigs([]); setPolicy({ minSupportedVersionCode: 0, configVersion: 0 }); setEditor(null); setBusy(false); setLoading(false); setLoadError(""); setLoginError(reason); setMobileOpen(false); message.destroy();
  }, [message]);
  const githubUnauthorized = useCallback((expected: string) => { if (expected === tokenRef.current) logout("会话已失效，请重新输入管理令牌。"); }, [logout]);
  const auth = useCallback(async <T,>(path: string, options: { body?: unknown; signal?: AbortSignal } = {}, expected = tokenRef.current): Promise<T> => {
    try { return await request<T>(expected, path, options); }
    catch (error) { if (error instanceof ApiError && error.status === 401 && expected === tokenRef.current) logout("会话已失效，请重新输入管理令牌。"); throw error; }
  }, [logout]);
  const post = async (scope: Scope, suffix: string, body: Record<string, unknown>) => {
    if (scope.token !== tokenRef.current) throw new Error("当前会话已结束。");
    return auth(appPath(scope, suffix), { body: { ...body, channel: scope.channel } }, scope.token);
  };

  const chooseApp = useCallback((id: string) => {
    controller.current?.abort(); epoch.current++; const app = appsRef.current.find((item) => item.app_id === id);
    scopeRef.current = { ...scopeRef.current, appId: id, name: app?.name || id }; setAppId(id);
  }, []);
  const loadScope = useCallback(async () => {
    controller.current?.abort(); const abort = new AbortController(); controller.current = abort; const loadEpoch = ++epoch.current; const scope = { ...scopeRef.current };
    if (!scope.appId || !scope.token) return;
    setLoading(true); setLoadError(""); setReleases([]); setPatches([]); setConfigs([]); setPolicy({ minSupportedVersionCode: 0, configVersion: 0 });
    const query = `?channel=${encodeURIComponent(scope.channel)}`;
    try {
      const [nextReleases, nextPatches, nextConfigs, nextPolicy] = await Promise.all([
        auth<Release[]>(appPath(scope, "releases") + query, { signal: abort.signal }, scope.token),
        auth<Patch[]>(appPath(scope, "patches") + query, { signal: abort.signal }, scope.token),
        auth<Config[]>(appPath(scope, "config") + query, { signal: abort.signal }, scope.token),
        auth<Policy>(appPath(scope, "policy") + query, { signal: abort.signal }, scope.token),
      ]);
      if (loadEpoch !== epoch.current || !sameScope(scope, scopeRef.current)) return;
      setReleases(nextReleases); setPatches(nextPatches); setConfigs(nextConfigs); setPolicy(nextPolicy); policyForm.setFieldsValue({ versionCode: nextPolicy.minSupportedVersionCode });
    } catch (error) { if (loadEpoch === epoch.current && sameScope(scope, scopeRef.current) && !(error instanceof DOMException && error.name === "AbortError")) setLoadError(errorText(error)); }
    finally { if (loadEpoch === epoch.current && sameScope(scope, scopeRef.current)) setLoading(false); }
  }, [auth, policyForm]);
  useEffect(() => { if (token && appId) void loadScope(); }, [token, appId, channel, loadScope]);
  useEffect(() => { document.title = `${token ? info.title : "管理员登录"} · 热更新控制台`; }, [info.title, token]);
  useEffect(() => () => { controller.current?.abort(); for (const xhr of uploads.current) xhr.abort(); }, []);
  useEffect(() => { const query = matchMedia("(max-width: 760px)"); const update = () => { setIsMobile(query.matches); if (!query.matches) setMobileOpen(false); }; query.addEventListener("change", update); return () => query.removeEventListener("change", update); }, []);
  useEffect(() => {
    if (!mobileOpen || !isMobile) return;
    const navigation = document.getElementById("main-navigation");
    const trigger = document.querySelector<HTMLButtonElement>('[aria-controls="main-navigation"]');
    const previousOverflow = document.body.style.overflow;
    document.body.style.overflow = "hidden";
    navigation?.querySelector<HTMLButtonElement>(".sidebar-close")?.focus();
    const close = (event: KeyboardEvent) => {
      if (event.key === "Escape") { event.preventDefault(); setMobileOpen(false); }
      if (event.key === "Tab") {
        const controls = Array.from(navigation?.querySelectorAll<HTMLElement>('button:not([disabled]), input:not([disabled]), [tabindex="0"]') || []).filter((element) => element.getClientRects().length > 0);
        const first = controls[0], last = controls[controls.length - 1];
        if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last?.focus(); }
        else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first?.focus(); }
      }
    };
    document.addEventListener("keydown", close);
    return () => { document.removeEventListener("keydown", close); document.body.style.overflow = previousOverflow; trigger?.focus(); };
  }, [mobileOpen, isMobile]);

  const refreshApps = async (preferred?: string) => {
    const expected = tokenRef.current; const generation = ++appsEpoch.current; setRefreshing(true);
    try {
      const items = await auth<Application[]>("/api/v1/admin/apps", {}, expected);
      if (expected !== tokenRef.current || generation !== appsEpoch.current) return;
      appsRef.current = items; setApps(items); const id = items.find((app) => app.app_id === preferred)?.app_id || items.find((app) => app.app_id === scopeRef.current.appId)?.app_id || items[0]?.app_id || "";
      chooseApp(id); if (id === appId && id) await loadScope();
    } catch (error) { if (expected === tokenRef.current) void message.error(errorText(error)); }
    finally { if (generation === appsEpoch.current) setRefreshing(false); }
  };
  const login = async (values: { token: string }) => {
    setLoginBusy(true); setLoginError(""); const candidate = values.token.trim();
    try {
      const items = await request<Application[]>(candidate, "/api/v1/admin/apps");
      if (!Array.isArray(items)) throw new Error("服务返回的应用列表不完整。");
      tokenRef.current = candidate; appsRef.current = items; const app = items[0];
      scopeRef.current = { token: candidate, appId: app?.app_id || "", name: app?.name || "", channel: "release" };
      setApps(items); setAppId(app?.app_id || ""); setToken(candidate); setChannel("release"); setChannelInput(""); setView(app ? "releases" : "apps");
    } catch (error) { setLoginError(errorText(error)); }
    finally { setLoginBusy(false); }
  };

  function openEditor(next: Omit<Editor, "scope"> | Editor) {
    const item = { ...next, scope: { ...scopeRef.current } } as Editor; editorRef.current = item; setEditor(item); setFormError(""); setSource("file"); setFile(undefined); setProgress(null); form.resetFields();
    if (item.kind === "app") form.setFieldsValue({ name: item.record?.name, appId: item.record?.app_id, packageName: item.record?.package_name });
    else if (item.kind === "publication") form.setFieldsValue({ rollout: 0, minSdk: 24, size: 0 });
    else if (item.kind === "edit-release") form.setFieldsValue({ note: item.record.release_note, apkUrl: item.record.apk_url });
    else if (item.kind === "rollout") form.setFieldsValue({ percent: item.record.rollout_percent, enabled: item.record.enabled ? "true" : "false" });
    else if (item.kind === "config") form.setFieldsValue({ key: item.record?.key, value: item.record?.value, minVersionCode: item.record?.min_version_code, maxVersionCode: item.record?.max_version_code });
  }
  const closeEditor = () => { if (!busyRef.current) { editorRef.current = null; setEditor(null); } };
  const primary = () => { if (view === "apps" || !appId) openEditor({ kind: "app" } as Editor); else if (view === "config") openEditor({ kind: "config" } as Editor); else openEditor({ kind: "publication", patch: view === "patches" } as Editor); };

  const submitEditor = async (values: Values) => {
    const item = editorRef.current; if (!item || busyRef.current) return; busyRef.current = true; setBusy(true); setFormError(""); const scope = item.scope;
    try {
      if (scope.token !== tokenRef.current) throw new Error("当前会话已结束。");
      if (item.kind === "app") {
        await auth("/api/v1/admin/apps", { body: { appId: values.appId, name: values.name.trim(), packageName: values.packageName } }, scope.token);
      } else if (item.kind === "publication") {
        const body: Record<string, unknown> = { rollout: values.rollout, note: values.note || "" };
        if (item.patch) { body.targetVersionCode = values.targetVersionCode; body.patchVersion = values.patchVersion; }
        else { body.versionCode = values.versionCode; body.versionName = values.versionName.trim(); body.minSdk = values.minSdk; }
        if (source === "link") {
          body.sha256 = values.sha256;
          if (item.patch) { body.patchUrl = https(values.url); body.patchSize = values.size || 0; }
          else { body.apkUrl = https(values.url); body.apkSize = values.size || 0; body.releaseNote = body.note; delete body.note; }
          await post(scope, item.patch ? "patches/link" : "releases/link", body);
        } else {
          if (!file?.size) throw new Error("请选择非空的安装包或补丁文件。"); if (file.size > 90 * 1024 * 1024) throw new Error("直接上传最多 90 MiB，更大文件请使用 HTTPS 外链。");
          setProgress({ phase: "正在计算 SHA-256…", percent: 0 }); body.sha256 = await checksum(file);
          if (editorRef.current !== item || scope.token !== tokenRef.current) throw new Error("当前会话已结束。");
          const query = new URLSearchParams(Object.entries({ ...body, channel: scope.channel }).map(([key, value]) => [key, String(value)]));
          if (new TextEncoder().encode(`${appPath(scope, item.patch ? "patches" : "releases")}?${query}`).length > 15_000) throw new Error("更新说明编码后过长，请缩短说明后重试，或改用 HTTPS 外链登记。");
          setProgress({ phase: "正在上传文件…", percent: 0 });
          await upload(scope.token, `${appPath(scope, item.patch ? "patches" : "releases")}?${query}`, file, (percent) => { if (editorRef.current === item) setProgress({ phase: percent === 100 ? "上传完成，正在校验并登记…" : "正在上传文件…", percent }); }, (xhr) => uploads.current.add(xhr), (xhr) => uploads.current.delete(xhr));
        }
      } else if (item.kind === "edit-release") await post(scope, "releases/edit", { versionCode: item.record.version_code, releaseNote: values.note || "", apkUrl: values.apkUrl ? https(values.apkUrl) : "" });
      else if (item.kind === "rollout" || item.kind === "toggle") {
        const identity = item.patch ? { targetVersionCode: (item.record as Patch).target_version_code, patchVersion: (item.record as Patch).patch_version } : { versionCode: (item.record as Release).version_code };
        await post(scope, item.patch ? "patch-rollout" : "rollout", { ...identity, percent: item.kind === "rollout" ? values.percent : item.record.rollout_percent, enabled: item.kind === "rollout" ? values.enabled === "true" : !item.record.enabled });
      } else if (item.kind === "config") {
        const min = values.minVersionCode ?? undefined, max = values.maxVersionCode ?? undefined;
        if (min !== undefined && max !== undefined && min > max) throw new Error("最低版本不能大于最高版本。");
        await post(scope, "config", { key: values.key, value: values.value || "", minVersionCode: min, maxVersionCode: max });
      } else if (item.kind === "delete-config") await post(scope, "config", { key: item.record.key, value: null });
      if (editorRef.current !== item || scope.token !== tokenRef.current) return;
      editorRef.current = null; setEditor(null); void message.success(item.kind === "publication" ? "发布成功" : item.kind === "delete-config" ? "配置已删除" : "已保存");
      if (item.kind === "app") { setView("apps"); await refreshApps(values.appId); } else if (sameScope(scope, scopeRef.current)) await loadScope();
    } catch (error) {
      if (error instanceof ApiError && error.status === 401 && scope.token === tokenRef.current) logout("会话已失效，请重新输入管理令牌。");
      else if (editorRef.current === item) setFormError(errorText(error));
    } finally { busyRef.current = false; setBusy(false); }
  };

  const savePolicy = async (values: { versionCode: number }) => {
    const scope = { ...scopeRef.current }; setPolicyBusy(true);
    try { await post(scope, "min-version", values); if (sameScope(scope, scopeRef.current)) { void message.success(values.versionCode ? `强更下限已设为 ${values.versionCode}` : "已取消强制更新下限"); await loadScope(); } }
    catch (error) { if (sameScope(scope, scopeRef.current)) void message.error(errorText(error)); }
    finally { setPolicyBusy(false); }
  };
  const status = (record: Release | Patch) => <Tag color={!record.enabled ? "default" : record.rollout_percent === 100 ? "success" : "warning"}>{!record.enabled ? "已停用" : record.rollout_percent === 100 ? "全量发布" : record.rollout_percent ? "灰度发布" : "待放量"}</Tag>;
  const rolloutCell = (value: number) => <span className="rollout-number">{value}<span className="muted">%</span></span>;
  const rowActions = (record: Release | Patch, patch: boolean) => <Space size={3} className="actions">{!patch && <Button type="text" size="small" onClick={() => openEditor({ kind: "edit-release", record: record as Release } as Editor)}>编辑</Button>}<Button size="small" onClick={() => openEditor({ kind: "rollout", record, patch } as Editor)}>放量</Button><Button type="text" size="small" danger={Boolean(record.enabled)} onClick={() => openEditor({ kind: "toggle", record, patch } as Editor)}>{record.enabled ? "停用" : "启用"}</Button></Space>;
  const releaseColumns: TableColumnsType<Release> = [
    { title: "版本", key: "version", width: 245, render: (_, record) => <><div className="cell-primary">{record.version_name} <Tag className="mono">{record.version_code}</Tag></div><div className="cell-secondary truncate" title={record.release_note}>{record.release_note || "暂无更新说明"}</div></> },
    { title: "发布状态", width: 118, render: (_, record) => status(record) }, { title: "放量", dataIndex: "rollout_percent", width: 85, render: rolloutCell },
    { title: "文件", width: 140, render: (_, record) => <><div className="cell-primary">{sizeText(record.apk_size)}</div><div className="cell-secondary">{record.apk_url ? "HTTPS 外链" : "R2 存储"} · SDK {record.min_sdk}+</div></> },
    { title: "发布时间", dataIndex: "published_at", width: 135, render: (value: number) => <span className="cell-secondary nowrap">{dateText(value)}</span> }, { title: "操作", key: "actions", width: 192, render: (_, record) => rowActions(record, false) },
  ];
  const patchColumns: TableColumnsType<Patch> = [
    { title: "补丁", width: 240, render: (_, record) => <><div className="cell-primary">补丁 #{record.patch_version}</div><div className="cell-secondary truncate" title={record.note}>{record.note || "暂无补丁说明"}</div></> },
    { title: "目标版本", dataIndex: "target_version_code", width: 115, render: (value: number) => <Tag className="mono">{value}</Tag> }, { title: "发布状态", width: 118, render: (_, record) => status(record) }, { title: "放量", dataIndex: "rollout_percent", width: 85, render: rolloutCell },
    { title: "文件", width: 130, render: (_, record) => <><div className="cell-primary">{sizeText(record.patch_size)}</div><div className="cell-secondary">{record.patch_url ? "HTTPS 外链" : "R2 存储"}</div></> }, { title: "操作", width: 145, render: (_, record) => rowActions(record, true) },
  ];
  const configColumns: TableColumnsType<Config> = [
    { title: "配置键", dataIndex: "key", width: 230, render: (value: string) => <span className="mono cell-primary">{value}</span> }, { title: "配置值", dataIndex: "value", render: (value: string) => <div className="config-value">{value}</div> },
    { title: "版本范围", width: 180, render: (_, record) => <span className="cell-secondary">{record.min_version_code == null && record.max_version_code == null ? "全部版本" : `${record.min_version_code ?? "不限"} — ${record.max_version_code ?? "不限"}`}</span> },
    { title: "操作", width: 140, render: (_, record) => <Space size={0}><Button type="text" size="small" onClick={() => openEditor({ kind: "config", record } as Editor)}>编辑</Button><Button type="text" size="small" danger onClick={() => openEditor({ kind: "delete-config", record } as Editor)}>删除</Button></Space> },
  ];

  const brand = <><span className="brand-symbol"><Icon name="logo" /></span><span className="brand-copy">热更新<span className="brand-subtitle">管理控制台</span></span></>;
  const empty = (title: string, description: string, action?: string) => <div className="empty-state"><Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={<><h3>{title}</h3><p>{description}</p></>}>{action && <Button onClick={primary}>{action}</Button>}</Empty></div>;
  const tableEmpty = loadError ? empty("暂时无法加载", "请检查连接后点击右上方刷新重试。") : !appId ? <div className="empty-state"><Empty description="先注册一个应用，开启第一次发布"><Button onClick={() => openEditor({ kind: "app" } as Editor)}>注册应用</Button></Empty></div> : view === "releases" ? empty("还没有发布版本", "上传一个安装包，或登记已有的 HTTPS 下载地址。", "发布第一个版本") : view === "patches" ? empty("还没有热修补丁", "为已发布的基线版本上传修复补丁。", "发布第一个补丁") : empty("配置项从这里开始", "添加配置键，按需要指定生效的客户端版本范围。", "新增配置");

  if (!token) return <section className="login-view" aria-labelledby="login-title">
    <div className="login-theme-switcher"><ThemeControl value={colorTheme.preference} onChange={colorTheme.select} /></div>
    <div className="login-card">
      <div className="login-brandmark">{brand}</div>
      <div className="login-heading"><h1 id="login-title">登录管理控制台</h1><p className="muted">管理应用版本、热修补丁与远程配置。</p></div>
      <Form layout="vertical" onFinish={login} requiredMark={false}>
        <Form.Item name="token" label="管理令牌" rules={[{ required: true, whitespace: true, message: "请输入管理令牌" }]} extra="令牌仅保留在当前页面内存中，刷新后需重新登录。"><Input.Password autoComplete="off" placeholder="输入 ADMIN_TOKEN" autoFocus /></Form.Item>
        {loginError && <Alert type="error" title={loginError} showIcon className="login-alert" />}
        <Button type="primary" htmlType="submit" loading={loginBusy} block icon={<Icon name="arrowRight" />} iconPlacement="end">登录</Button>
      </Form>
      <div className="login-footnote"><Icon name="shield" /><span>使用当前站点配置的管理令牌</span></div>
    </div>
  </section>;

  const editorTitle = !editor ? "" : editor.kind === "app" ? editor.record ? "修改应用名称" : "注册新应用" : editor.kind === "publication" ? editor.patch ? "发布热修补丁" : "发布整包版本" : editor.kind === "edit-release" ? `编辑版本 ${editor.record.version_name}` : editor.kind === "rollout" ? "调整放量与状态" : editor.kind === "toggle" ? `${editor.record.enabled ? "停用" : "启用"}${editor.patch ? "补丁" : "版本"}` : editor.kind === "delete-config" ? "删除配置项" : editor.record ? "编辑远程配置" : "新增远程配置";
  const destructive = editor?.kind === "delete-config" || editor?.kind === "toggle" && Boolean(editor.record.enabled);
  return <div className="app-shell">
    {isMobile && mobileOpen && <button className="sidebar-backdrop" aria-label="关闭导航" onClick={() => setMobileOpen(false)} />}
    <aside id="main-navigation" className={"sidebar" + (mobileOpen ? " is-open" : "")} aria-label="主导航" aria-hidden={isMobile && !mobileOpen || undefined} inert={isMobile && !mobileOpen}>
      <Button type="text" className="sidebar-close" aria-label="关闭导航" icon={<Icon name="close" />} onClick={() => setMobileOpen(false)} />
      <div className="brand">{brand}</div>
      <div className="app-switch"><label className="sidebar-label" htmlFor="app-select">当前应用</label><Select id="app-select" aria-label="选择应用" showSearch optionFilterProp="label" suffixIcon={<Icon name="chevronDown" />} value={appId || undefined} placeholder="请先注册应用" options={apps.map((app) => ({ value: app.app_id, label: app.name }))} onChange={(value: string) => { chooseApp(value); if (view === "apps") setView("releases"); }} /></div>
      <p className="sidebar-label">发布管理</p>
      <nav aria-label="发布管理">{(["releases", "patches", "config"] as View[]).map((key) => <Button key={key} type="text" className="nav-item" icon={<Icon name={views[key].icon} />} aria-current={view === key ? "page" : undefined} onClick={() => { setView(key); setMobileOpen(false); }}><span>{views[key].title}</span><span className="nav-count">{key === "releases" ? releases.length : key === "patches" ? patches.length : configs.length}</span></Button>)}</nav>
      <p className="sidebar-label nav-section-label">工作空间</p>
      <nav aria-label="工作空间"><Button type="text" className="nav-item" icon={<Icon name="github" />} aria-current={view === "github" ? "page" : undefined} onClick={() => { setView("github"); setMobileOpen(false); }}><span>GitHub 同步</span></Button><Button type="text" className="nav-item" icon={<Icon name="apps" />} aria-current={view === "apps" ? "page" : undefined} onClick={() => { setView("apps"); setMobileOpen(false); }}><span>应用管理</span><span className="nav-count">{apps.length}</span></Button></nav>
      <div className="sidebar-bottom"><div className="sidebar-account"><span className="user-dot"><Icon name="shield" /></span><div><strong>管理员</strong><span>当前页面会话</span></div></div><Button type="text" block icon={<Icon name="logout" />} onClick={() => logout()}>退出登录</Button></div>
    </aside>
    <main className="workspace" inert={isMobile && mobileOpen}>
      <header className="topbar"><div className="breadcrumb"><Button type="text" className="mobile-menu" aria-label="展开导航" aria-controls="main-navigation" aria-expanded={mobileOpen} icon={<Icon name="menu" />} onClick={() => setMobileOpen(!mobileOpen)} /><span className="workspace-context">{currentApp?.name || "工作空间"}</span><span aria-hidden="true">/</span><strong>{info.title}</strong></div><div className="topbar-actions"><ThemeControl value={colorTheme.preference} onChange={colorTheme.select} /></div></header>
      <div className="content">
        <section className="page-heading"><div className="page-copy"><h1>{info.title}</h1><p className="muted">{info.description}</p><div className="app-meta heading-context">{currentApp && view !== "apps" ? <><Tag>{view === "github" ? "应用级配置" : channel}</Tag><span className="mono muted">{currentApp.package_name}</span></> : <span className="muted">共 {apps.length} 个应用</span>}</div></div>{view !== "github" && <div className="page-actions"><Button icon={<Icon name="refresh" />} loading={loading || refreshing} onClick={() => void (view === "apps" ? refreshApps() : loadScope())}>刷新</Button><Button type="primary" icon={<Icon name="plus" />} onClick={primary} disabled={view !== "apps" && !appId}>{info.action}</Button></div>}</section>
        {loadError && view !== "apps" && view !== "github" && <Alert type="error" showIcon title="当前渠道加载失败" description={loadError} className="page-alert" />}
        {view !== "apps" && view !== "github" && appId && <>
          <div className="toolbar"><div className="channel-controls"><label htmlFor="channel-select">发布渠道</label><Select id="channel-select" aria-label="发布渠道" className="channel-select" showSearch optionFilterProp="label" suffixIcon={<Icon name="chevronDown" />} value={channel} searchValue={channelInput} onSearch={setChannelInput} notFoundContent="输入 1–64 位小写字母、数字、点、下划线或连字符" options={Array.from(new Set([...knownChannels, channel, ...(identifier.test(channelInput) ? [channelInput] : [])])).map((value) => ({ value, label: value === "release" ? "release · 正式版" : value === "beta" ? "beta · 测试版" : value + (knownChannels.includes(value) || value === channel ? "" : " · 创建渠道") }))} onChange={(value: string) => { if (!identifier.test(value)) return; controller.current?.abort(); epoch.current++; scopeRef.current = { ...scopeRef.current, channel: value }; setKnownChannels((items) => items.includes(value) ? items : [...items, value]); setChannelInput(""); if (channel === value) void loadScope(); else setChannel(value); }} /><span className="hint">搜索可创建自定义渠道，渠道之间独立发布。</span></div></div>
          <section className="stats-grid" aria-label="当前应用与渠道概况">{[["整包版本", releases.length, "当前渠道的版本记录"], ["热修补丁", patches.length, "针对指定版本的修复"], ["强更下限", policy.minSupportedVersionCode || "未设置", "低于此版本将提示强制更新"], ["配置版本", policy.configVersion, "保存配置后自动递增"]].map(([title, value, note]) => <article className="stat-card" key={String(title)}><p className="stat-label">{title}</p><p className="stat-value">{loading || loadError ? "—" : value}</p><p className="stat-foot">{note}</p></article>)}</section>
        </>}
        {view === "github" ? currentApp ? <GithubSettings key={appId} app={currentApp} token={token} onUnauthorized={githubUnauthorized} /> : <section className="panel"><Empty description="请先注册应用，再配置 GitHub 同步。"><Button type="primary" onClick={() => openEditor({ kind: "app" } as Editor)}>注册应用</Button></Empty></section> : view !== "apps" ? <>
          <section className="panel"><div className="panel-head"><div><h2 className="panel-title">{view === "releases" ? "版本记录" : view === "patches" ? "补丁记录" : "配置项"} <Tag>{view === "releases" ? releases.length : view === "patches" ? patches.length : configs.length}</Tag></h2><p className="panel-subtitle">{view === "releases" ? "发布后可逐步调整放量比例。" : view === "patches" ? "补丁匹配目标版本，存在整包更新时优先整包。" : "配置按应用、渠道和客户端版本范围下发。"}</p></div><Tag>{view === "releases" ? "APK" : view === "patches" ? "补丁" : "键值配置"}</Tag></div>{view === "releases" ? <Table<Release> rowKey="id" columns={releaseColumns} dataSource={releases} loading={loading} pagination={{ pageSize: 10, hideOnSinglePage: true, showSizeChanger: false }} scroll={{ x: 980 }} locale={{ emptyText: tableEmpty }} /> : view === "patches" ? <Table<Patch> rowKey="id" columns={patchColumns} dataSource={patches} loading={loading} pagination={{ pageSize: 10, hideOnSinglePage: true }} scroll={{ x: 900 }} locale={{ emptyText: tableEmpty }} /> : <Table<Config> rowKey="key" columns={configColumns} dataSource={configs} loading={loading} pagination={{ pageSize: 10, hideOnSinglePage: true }} scroll={{ x: 760 }} locale={{ emptyText: tableEmpty }} />}</section>
          {view === "releases" && appId && <section className="policy-card"><div><h2>最低支持版本</h2><p className="muted">低于此版本的客户端收到强更提示。需先有满足下限的全量整包；0 表示取消。</p></div><Form form={policyForm} layout="inline" className="policy-form" onFinish={savePolicy} disabled={loading || Boolean(loadError) || policyBusy}><Form.Item name="versionCode" rules={[integerRule(0)]}><InputNumber aria-label="最低支持 versionCode" min={0} precision={0} placeholder="0 表示取消" /></Form.Item><Form.Item><Button htmlType="submit" loading={policyBusy}>保存下限</Button></Form.Item></Form></section>}
        </> : <section><div className="view-heading"><h2>所有应用 <Tag>{apps.length}</Tag></h2><p className="muted">每个应用独立管理版本、文件和配置。</p></div><div className="app-cards">{apps.length ? apps.map((app) => <article className="app-card" key={app.app_id}><div className="app-card-head"><div className="app-avatar" aria-hidden="true"><Icon name="apps" /></div><Tag color={app.app_id === appId ? "processing" : undefined}>{app.app_id === appId ? "当前应用" : "应用"}</Tag></div><h3>{app.name}</h3><p className="mono cell-secondary">{app.app_id}</p><p className="cell-secondary app-package">{app.package_name}</p><div className="app-card-actions"><Button size="small" icon={<Icon name="arrowRight" />} iconPlacement="end" onClick={() => { chooseApp(app.app_id); setView("releases"); }}>管理发布</Button><Button size="small" type="text" onClick={() => openEditor({ kind: "app", record: app } as Editor)}>修改名称</Button></div></article>) : empty("还没有应用", "注册应用名称、固定标识和 Android 包名，开始管理发布。", "注册应用")}</div></section>}
      </div>
    </main>
    <Modal open={Boolean(editor)} title={<div><p className="eyebrow dialog-context">{editor?.kind === "app" ? "应用管理" : `${editor?.scope.name || ""} / ${editor?.scope.channel || ""}`}</p>{editorTitle}</div>} width={editor?.kind === "publication" ? 680 : 560} forceRender onCancel={closeEditor} onOk={() => form.submit()} okText={editor?.kind === "publication" ? "确认发布" : destructive ? "确认操作" : "保存"} confirmLoading={busy} closable={!busy} maskClosable={!busy} keyboard={!busy} cancelButtonProps={{ disabled: busy }} okButtonProps={{ danger: destructive }}><Form form={form} layout="vertical" requiredMark={false} onFinish={submitEditor} disabled={busy}>
      {editor?.kind === "app" && <><Form.Item name="name" label="应用名称" rules={[{ required: true, whitespace: true, max: 128, message: "请输入 1–128 字的应用名称" }]}><Input placeholder="例如：我的音乐" autoFocus /></Form.Item><Form.Item name="appId" label="应用标识 appId" extra="创建后不可变更。使用 1–64 位小写字母、数字、点、下划线或连字符。" rules={[{ required: true, pattern: identifier, message: "标识首位为字母或数字，仅允许小写字母、数字、点、下划线和连字符" }]}><Input readOnly={Boolean(editor.record)} maxLength={64} placeholder="my-app" /></Form.Item><Form.Item name="packageName" label="Android 包名" extra="包名与应用标识绑定，创建后不可变更。" rules={[{ required: true, pattern: /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/, max: 255, message: "请输入有效的 Android 包名" }]}><Input readOnly={Boolean(editor.record)} placeholder="com.example.myapp" /></Form.Item></>}
      {editor?.kind === "publication" && <><Segmented block options={[{ label: "上传文件", value: "file" }, { label: "HTTPS 外链", value: "link" }]} value={source} onChange={(value) => setSource(String(value))} disabled={busy} className="source-segmented" /><div className="form-grid two">{editor.patch ? <><Form.Item name="targetVersionCode" label="目标 versionCode" extra="须与客户端当前整包版本一致" rules={[integerRule()]}><InputNumber aria-label="目标 versionCode" min={1} precision={0} /></Form.Item><Form.Item name="patchVersion" label="补丁版本号" extra="同一目标版本内递增" rules={[integerRule(1, 2147483647)]}><InputNumber aria-label="补丁版本号" min={1} max={2147483647} precision={0} /></Form.Item></> : <><Form.Item name="versionCode" label="版本号 versionCode" rules={[integerRule()]}><InputNumber aria-label="版本号 versionCode" min={1} precision={0} /></Form.Item><Form.Item name="versionName" label="版本名称" rules={[{ required: true, whitespace: true, max: 128 }]}><Input placeholder="1.0.0" /></Form.Item><Form.Item name="minSdk" label="最低 Android SDK" rules={[integerRule(1, 10000)]}><InputNumber aria-label="最低 Android SDK" min={1} max={10000} precision={0} /></Form.Item></>}<Form.Item name="rollout" label="初始放量（%）" extra="建议先保持 0%，验证后再放量。" rules={[integerRule(0, 100)]}><InputNumber aria-label="初始放量" min={0} max={100} precision={0} /></Form.Item></div>{source === "file" ? <Form.Item label={editor.patch ? "补丁文件" : "APK 文件"} extra="直接上传最大 90 MiB，浏览器自动计算 SHA-256。"><Upload.Dragger accept={editor.patch ? ".apk,.zip,.dex,.jar" : ".apk"} multiple={false} maxCount={1} disabled={busy} fileList={file ? [{ uid: "selected", name: file.name, size: file.size }] : []} beforeUpload={(next) => { if (!next.size || next.size > 90 * 1024 * 1024) { void message.error("请选择非空且不超过 90 MiB 的文件，更大文件请用 HTTPS 外链。"); return Upload.LIST_IGNORE; } setFile(next); return false; }} onRemove={() => { setFile(undefined); return true; }}><div className="upload-glyph"><Icon name="upload" /></div><p className="ant-upload-text">点击或拖拽{editor.patch ? "补丁" : "安装包"}到这里</p><p className="ant-upload-hint">{file ? `${file.name} · ${sizeText(file.size)}` : "文件将安全写入 R2 对象存储"}</p></Upload.Dragger></Form.Item> : <><Form.Item name="url" label="HTTPS 下载地址" rules={[{ required: true, type: "url" }]} preserve={false}><Input placeholder="https://cdn.example.com/app.apk" maxLength={4096} /></Form.Item><Form.Item name="sha256" label="SHA-256" rules={[{ required: true, pattern: /^[a-fA-F0-9]{64}$/, message: "请输入 64 位十六进制校验值" }]} preserve={false}><Input className="mono" maxLength={64} placeholder="64 位十六进制校验值" /></Form.Item><Form.Item name="size" label="文件大小（字节）" extra="未知可保留 0。" rules={[integerRule(0)]}><InputNumber aria-label="文件大小（字节）" min={0} precision={0} /></Form.Item></>}<Form.Item name="note" label={editor.patch ? "补丁说明" : "更新说明"} rules={[{ max: 16384 }]}><Input.TextArea rows={4} placeholder="向使用者说明本次更新内容" /></Form.Item><p className="hint">{editor.patch ? "补丁需要与基线 APK 的插桩配置匹配。" : "同一版本的文件内容不可替换，更新内容时请递增版本号。"}</p></>}
      {editor?.kind === "edit-release" && <><Form.Item name="note" label="更新说明" rules={[{ max: 16384 }]}><Input.TextArea rows={4} /></Form.Item><Form.Item name="apkUrl" label="下载外链" extra={editor.record.apk_file ? "留空使用已上传的 R2 安装包，外链内容须与原文件 SHA-256 一致。" : "此版本仅有外链，不能清空。外链内容须与原文件 SHA-256 一致。"} rules={[{ required: !editor.record.apk_file }, { type: "url" }]}><Input maxLength={4096} /></Form.Item></>}
      {editor?.kind === "rollout" && <><p className="muted">同一设备稳定命中灰度。100% 表示向所有符合条件的客户端发布。</p><Form.Item name="percent" label="放量比例（%）" rules={[integerRule(0, 100)]}><InputNumber aria-label="放量比例" min={0} max={100} precision={0} /></Form.Item><Form.Item name="enabled" label="发布状态"><Select suffixIcon={<Icon name="chevronDown" />} options={[{ label: "启用，可向客户端下发", value: "true" }, { label: "停用，停止下发", value: "false" }]} /></Form.Item></>}
      {editor?.kind === "toggle" && <><p>{editor.record.enabled ? "停用后将停止下发，并阻止通过当前服务下载 R2 文件。" : "启用后，符合放量条件的客户端可获取此发布。"}</p>{Boolean(editor.record.enabled) && <Alert type="warning" showIcon title="已下载或已生效的补丁，以及已公布的外链无法撤回。" />}</>}
      {editor?.kind === "config" && <><Form.Item name="key" label="配置键" rules={[{ required: true, whitespace: true, max: 128 }]}><Input readOnly={Boolean(editor.record)} placeholder="例如：notice" /></Form.Item><Form.Item name="value" label="配置值" extra="按字符串原样保存。JSON 可直接粘贴，客户端按约定解析。" rules={[{ max: 16384 }]}><Input.TextArea rows={4} /></Form.Item><div className="form-grid two"><Form.Item name="minVersionCode" label="最低 versionCode"><InputNumber aria-label="最低 versionCode" min={0} precision={0} placeholder="不限" /></Form.Item><Form.Item name="maxVersionCode" label="最高 versionCode"><InputNumber aria-label="最高 versionCode" min={0} precision={0} placeholder="不限" /></Form.Item></div></>}
      {editor?.kind === "delete-config" && <><p>确认删除 <strong className="mono">{editor.record.key}</strong>？</p><p className="muted">下一次同步时，该配置将从符合条件的客户端缓存中移除。</p></>}
      {progress && <div className="upload-progress"><p>{progress.phase}</p><Progress percent={progress.percent} status={busy ? "active" : "normal"} /></div>}{formError && <Alert type="error" showIcon title={formError} className="form-alert" />}
    </Form></Modal>
  </div>;
}
