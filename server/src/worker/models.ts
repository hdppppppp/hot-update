export interface Env {
  DB: D1Database;
  ASSETS: Fetcher;
  UPDATE_CACHE?: KVNamespace;
  ADMIN_TOKEN?: string;
  /** 可选自定义下载域名；不配置时取当前请求 origin。 */
  PUBLIC_ENDPOINT?: string;
}

export type App = { app_id: string; name: string; package_name: string; created_at: number };
export type Release = {
  id: number; app_id: string; channel: string; version_code: number; version_name: string;
  apk_file: string; apk_url: string; apk_size: number; apk_sha256: string; release_note: string;
  rollout_percent: number; min_sdk: number; enabled: number; published_at: number;
};
export type Patch = {
  id: number; app_id: string; channel: string; target_version_code: number; patch_version: number;
  patch_file: string; patch_url: string; patch_size: number; patch_sha256: string; note: string;
  activation_mode: "immediate" | "restart";
  rollout_percent: number; enabled: number; published_at: number;
};
export type Config = { key: string; value: string; min_version_code: number | null; max_version_code: number | null };
