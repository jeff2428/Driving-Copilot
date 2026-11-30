"""Build and publish a signed RoadGuard APK from a committed main branch."""
import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
from urllib.request import urlopen
from pathlib import Path

from bump_version import PROPS_FILE, JSON_FILE, read_properties, write_properties

ROOT = Path(__file__).resolve().parents[1]
REPO = "jeff2428/Driving-Copilot"
RELEASE_NOTES = """1. 圖資與雪山隧道資訊顯示資料來源狀態。
2. 所有使用者皆可直接同步圖資。
3. 行車軌跡支援本機刪除及檔案分享。"""


def run(*args: str) -> None:
    subprocess.run(args, cwd=ROOT, check=True)


def output(*args: str) -> str:
    return subprocess.check_output(args, cwd=ROOT, text=True, encoding="utf-8").strip()


PACKAGE = "tw.roadguard.aegis"
DEBUG_RELEASE_SIGNER = "fe0f8ffa346645864f75ae4d9176c12160098a0538e277bb7b011f2817330195"


def sdk_tool(name: str) -> str:
    suffix = {"apksigner": ".bat", "aapt": ".exe"}.get(name, "") if os.name == "nt" else ""
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    if not sdk and os.name == "nt":
        sdk = str(Path(os.environ["LOCALAPPDATA"]) / "Android" / "Sdk")
    if not sdk:
        raise ValueError("請設定 ANDROID_HOME")
    tool = Path(sdk) / "build-tools" / "35.0.0" / (name + suffix)
    if not tool.is_file():
        raise ValueError(f"缺少 Android SDK build-tools 35.0.0 的 {name}")
    return str(tool)


def inspect_apk(apk: Path, version_code: int, version_name: str) -> tuple[str, bool]:
    certs = output(sdk_tool("apksigner"), "verify", "--print-certs", str(apk))
    signers = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$", certs, re.M)
    if len(signers) != 1:
        raise ValueError("APK 必須具備單一有效簽章")
    badging = output(sdk_tool("aapt"), "dump", "badging", str(apk))
    expected = f"package: name='{PACKAGE}' versionCode='{version_code}' versionName='{version_name}'"
    if not badging.startswith(expected):
        raise ValueError("APK 套件或版本與發布清單不符")
    return signers[0].lower(), "CN=Android Debug" in certs


def verify_candidate(apk: Path, code: int, name: str, expected: str) -> None:
    signer, debug = inspect_apk(apk, code, name)
    if debug or signer != expected:
        raise ValueError("拒絕發布：APK 簽章不符或使用 Debug 憑證")


def verify_previous(manifest: dict, expected: str, migrate_from_debug: bool) -> None:
    name = manifest["versionName"]
    if not re.fullmatch(r"\d+\.\d+\.\d+", name):
        raise ValueError("上版版本號格式不符")
    url = f"https://github.com/{REPO}/releases/download/v{name}/TW-RoadGuard-Aegis.apk"
    with tempfile.TemporaryDirectory() as tmp:
        apk = Path(tmp) / "previous.apk"
        with urlopen(url, timeout=30) as response, apk.open("wb") as file:
            shutil.copyfileobj(response, file)
        if hashlib.sha256(apk.read_bytes()).hexdigest() != manifest["apkSha256"].lower():
            raise ValueError("上版 APK 與已發布清單的 SHA-256 不符")
        signer, debug = inspect_apk(apk, int(manifest["versionCode"]), name)
    if debug:
        if signer != DEBUG_RELEASE_SIGNER or not migrate_from_debug:
            raise ValueError("上版使用 Debug 憑證。確認已通知既有使用者換簽遷移後，再用 --migrate-from-debug")
    elif signer != expected:
        raise ValueError("正式簽章與上版不一致，無法覆蓋升級")


