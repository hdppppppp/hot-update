/** Android AppUpdateApi 与 Workers 共用的 bootstrap 响应语义。 */
export type UpdateDescriptor =
  | { available: false; forced: false; minSupportedVersionCode: number }
  | {
      available: true;
      forced: boolean;
      versionCode: number;
      versionName: string;
      apkUrl: string;
      apkSize: number;
      apkSha256: string;
      releaseNote: string;
      minSupportedVersionCode: number;
    };

export type PatchDescriptor =
  | { available: false }
  | {
      available: true;
      patchVersion: number;
      targetVersionCode: number;
      url: string;
      size: number;
      sha256: string;
      note: string;
      activationMode: "immediate" | "restart";
    };

export type BootstrapData = {
  appId: string;
  packageName: string;
  update: UpdateDescriptor;
  patch: PatchDescriptor;
  config: Record<string, string>;
  configVersion: number;
};
