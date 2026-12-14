"""Build a separate Android test app, run on a disposable AVD and publish only typed results."""
import argparse
import hashlib
import json
import os
import re
import shutil
import socket
import subprocess as sp
import sys
import tempfile
import threading
import time
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
SDK = Path(os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT") or "missing")
WIN = os.name == "nt"
SUFFIX = ".exe" if WIN else ""
ADB = SDK / "platform-tools" / ("adb" + SUFFIX)
APK = ROOT / "clients/android/app/build/outputs/apk/debug/app-debug.apk"
PACKAGE = "com.hentaipark.hentai_park.sitetests"
SUITE = PACKAGE + "/com.hentaipark.hentai_park.SiteSuite"
IMAGE = "system-images;android-35;google_apis;x86_64"
REPORT = ROOT / "tests/site-report.md"
STEPS = ("manifest feed ranking filters page2 detail search cover comments comic novel offers game "
         "card media reverse targets resolve article magnets runner").split()
STEP_SET = set(STEPS)
CODES = set("OK WEB_ONLY MANUAL LOGIN NETWORK DNS FIREWALL DENIED BLOCKED TIMEOUT CANCELLED "
            "UNSUPPORTED UNAVAILABLE CONFIG PARSE LIMIT STORAGE ERROR EMPTY DECODE MISMATCH "
            "REPEATED NO_MATCH NO_TARGET DEMO_ONLY".split())
EVENTS = set("WEBVIEW CHALLENGE CONFIRM READY RETRY NET_RETRY".split())
HIDDEN = sp.CREATE_NO_WINDOW if WIN else 0


def check(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def tail_lines(raw_bytes, limit=20):
    lines = [line.rstrip() for line in raw_bytes.decode("utf-8", errors="replace").splitlines() if line.strip()]
    return "\n".join(lines[-limit:])


def run(*args, timeout=120, env=None, stdin=None, required=True, label=None):
    result = sp.run(args, input=stdin, cwd=ROOT, env=env, stdout=sp.PIPE, stderr=sp.PIPE,
                    timeout=timeout, creationflags=HIDDEN)
    if required and result.returncode != 0:
        detail = tail_lines(result.stderr or result.stdout)
        if detail:
            print(f"--- {label or args[0]} stderr/stdout tail ---\n{detail}", file=sys.stderr, flush=True)
        raise RuntimeError(f"{label or Path(str(args[0])).name} failed (exit {result.returncode})")
    return result.stdout.decode("utf-8", errors="replace").strip()


def git_revision():
    head = run("git", "rev-parse", "--short=12", "HEAD", required=False)
    if not re.fullmatch(r"[0-9a-f]{7,40}", head):
        return "unknown"
    dirty = bool(run("git", "status", "--porcelain", required=False))
    return f"{head}-dirty" if dirty else head


def apk_sha256_prefix():
    digest = hashlib.sha256()
    with APK.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()[:16]


def verify_apk():
    check(APK.is_file(), "Missing test APK; run without --skip-build")
    meta = APK.parent / "output-metadata.json"
    check(meta.is_file(), "Missing output-metadata.json")
    check(json.loads(meta.read_bytes())["applicationId"] == PACKAGE, "Wrong test package")
    with ZipFile(APK) as apk:
        index = json.loads(apk.read("assets/sources/index.json"))["sources"]
        check(index == json.loads((ROOT / "assets/sources/index.json").read_bytes())["sources"],
              "Stale source index")
        for row in index:
            check(re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", row["key"]) and
                  re.fullmatch(r"\d{1,5}\.\d{1,5}\.\d{1,5}", row["version"]), "Invalid public manifest")
            file = "assets/sources/" + row["file"]
            check(apk.read(file) == (ROOT / file).read_bytes(), "Stale source script")
    check(index and len({row["key"] for row in index}) == len(index), "Invalid source list")
    return index


def find_gradle(env):
    gradle = "gradle.bat" if WIN else "gradle"
    cache = Path(env.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "wrapper/dists"
    for pattern in ("gradle-9.3.1-*/*/gradle-9.3.1/bin/" + gradle, "gradle-*/*/gradle-*/bin/" + gradle):
        matches = sorted(cache.glob(pattern), reverse=True)
        if matches:
            return str(matches[0])
    return shutil.which(gradle)


def build(env, skip_build=False):
    if not skip_build:
        tool = find_gradle(env)
        check(tool, "Gradle required")
        run(tool, "-p", "clients/android", ":app:assembleDebug", "-PparkSiteTests=true",
            "-PparkAbis=x86_64", "--console=plain", env=env, timeout=3600, label="gradle assembleDebug")
    return verify_apk()


def port_number():
    devices = run(ADB, "devices", label="adb devices")
    for port in range(5580, 5680, 2):
        if f"emulator-{port}" in devices:
            continue
        try:
            with socket.socket() as a, socket.socket() as b:
                a.bind(("127.0.0.1", port))
                b.bind(("127.0.0.1", port + 1))
                return port
        except OSError:
            continue
    raise RuntimeError("No emulator port")


def step_parts(value):
    code, sep, flags = value.partition("/")
    return code, (flags.split("+") if sep else [])


def validate(row):
    check(isinstance(row, dict) and ("manifest" in row or row.get("runner") == "ERROR"),
          "Missing manifest/runner step")
    allowed = STEP_SET | {"elapsed"}
    check(set(row) <= allowed, "Unknown test step")
    for key, value in row.items():
        if key == "elapsed":
            check(isinstance(value, int) and not isinstance(value, bool) and 0 <= value <= 3600,
                  "Invalid elapsed time")
            continue
        check(isinstance(value, str), "Non-string outcome")
        code, parts = step_parts(value)
        check(code in CODES, "Unknown outcome")
        if "/" in value:
            check(parts and len(parts) == len(set(parts)) and set(parts) <= EVENTS, "Unknown event")
    return row


def classification(row):
    steps = {k: v for k, v in row.items() if k in STEP_SET}
    has_review = False
    has_restricted = False
    has_partial = False
    for name, value in steps.items():
        code, parts = step_parts(value)
        if code == "MANUAL":
            # Declarative auto-confirmation failing to reach READY is a regression, not normal restriction.
            if "CONFIRM" in parts:
                has_review = True
            else:
                has_restricted = True
        elif code == "DENIED":
            if name in ("feed", "ranking"):
                has_restricted = True
            else:
                has_review = True
        elif code in ("LOGIN", "FIREWALL", "BLOCKED"):
            has_restricted = True
        elif code in ("WEB_ONLY", "NO_MATCH", "NO_TARGET", "DEMO_ONLY"):
            has_partial = True
        elif code != "OK":
            has_review = True
    if has_review:
        return "待复查"
    if has_restricted:
        return "受限"
    if has_partial or len(steps) <= 1:
        return "部分验证"
    return "通过"


def publish(index, rows, started, revision="unknown", apk_hash="unknown"):
    check(len(index) == len(rows), "Incomplete run")
    check(re.fullmatch(r"[0-9a-zA-Z._-]{1,32}", revision), "Invalid revision")
    check(re.fullmatch(r"[0-9a-f]{8,64}|unknown", apk_hash), "Invalid apk hash")
    counts = Counter(classification(row) for row in rows.values())
    end = datetime.now(timezone.utc).isoformat(timespec="seconds")
    lines = [
        "# Android 全站点测试",
        "",
        f"测试时间为 {started} 至 {end}（UTC）。",
        f"Android 15 · x86_64 · 全新模拟器 · 共 {len(index)} 个插件 · 提交 {revision} · APK {apk_hash}。",
        "，".join(f"{k} {counts[k]}" for k in ("通过", "部分验证", "受限", "待复查")) + "。",
        "",
        "各项仅代表本次抽样。未列出的步骤未执行。媒体已验证真实线路起播或网页播放入口。"
        "事件含义、测试范围及复现方法见 [测试说明](README.md)。",
        "",
        "| 官方插件 | 版本 | 结果 | 耗时 | 已执行步骤与浏览器事件 |",
        "|---|---|---|---|---|",
    ]
    for n, source in enumerate(index):
        row = validate(rows[n])
        elapsed = f"{row.get('elapsed', 0)}s"
        cells = " · ".join(f"{k} {row[k]}" for k in STEPS if k in row)
        lines.append(f"| {source['key']} | {source['version']} | {classification(row)} | {elapsed} | {cells} |")
    temp_path = None
    try:
        with tempfile.NamedTemporaryFile("w", encoding="utf-8", newline="\n", dir=REPORT.parent,
                                         prefix=".site-report-", suffix=".tmp", delete=False) as out:
            temp_path = Path(out.name)
            out.write("\n".join(lines) + "\n")
        os.replace(temp_path, REPORT)
        temp_path = None
    finally:
        if temp_path and temp_path.exists():
            temp_path.unlink(missing_ok=True)
    print("tests/site-report.md", dict(counts), flush=True)
    return int(counts["待复查"] > 0)


def review_keys_from_report():
    check(REPORT.is_file(), "No existing tests/site-report.md for --only-review")
    keys = []
    for line in REPORT.read_text(encoding="utf-8").splitlines():
        if not line.startswith("| ") or line.startswith("| 官方插件 |") or line.startswith("|---"):
            continue
        cols = [c.strip() for c in line.strip("|").split("|")]
        if len(cols) >= 3 and cols[2] == "待复查":
            keys.append(cols[0])
    return keys


def execute(work, env, index, target_keys=None, concurrency=3, revision="unknown", apk_hash="unknown"):
    selected_indices = {n for n, src in enumerate(index) if not target_keys or src["key"] in target_keys}
    check(selected_indices, "No matching plugin keys")
    name = "ParkSuite" + os.urandom(6).hex()
    env["ANDROID_AVD_HOME"] = str(work)
    manager = SDK / "cmdline-tools/latest/bin" / ("avdmanager.bat" if WIN else "avdmanager")
    run(manager, "create", "avd", "-n", name, "-k", IMAGE, "-d", "pixel_6",
        env=env, stdin=b"no\n", label="avdmanager create")
    port = port_number()
    serial = f"emulator-{port}"
    emu_log = work / "emulator.log"
    emu_out = emu_log.open("wb")
    emulator = sp.Popen([SDK / "emulator" / ("emulator" + SUFFIX), "-avd", name, "-port", str(port),
                         "-no-window", "-no-audio", "-no-snapshot", "-no-boot-anim", "-gpu", "swiftshader",
                         "-memory", "3072"], env=env, stdout=emu_out, stderr=sp.STDOUT, creationflags=HIDDEN)

    def adb(*args, **kwargs):
        return run(ADB, "-s", serial, *args, **kwargs)

    owned = False
    proc = watchdog = None
    try:
        for _ in range(120):
            if emulator.poll() is not None:
                emu_out.flush()
                detail = tail_lines(emu_log.read_bytes())
                if detail:
                    print(f"--- emulator log tail ---\n{detail}", file=sys.stderr, flush=True)
                raise RuntimeError("Emulator stopped")
            if adb("shell", "getprop", "sys.boot_completed", required=False) == "1":
                break
            time.sleep(2)
        else:
            raise RuntimeError("Boot timed out")
        owned = adb("emu", "avd", "name", label="adb emu avd name").splitlines()[0] == name
        check(owned, "Unexpected emulator")
        check("Success" in adb("install", "--no-incremental", APK, label="adb install"), "Installation failed")
        check(SUITE in adb("shell", "pm", "list", "instrumentation", label="pm list instrumentation"),
              "Missing instrumentation")
        print(f"Running isolated Android suite ({len(selected_indices)}/{len(index)} plugins, concurrency={concurrency})",
              flush=True)
        started = datetime.now(timezone.utc).isoformat(timespec="seconds")
        rows = {}
        cmd = [ADB, "-s", serial, "shell", "am", "instrument", "-w", "-r",
               "-e", "adult", "yes", "-e", "concurrency", str(concurrency)]
        if target_keys:
            cmd += ["-e", "keys", ",".join(sorted(target_keys))]
        cmd.append(SUITE)
        proc = sp.Popen(cmd, stdout=sp.PIPE, stderr=sp.PIPE, creationflags=HIDDEN)
        watchdog = threading.Timer(3600, proc.kill)
        watchdog.start()
        complete = False
        abort_reason = None
        for raw in proc.stdout:
            stripped = raw.strip()
            if stripped == b"INSTRUMENTATION_RESULT: suite=COMPLETE":
                complete = True
            elif stripped.startswith(b"INSTRUMENTATION_RESULT: reason="):
                abort_reason = stripped.split(b"=", 1)[1].decode("utf-8", errors="replace")
            if not raw.startswith(b"INSTRUMENTATION_STATUS: park="):
                continue
            number, data = raw.split(b"=", 1)[1].split(b" ", 1)
            n = int(number)
            check(n in selected_indices and n not in rows, "Invalid source index")
            rows[n] = validate(json.loads(data))
            verdict = classification(rows[n])
            summary = [f"{k}={rows[n][k]}" for k in STEPS if k in rows[n]]
            print(f"{len(rows)}/{len(selected_indices)} [{verdict}] {index[n]['key']} ({rows[n].get('elapsed', 0)}s)",
                  *summary, flush=True)
        rc = proc.wait()
        err_bytes = proc.stderr.read() if proc.stderr else b""
        if rc != 0 or not complete:
            if err_bytes:
                print(f"--- am instrument stderr ---\n{tail_lines(err_bytes)}", file=sys.stderr, flush=True)
            reason = f" ({abort_reason})" if abort_reason else ""
            raise RuntimeError(f"Instrumentation aborted{reason}")
        if target_keys:
            counts = Counter(classification(row) for row in rows.values())
            print("Filtered run (report not overwritten):", dict(counts), flush=True)
            return int(counts["待复查"] > 0)
        return publish(index, rows, started, revision=revision, apk_hash=apk_hash)
    finally:
        if watchdog:
            watchdog.cancel()
        if proc and proc.poll() is None:
            proc.kill()
            proc.wait()
        if owned and emulator.poll() is None:
            adb("emu", "kill", required=False)
        try:
            emulator.wait(timeout=30)
        except sp.TimeoutExpired:
            emulator.kill()
            emulator.wait()
        emu_out.close()


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--keys", help="Comma-separated plugin keys to test (does not overwrite site-report.md)")
    parser.add_argument("--only-review", action="store_true",
                        help="Re-run only plugins currently marked 待复查 in tests/site-report.md")
    parser.add_argument("--skip-build", action="store_true",
                        help="Reuse existing debug .sitetests APK after verifying manifest/script parity")
    parser.add_argument("--concurrency", type=int, default=3,
                        help="Concurrent site workers (1-4, default 3)")
    return parser.parse_args(argv)


def main(argv=None):
    args = parse_args(argv)
    check(1 <= args.concurrency <= 4, "--concurrency must be between 1 and 4")
    env = os.environ.copy()
    check(SDK.is_absolute() and ADB.is_file(), "Set ANDROID_HOME")
    env["ANDROID_HOME"] = str(SDK)
    local_clang = ROOT / "test/toolchain-libclang/clang/native"
    if WIN and (local_clang / "libclang.dll").is_file():
        env.setdefault("LIBCLANG_PATH", str(local_clang))
    print("Verifying existing APK" if args.skip_build else "Building site test APK", flush=True)
    index = build(env, skip_build=args.skip_build)
    target_keys = None
    if args.only_review:
        target_keys = set(review_keys_from_report())
        if not target_keys:
            print("No 待复查 entries in tests/site-report.md", flush=True)
            return 0
    if args.keys:
        explicit = {k.strip() for k in args.keys.split(",") if k.strip()}
        target_keys = explicit if target_keys is None else (target_keys | explicit)
    if target_keys:
        known = {row["key"] for row in index}
        unknown = sorted(target_keys - known)
        check(not unknown, f"Unknown plugin keys: {', '.join(unknown)}")
    revision = git_revision()
    apk_hash = apk_sha256_prefix()
    (ROOT / "test").mkdir(exist_ok=True)
    folder = Path(tempfile.mkdtemp(prefix="park-avd-", dir=ROOT / "test"))
    try:
        return execute(folder, env, index, target_keys=target_keys,
                       concurrency=args.concurrency, revision=revision, apk_hash=apk_hash)
    finally:
        for attempt in range(6):
            try:
                shutil.rmtree(folder)
                break
            except PermissionError:
                if attempt == 5:
                    shutil.rmtree(folder, ignore_errors=True)
                else:
                    time.sleep(1)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except RuntimeError as error:
        print("Suite stopped:", error, file=sys.stderr)
        sys.exit(2)
    except Exception as error:
        print("Suite stopped:", type(error).__name__, file=sys.stderr)
        sys.exit(2)
