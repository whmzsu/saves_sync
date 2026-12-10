"""Gradle 包装器：绕过「中文路径 + JVM test worker」的 ClassNotFoundException。

现象：工程在**含中文的路径**下时，:composeApp:testDebugUnitTest 报 ClassNotFoundException
      （类确实已编译到 build/tmp/kotlin-classes/debugUnitTest，classpath 也含该目录），
      而 :composeApp:assembleDebug 正常。
原因：JDK 20（JEP 400）默认 UTF-8，Windows 上 sun.jnu.encoding 仍是 GBK，
      test worker 解析 classpath 参数时把中文路径解错。
办法：把工程 subst 到 ASCII 盘符（默认 S:）再构建；产物仍落在真实目录。

注意：**工程路径改成纯 ASCII 之后这段绕行用不到了**——下面第 34 行会直接调 gradlew，
      不会再创建任何盘符映射。保留这段只为兼容仍放在中文目录下的副本。

为什么用 Python 而不是 .sh：Git Bash 把含中文的变量传给 Windows 程序时会转码，
      在脚本里拿到的路径已经损坏（subst 会映射到一个不存在的乱码目录）。
      Python 的 subprocess 走 Unicode API，路径不会坏。

用法（在工程根目录）：
    python g.py :composeApp:assembleDebug
    python g.py :composeApp:testDebugUnitTest
"""
import os
import subprocess
import sys

DRIVE = os.environ.get("SAVESYNC_DRIVE", "S:")


def main() -> int:
    root = os.getcwd()
    if not os.path.isfile(os.path.join(root, "gradlew")):
        print("请在 savesync 工程根目录运行：python g.py <gradle 任务>", file=sys.stderr)
        return 2

    args = sys.argv[1:]

    # Linux / 纯 ASCII 路径：直接调 gradlew，不需要绕
    try:
        root.encode("ascii")
        if os.name == "nt":
            # Windows 的 CreateProcess 无法执行无扩展名的 gradlew（那是 bash 脚本），
            # 会报 [WinError 193] %1 不是有效的 Win32 应用程序；必须走 .bat。
            return subprocess.call(["cmd", "/c", "gradlew.bat"] + args, cwd=root)
        return subprocess.call([os.path.join(root, "gradlew")] + args, cwd=root)
    except UnicodeEncodeError:
        pass

    # 中文路径：映射盘符后构建
    # errors="replace" 是必要的：中文 Windows 上 subst 的报错是 GBK，
    # 而这里的 Python 可能按 UTF-8 解码，不加会抛 UnicodeDecodeError 把真正的错误盖掉
    r = subprocess.run(
        ["subst", DRIVE, root],
        capture_output=True, text=True, errors="replace",
    )
    drive_root = DRIVE + "\\"
    if not os.path.isdir(drive_root):
        print(f"subst {DRIVE} -> {root} 失败：{r.stdout}{r.stderr}", file=sys.stderr)
        print("可用 SAVESYNC_DRIVE=T: python g.py ... 换盘符", file=sys.stderr)
        return 3

    return subprocess.call(["cmd", "/c", "gradlew.bat"] + args, cwd=drive_root)


if __name__ == "__main__":
    sys.exit(main())