def publish(migrate_from_debug: bool = False) -> None:
    if output("git", "branch", "--show-current") != "main" or output("git", "status", "--porcelain"):
        raise ValueError("請先在 main 分支提交並檢查所有預定發布的變更")
    run("git", "fetch", "origin", "main")
    if output("git", "rev-list", "--count", "HEAD..origin/main") != "0":
        raise ValueError("請先同步 origin/main 並重新驗證")
    wrapper = ["cmd", "/c", "gradlew.bat"] if os.name == "nt" else ["sh", "./gradlew"]
    run(*(["cmd", "/c", "make.bat", "check"] if os.name == "nt" else ["make", "check"]))
    props = read_properties(PROPS_FILE)
    manifest = json.loads(JSON_FILE.read_text(encoding="utf-8"))
    expected_signer = os.getenv("ROADGUARD_SIGNER_SHA256", "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", expected_signer):
        raise ValueError("請設定已審核的 ROADGUARD_SIGNER_SHA256")
    verify_previous(manifest, expected_signer, migrate_from_debug)
    old_props = PROPS_FILE.read_bytes()
    # A version-only commit records a pending publication and lets the same tag resume.
    pending = output("git", "log", "-1", "--format=%s") == f"Prepare Android v{props['VERSION_NAME']}"
    if not pending:
        parts = props["VERSION_NAME"].split(".")
        parts[-1] = str(int(parts[-1]) + 1)
        props.update(VERSION_NAME=".".join(parts), VERSION_CODE=str(int(props["VERSION_CODE"]) + 1))
        write_properties(PROPS_FILE, props)
    tag = "v" + props["VERSION_NAME"]
    notes = f"版本 {tag} 更新：\n{RELEASE_NOTES}"
    if migrate_from_debug:
        notes = ("既有 Debug 版無法直接覆蓋升級。請先備份重要設定或資料，再解除舊版安裝，"
                 "並從此頁安裝正式簽章版。\n\n" + notes)
    try:
        run(*wrapper, ":app:assembleRelease")
        release_apk = ROOT / "app/build/outputs/apk/release/app-release.apk"
        verify_candidate(release_apk, int(props["VERSION_CODE"]), props["VERSION_NAME"], expected_signer)
    except BaseException:
        if not pending:
            PROPS_FILE.write_bytes(old_props)
        raise
    if not pending:
        run("git", "commit", "--only", "-m", "Prepare Android " + tag, "--", "version.properties")
    head = output("git", "rev-parse", "HEAD")
    run("git", "push", "origin", head + ":refs/tags/" + tag)
    with tempfile.TemporaryDirectory() as tmp:
        asset = Path(tmp) / "TW-RoadGuard-Aegis.apk"
        remote = subprocess.run(["gh", "release", "view", tag, "--repo", REPO], cwd=ROOT, capture_output=True)
        if remote.returncode == 0:
            run("gh", "release", "download", tag, "--repo", REPO, "--pattern", asset.name, "--dir", tmp)
        else:
            shutil.copyfile(release_apk, asset)
            run("gh", "release", "create", tag, str(asset), "--repo", REPO, "--verify-tag", "--title", tag, "--notes", notes)
        verify_candidate(asset, int(props["VERSION_CODE"]), props["VERSION_NAME"], expected_signer)
        if hashlib.sha256(asset.read_bytes()).digest() != hashlib.sha256(release_apk.read_bytes()).digest():
            raise ValueError("GitHub Release 的 APK 與本次已驗證的 APK 不符")
        manifest.update(versionCode=int(props["VERSION_CODE"]), versionName=props["VERSION_NAME"],
                        apkSha256=hashlib.sha256(asset.read_bytes()).hexdigest(),
                        apkDownloadUrl=f"https://github.com/{REPO}/releases/download/{tag}/{asset.name}",
                        releaseNotes=notes)
    JSON_FILE.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    run("git", "commit", "--only", "-m", "Publish Android " + tag, "--", "cloud_data/app_version.json")
    run("git", "push", "origin", "HEAD:main")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--migrate-from-debug", action="store_true")
    args = parser.parse_args()
    if args.dry_run:
        print("make check → 正式版建置 → 版本標籤 → 上傳 APK → 發布校驗碼與版本檔")
    else:
        publish(args.migrate_from_debug)
