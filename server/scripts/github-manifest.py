#!/usr/bin/env python3
"""Generate the hotupdate.json asset for an Android host's GitHub Release.

Uses only the Python standard library. Version metadata comes from the actual
AGP APK output when --output-metadata is supplied; no Gradle files are inspected.
"""

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path


MAX_SAFE_INTEGER = 9_007_199_254_740_991
MAX_PATCH_VERSION = 2_147_483_647
APP_ID = re.compile(r"[a-z0-9][a-z0-9._-]{0,63}")
PACKAGE_NAME = re.compile(r"[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)+")


def integer(value, label, minimum=1, maximum=MAX_SAFE_INTEGER):
    if type(value) is not int or not minimum <= value <= maximum:
        raise ValueError(f"{label} 必须是 {minimum} 至 {maximum} 的整数")
    return value


def artifact(value, label, extensions):
    path = Path(value)
    if not path.is_file():
        raise ValueError(f"{label}文件不存在或不是普通文件：{path}")
    if path.suffix.lower() not in extensions:
        raise ValueError(f"{label}扩展名须为 {' / '.join(sorted(extensions))}：{path.name}")
    if path.stat().st_size == 0:
        raise ValueError(f"{label}文件不能为空：{path}")
    return path


def checksum(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def output_version(metadata_path, apk, package_name):
    try:
        metadata = json.loads(metadata_path.read_text(encoding="utf-8-sig"))
    except json.JSONDecodeError as error:
        raise ValueError(f"AGP output-metadata.json 不是有效 JSON：{error.msg}") from error
    if not isinstance(metadata, dict) or not isinstance(metadata.get("elements"), list):
        raise ValueError("AGP output-metadata.json 必须包含 elements 数组")
    if "applicationId" in metadata and metadata["applicationId"] != package_name:
        raise ValueError("AGP applicationId 与 --package-name 不一致，请选择正确应用的构建产物")

    exact, same_name = [], []
    for element in metadata["elements"]:
        if not isinstance(element, dict) or not isinstance(element.get("outputFile"), str):
            continue
        output_file = Path(element["outputFile"].replace("\\", "/"))
        if (metadata_path.parent / output_file).resolve() == apk.resolve():
            exact.append(element)
        if output_file.name == apk.name:
            same_name.append(element)
    # Build artifacts may have been copied into a release staging directory.
    # A unique matching basename is safe to select; split outputs never guess.
    matches = exact or same_name
    if len(matches) != 1:
        raise ValueError(f"AGP elements 中须有且仅有一个与 APK {apk.name} 匹配的 outputFile；找到 {len(matches)} 个")
    element = matches[0]
    code = integer(element.get("versionCode"), "AGP versionCode")
    name = element.get("versionName")
    if not isinstance(name, str) or not name.strip() or len(name.strip()) > 128:
        raise ValueError("AGP versionName 必须为 1–128 字的非空字符串")
    return code, name.strip()


def parser():
    cli = argparse.ArgumentParser(
        description="为公开 GitHub Release 生成 hotupdate.json；整包和补丁可单独或一起登记。",
        epilog="先向草稿 Release 上传清单和全部引用文件，再 publish，服务端才会收到完整的 published 事件。",
    )
    cli.add_argument("--app-id", required=True, help="后台登记的固定应用 ID")
    cli.add_argument("--package-name", required=True, help="后台绑定的 Android 包名")
    cli.add_argument("--output", required=True, type=Path, help="输出清单路径，上传到 Release 时须名为 hotupdate.json")
    release = cli.add_argument_group("整包（可选）")
    release.add_argument("--apk", help="实际 APK 文件路径")
    release.add_argument("--output-metadata", type=Path, help="该次 AGP 构建的 output-metadata.json，与手动版本参数互斥")
    release.add_argument("--version-code", type=int, help="无 AGP 元数据时手动指定 versionCode")
    release.add_argument("--version-name", help="无 AGP 元数据时手动指定 versionName")
    release.add_argument("--min-sdk", type=int, help="APK 的最低 Android SDK，默认 24")
    release.add_argument("--release-note", help="可选整包更新说明")
    patch = cli.add_argument_group("单个补丁（可选）")
    patch.add_argument("--patch", help="补丁文件路径（.apk / .zip / .dex / .jar）")
    patch.add_argument("--target-version-code", type=int, help="补丁对应的精确基线 versionCode")
    patch.add_argument("--patch-version", type=int, help="同一基线内递增的补丁号")
    patch.add_argument("--patch-note", help="可选补丁说明")
    patch.add_argument("--activation-mode", choices=("immediate", "restart"), default="immediate",
                       help="补丁生效方式：immediate 或 restart（默认 immediate）")
    return cli


def manifest(args):
    if not APP_ID.fullmatch(args.app_id):
        raise ValueError("--app-id 须为 1–64 位小写字母、数字、点、下划线或连字符，首位为字母或数字")
    if not PACKAGE_NAME.fullmatch(args.package_name) or len(args.package_name) > 255:
        raise ValueError("--package-name 不是有效的 Android 包名，或超过 255 字")
    if not args.apk and not args.patch:
        raise ValueError("至少提供 --apk 或 --patch")
    if not args.apk and any(value is not None for value in (
        args.output_metadata, args.version_code, args.version_name, args.min_sdk, args.release_note,
    )):
        raise ValueError("整包版本、元数据或说明参数需要同时提供 --apk")
    if not args.patch and any(value is not None for value in (
        args.target_version_code, args.patch_version, args.patch_note,
    )):
        raise ValueError("补丁版本或说明参数需要同时提供 --patch")
    if not args.patch and args.activation_mode != "immediate":
        raise ValueError("--activation-mode restart 需要同时提供 --patch")

    result = {"schemaVersion": 1, "appId": args.app_id, "packageName": args.package_name}
    input_paths = []
    if args.apk:
        apk = artifact(args.apk, "APK", {".apk"})
        input_paths.append(apk)
        if args.output_metadata:
            if args.version_code is not None or args.version_name is not None:
                raise ValueError("--output-metadata 与 --version-code / --version-name 不能同时使用")
            if not args.output_metadata.is_file():
                raise ValueError(f"AGP 元数据文件不存在：{args.output_metadata}")
            input_paths.append(args.output_metadata)
            code, name = output_version(args.output_metadata, apk, args.package_name)
        else:
            if args.version_code is None or args.version_name is None:
                raise ValueError("--apk 需要 --output-metadata，或同时提供 --version-code 和 --version-name")
            code = integer(args.version_code, "--version-code")
            name = args.version_name.strip()
            if not name or len(name) > 128:
                raise ValueError("--version-name 必须为 1–128 字的非空字符串")
        release = {"asset": apk.name, "versionCode": code, "versionName": name,
                   "minSdk": integer(args.min_sdk if args.min_sdk is not None else 24, "--min-sdk", maximum=10_000),
                   "sha256": checksum(apk)}
        if args.release_note is not None:
            if len(args.release_note) > 16_384:
                raise ValueError("--release-note 不得超过 16384 字")
            release["releaseNote"] = args.release_note
        result["release"] = release

    if args.patch:
        patch = artifact(args.patch, "补丁", {".apk", ".zip", ".dex", ".jar"})
        input_paths.append(patch)
        if args.apk and patch.name == Path(args.apk).name:
            raise ValueError("APK 与补丁的文件名不能相同；同一个 Release 的 asset 名称必须唯一")
        entry = {"asset": patch.name,
                 "targetVersionCode": integer(args.target_version_code, "--target-version-code"),
                 "patchVersion": integer(args.patch_version, "--patch-version", maximum=MAX_PATCH_VERSION),
                 "activationMode": args.activation_mode,
                 "sha256": checksum(patch)}
        if args.patch_note is not None:
            if len(args.patch_note) > 16_384:
                raise ValueError("--patch-note 不得超过 16384 字")
            entry["note"] = args.patch_note
        result["patches"] = [entry]

    if any(args.output.resolve() == path.resolve() for path in input_paths):
        raise ValueError("--output 不能覆盖 APK、补丁或 AGP 元数据输入文件")
    return result


def main():
    cli = parser()
    args = cli.parse_args()
    try:
        data = manifest(args)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    except (OSError, ValueError, UnicodeError) as error:
        cli.exit(2, f"错误：{error}\n")
    print(f"已生成 {args.output}；将其作为 hotupdate.json 与引用文件一起上传至同一个草稿 Release，再发布。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
