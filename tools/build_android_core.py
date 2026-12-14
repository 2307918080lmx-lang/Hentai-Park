"""从同一个 Android 动态库生成 Kotlin 契约，产物全部留在构建目录。"""
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
TARGETS = {
    "arm64-v8a": ("aarch64-linux-android", "aarch64-linux-android"),
    "armeabi-v7a": ("armv7-linux-androideabi", "armv7a-linux-androideabi"),
    "x86_64": ("x86_64-linux-android", "x86_64-linux-android"),
}


def main(ndk, output, abis):
    host = {"Windows": "windows", "Linux": "linux", "Darwin": "darwin"}[platform.system()]
    toolchain = Path(ndk) / "toolchains/llvm/prebuilt" / (host + "-x86_64") / "bin"
    build = ROOT / "build/rust"
    base_env = dict(os.environ, CARGO_TARGET_DIR=str(build))
    output = Path(output)
    abis = abis.split(",")
    for abi in abis:
        target, prefix = TARGETS[abi]
        key = target.replace("-", "_")
        clang = toolchain / (prefix + "24-clang" + (".cmd" if host == "windows" else ""))
        env = base_env | {
            "CC_" + key: str(clang),
            "AR_" + key: str(toolchain / ("llvm-ar.exe" if host == "windows" else "llvm-ar")),
            "CARGO_TARGET_" + key.upper() + "_LINKER": str(clang),
            "CARGO_TARGET_" + key.upper() + "_RUSTFLAGS": "-C link-arg=-Wl,-z,max-page-size=16384",
        }
        # QuickJS 的 C 布局由目标 ABI 的头文件生成；宿主 LLVM 仅提供解析器。
        clang_exe = toolchain / ("clang.exe" if host == "windows" else "clang")
        resources = subprocess.check_output([clang_exe, "-print-resource-dir"], text=True).strip()
        env["CLANG_PATH"] = str(clang_exe)
        env["BINDGEN_EXTRA_CLANG_ARGS_" + key] = (
            f'--target={prefix}24 --sysroot="{(toolchain.parent / "sysroot").as_posix()}" '
            f'-resource-dir="{Path(resources).as_posix()}"'
        )
        subprocess.run(["cargo", "build", "--locked", "--release", "-p", "park-ffi", "--target", target], cwd=ROOT, env=env, check=True)
        dest = output / "jniLibs" / abi
        dest.mkdir(parents=True, exist_ok=True)
        lib = dest / "libpark_ffi.so"
        shutil.copyfile(build / target / "release" / lib.name, lib)
    subprocess.run(["cargo", "run", "--locked", "-p", "park-bindgen", "--", "generate", str(lib),
                    "--config", ROOT / "native/park-ffi/uniffi.toml",
                    "--language", "kotlin", "--out-dir", str(output / "kotlin"), "--no-format"],
                   cwd=ROOT, env=base_env, check=True)


if __name__ == "__main__":
    main(*sys.argv[1:])
