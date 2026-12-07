"""
TabooLib 6.5/7.0 共享底座四层自动化验收运行器（L1 -> L2 -> L3 -> L4）：

默认执行完整验收链路：
  1. L1~L3：执行 Gradle 全量单元/不变量/真实重定位/并发与 30 轮 GC 压测（含 :verification:test）
  2. L4：在隔离临时目录启动真实 Paper / Spigot 服务端（复用 .e2e/cache/），
     内置 100% 离线回环 HTTP Maven 仓库（直接提供本次构建产物与 Gradle 缓存依赖），
     部署 3 个真实 6.5 共享插件（ProbeAlpha + ProbeBeta + ProbeGamma）：
       - 冷启验证：自动展开 standard bundle + minimal 共存、同 CorePool 身份、
         Configuration/XMaterial/NMS、异步上下文隔离、同名类隔离、无 depend 双向 IllegalAccess 零警告、
         /taboo dev list、实时 /taboo dev reload ProbeAlpha（含宿主交接）、优雅停服与 0 报错；
       - 温启验证：彻底关闭本地 HTTP 仓库后二次启动同目录，断言 100% 离线命中缓存且全探针通过。
  3. 输出结构化报告至 .e2e/reports/foundation-verify.json，全部通过才返回退出码 0。
"""

import argparse
import functools
import hashlib
import http.server
import json
import os
import re
import shutil
import socket
import socketserver
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent.parent
CACHE_DIR = ROOT_DIR / ".e2e" / "cache"
REPORT_PATH = ROOT_DIR / ".e2e" / "reports" / "foundation-verify.json"
INDEX_FILE = ROOT_DIR / "verification" / "build" / "generated" / "verification-index.properties"
PACKAGER_SRC = Path(__file__).resolve().parent / "FoundationPackager.java"

DEFAULT_TARGETS = ["paper-1.21.1", "spigot-1.20.4", "spigot-1.16.5"]


def log(tag: str, msg: str):
    print(f"[{tag}] {msg}", flush=True)


def parse_properties(path: Path) -> dict:
    """解析 Java Properties（支持反斜杠续行与基本转义）。"""
    result = {}
    lines = path.read_text(encoding="utf-8").splitlines()
    buf = ""
    for raw in lines:
        stripped = raw.lstrip()
        if not buf and (not stripped or stripped.startswith("#") or stripped.startswith("!")):
            continue
        if raw.endswith("\\") and not raw.endswith("\\\\"):
            buf += raw[:-1]
            continue
        full = buf + raw
        buf = ""
        m = re.match(r"^([^=:]+?)\s*[=:]\s*(.*)$", full)
        if not m:
            continue
        k = m.group(1).strip().replace("\\:", ":").replace("\\=", "=")
        v = (
            m.group(2)
            .replace("\\\\", "\x00")
            .replace("\\n", "\n")
            .replace("\\r", "\r")
            .replace("\\:", ":")
            .replace("\\=", "=")
            .replace("\x00", "\\")
        )
        result[k] = v
    return result


def find_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def find_java_for_version(mc_version: str) -> str:
    """按 Minecraft 版本匹配本地已安装 JDK（优先 Zulu JDK：<=1.16 用 JDK 8，1.17~1.20.4 用 JDK 17，1.20.5~1.21 用 JDK 21，26+ 用 JDK 25）。"""
    major_parts = [int(p) for p in re.findall(r"\d+", mc_version)[:2]]
    if len(major_parts) >= 1 and major_parts[0] >= 26:
        preferred = [25]
    elif len(major_parts) >= 2 and major_parts[0] == 1 and major_parts[1] <= 16:
        preferred = [8, 17]
    elif len(major_parts) >= 2 and major_parts[0] == 1 and major_parts[1] <= 20:
        if mc_version.startswith("1.20.5") or mc_version.startswith("1.20.6"):
            preferred = [21]
        else:
            preferred = [17, 21]
    else:
        preferred = [21, 25]

    for ver in preferred:
        for c in (
            Path(f"C:/Program Files/Zulu/zulu-{ver}/bin/java.exe"),
            Path(f"C:/Program Files/Zulu/zulu-{ver}/bin/java"),
        ):
            if c.is_file():
                return str(c)
    return shutil.which("java") or "java"


def find_packager_java() -> str:
    """选择带 javac --release 8 能力的 JDK（17/21/25）运行 FoundationPackager。"""
    for ver in (21, 17, 25):
        for c in (
            Path(f"C:/Program Files/Zulu/zulu-{ver}/bin/java.exe"),
            Path(f"C:/Program Files/Zulu/zulu-{ver}/bin/java"),
        ):
            if c.is_file():
                return str(c)
    return shutil.which("java") or "java"


def api_version_for_mc(mc_version: str) -> str:
    parts = re.findall(r"\d+", mc_version)
    if not parts:
        return "1.13"
    if int(parts[0]) >= 26:
        return "1.21"
    if len(parts) >= 2:
        minor = int(parts[1])
        if minor >= 21:
            return "1.21"
        if minor >= 20:
            return "1.20"
        if minor >= 16:
            return "1.16"
    return "1.13"


class OfflineMavenHandler(http.server.BaseHTTPRequestHandler):
    repo_map: dict = {}
    request_counter: list = [0]

    def do_GET(self):
        rel = self.path.lstrip("/")
        payload = self.repo_map.get(rel)
        if payload is None:
            self.send_response(404)
            self.end_headers()
            return
        self.request_counter[0] += 1
        self.send_response(200)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_HEAD(self):
        rel = self.path.lstrip("/")
        payload = self.repo_map.get(rel)
        if payload is None:
            self.send_response(404)
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()

    def log_message(self, format, *args):
        pass


class ThreadedHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True


def build_offline_maven_map(index: dict) -> dict:
    repo = {}
    tb_ver = index["taboolib.version"]

    def register(group: str, artifact: str, version: str, file_path: Path):
        data = file_path.read_bytes()
        rel = f"{group.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}.jar"
        repo[rel] = data
        repo[rel + ".sha1"] = hashlib.sha1(data).hexdigest().encode("utf-8")

    for k, v in index.items():
        if k.startswith("module."):
            mod = k[len("module."):]
            register("io.izzel.taboolib", mod, tb_ver, Path(v))

    for line in index.get("fixtures.deps", "").splitlines():
        if "=" not in line:
            continue
        coord, fpath = line.split("=", 1)
        g, a, ver = coord.strip().split(":")
        register(g, a, ver, Path(fpath.strip()))

    return repo


def compile_and_package_probes(index: dict, plugins_dir: Path, repo_url: str, api_version: str, java_cmd: str):
    tb_ver = index["taboolib.version"]
    javac = str(Path(java_cmd).with_name("javac.exe" if sys.platform == "win32" else "javac"))
    if not Path(javac).is_file():
        javac = shutil.which("javac") or "javac"

    cp_entries = [
        index["module.boot"],
        index["module.common-core"],
        index["module.common-platform-api"],
        index["module.common-util"],
        index["module.basic-configuration"],
        index["module.bukkit-nms"],
        index["module.bukkit-nms-tag"],
        index["module.platform-bukkit"],
        index["module.platform-bukkit-xseries"],
    ]
    for line in index.get("fixtures.deps", "").splitlines():
        if "=" in line:
            cp_entries.append(line.split("=", 1)[1].strip())
    for api_jar in index.get("fixtures.serverApi", "").split(os.pathsep):
        if api_jar.strip():
            cp_entries.append(api_jar.strip())
    classpath = os.pathsep.join(cp_entries)

    packager_out = plugins_dir / ".packager-classes"
    packager_out.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [javac, "-encoding", "UTF-8", "-cp", classpath, "-d", str(packager_out), str(PACKAGER_SRC)],
        check=True,
    )
    subprocess.run(
        [
            java_cmd,
            "-cp",
            os.pathsep.join([str(packager_out), classpath]),
            "FoundationPackager",
            str(plugins_dir),
            repo_url,
            tb_ver,
            str(ROOT_DIR),
            classpath,
            api_version,
        ],
        check=True,
    )
    shutil.rmtree(packager_out, ignore_errors=True)


def run_server_boot(
    server_dir: Path,
    server_jar: Path,
    java_cmd: str,
    commands_after_done: list,
    timeout_sec: int = 180,
) -> tuple:
    """启动真实服务端，等待 Done 后下发控制台命令并优雅停服，返回 (elapsed_sec, lines)。"""
    cmd = [
        java_cmd,
        "-Xms512M",
        "-Xmx1536M",
        "-Dfile.encoding=UTF-8",
        "-DPaper.IgnoreJavaVersion=true",
        "-jar",
        str(server_jar),
        "--nogui",
    ]
    start = time.monotonic()
    proc = subprocess.Popen(
        cmd,
        cwd=server_dir,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
    )
    lines = []
    done_event = threading.Event()
    done_pattern = re.compile(r"Done \([\d.]+s\)! For help")

    def reader():
        assert proc.stdout is not None
        for line in proc.stdout:
            clean = line.rstrip("\r\n")
            lines.append(clean)
            if done_pattern.search(clean):
                done_event.set()

    t = threading.Thread(target=reader, daemon=True)
    t.start()

    try:
        if not done_event.wait(timeout=timeout_sec):
            raise RuntimeError(f"Server did not reach Done within {timeout_sec}s; last 25 lines:\n" + "\n".join(lines[-25:]))
        # 等 2 秒让 ACTIVE 与 async 任务完成输出
        time.sleep(2.5)
        for console_cmd, wait_sec in commands_after_done:
            assert proc.stdin is not None
            proc.stdin.write(console_cmd + "\n")
            proc.stdin.flush()
            time.sleep(wait_sec)
        assert proc.stdin is not None
        proc.stdin.write("stop\n")
        proc.stdin.flush()
        proc.wait(timeout=60)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)
        t.join(timeout=5)
    return round(time.monotonic() - start, 2), lines


def assert_boot_log(target: str, phase: str, lines: list, expect_reload: bool) -> dict:
    text = "\n".join(lines)
    failures = []

    # 1. 三个插件全部走通 LOAD -> ENABLE -> ACTIVE -> DISABLE
    for p in ("ProbeAlpha", "ProbeBeta", "ProbeGamma"):
        for stage in ("LOAD", "ENABLE", "ACTIVE", "DISABLE"):
            marker = f"[FOUNDATION_PROBE] {stage} plugin={p}"
            if marker not in text:
                failures.append(f"Missing lifecycle probe: {marker}")

    # 2. 解析 ENABLE 探针，断言共享 CorePool 身份一致 + 标准包能力 + 同名类隔离 + 双向 IllegalAccess
    enable_matches = {}
    for line in lines:
        m = re.search(r"\[FOUNDATION_PROBE\] ENABLE plugin=(\w+)(.*)", line)
        if m:
            kv = dict(re.findall(r"(\w+)=([^\s]+)", m.group(2)))
            enable_matches[m.group(1)] = kv

    if len(enable_matches) == 3:
        core_cls_ids = {k: v.get("coreCls") for k, v in enable_matches.items()}
        core_cl_ids = {k: v.get("coreCl") for k, v in enable_matches.items()}
        if len(set(core_cls_ids.values())) != 1 or len(set(core_cl_ids.values())) != 1:
            failures.append(f"Plugins did NOT share identical CorePool: cl={core_cl_ids}, cls={core_cls_ids}")

        alpha = enable_matches["ProbeAlpha"]
        beta = enable_matches["ProbeBeta"]
        if alpha.get("box") != "alpha-box" or beta.get("box") != "beta-box":
            failures.append(f"Same-name class isolation broken: alpha={alpha.get('box')}, beta={beta.get('box')}")
        if alpha.get("cfg") != "42":
            failures.append(f"Standard bundle basic-configuration failed: cfg={alpha.get('cfg')}")
        if alpha.get("mat") != "DIAMOND_SWORD":
            failures.append(f"Standard bundle XMaterial failed: mat={alpha.get('mat')}")
        if not alpha.get("mcVer") or int(alpha.get("mcVer", "0")) <= 0:
            failures.append(f"Standard bundle bukkit-nms MinecraftVersion failed: mcVer={alpha.get('mcVer')}")
        if alpha.get("peer") != "ProbeBeta" or beta.get("peer") != "ProbeAlpha":
            failures.append(f"Bidirectional cross-plugin access failed: alpha->beta={alpha.get('peer')}, beta->alpha={beta.get('peer')}")
    else:
        failures.append(f"Expected 3 ENABLE probes, got {list(enable_matches.keys())}")

    # 3. 异步调度 ScopedContext 隔离
    for p in ("ProbeAlpha", "ProbeBeta"):
        if f"[FOUNDATION_PROBE] ASYNC plugin={p} ctx={p}" not in text:
            failures.append(f"Async submit context propagation failed for {p}")

    # 4. IllegalAccess 零 Spigot 跨插件警告
    illegal_warns = [ln for ln in lines if "which is not a depend" in ln]
    if illegal_warns:
        failures.append(f"IllegalAccess suppression failed ({len(illegal_warns)} warnings): {illegal_warns[0]}")

    # 5. 原生轻插件自动激活 + 依赖级联热重载 + 宿主交接校验（无任何插件主动激活代码）
    econ_enables = re.findall(r"\[LIGHT_PROBE\] ENABLE id=economy carrier=(\w+) currency=GOLD", text)
    shop_enables = re.findall(r"\[LIGHT_PROBE\] ENABLE id=shop carrier=(\w+) currency=GOLD price=100", text)
    quest_enables = re.findall(r"\[LIGHT_PROBE\] ENABLE id=quest carrier=(\w+) isolated=true", text)
    if not econ_enables or not shop_enables or not quest_enables:
        failures.append(f"Native auto-activated light-plugins missing ENABLE probes: econ={econ_enables}, shop={shop_enables}, quest={quest_enables}")
    for marker in (
        "[LIGHT_PROBE] ACTIVE id=shop",
        "[LIGHT_PROBE] DISABLE id=economy",
        "[LIGHT_PROBE] DISABLE id=shop",
        "[LIGHT_PROBE] DISABLE id=quest",
    ):
        if marker not in text:
            failures.append(f"Missing native light-plugin probe: {marker}")

    # 5b. 轻插件真实 Paper 1.21.1 NMS 实战能力校验（旧版 Spigot/OBC nmsProxy + @NMSProxy .bin + bukkit-nms-tag + ProtocolHandler 根宿主锚定）
    nms_matches = re.findall(
        r"\[LIGHT_NMS_PROBE\] OK id=nmsprobe carrier=(\w+) proxy=(?:CraftItemStack->DIAMOND_SWORD:7\|nbt=proxy-ok\|ver=1\.21\.1) "
        r"bin=(?:CraftItemStack->GOLD_INGOT:3\|nbt=bin-ok) tag=light_tag_121 injected=true protoHost=(\w+)",
        text,
    )
    if not nms_matches:
        sample = [ln for ln in lines if "LIGHT_NMS_PROBE" in ln]
        failures.append(f"LightPlugin real NMS functional probe failed! samples={sample[:5]}")
    else:
        for carrier, proto_host in nms_matches:
            if proto_host == "nmsprobe":
                failures.append(f"ProtocolHandler was anchored on LightPlugin 'nmsprobe' instead of root host! carrier={carrier}")
            if not proto_host.startswith("Probe"):
                failures.append(f"Unexpected ProtocolHandler root host: {proto_host}")

    if expect_reload:
        alpha_enable_count = text.count("[FOUNDATION_PROBE] ENABLE plugin=ProbeAlpha")
        alpha_disable_count = text.count("[FOUNDATION_PROBE] DISABLE plugin=ProbeAlpha")
        if alpha_enable_count < 2 or alpha_disable_count < 2:
            failures.append(f"Hot reload of ProbeAlpha did not complete cycle (enable={alpha_enable_count}, disable={alpha_disable_count})")
        # /taboo light reload economy 触发 economy->shop 级联重载（quest 不动）；随后 /taboo dev reload ProbeAlpha 若 ProbeAlpha 是首宿主则交接至下一插件
        if len(econ_enables) < 2 or len(shop_enables) < 2:
            failures.append(f"Native light-plugin cascade reload did not complete (econ={econ_enables}, shop={shop_enables})")
        if econ_enables[0] == "ProbeAlpha" and len(set(econ_enables)) < 2:
            failures.append(f"Native light-plugins did not hand off from ProbeAlpha to surviving host on reload: carriers={econ_enables}")
        # nmsprobe 经历：首次启动 + /taboo light reload nmsprobe + /taboo light unload/load nmsprobe（至少 3 次完整真实 NMS 执行成功）
        if len(nms_matches) < 3:
            failures.append(f"LightPlugin real NMS probe expected >=3 successful executions across reload & unload/load, got {len(nms_matches)}")

    # 6. 零未捕获异常 / 插件启动失败错误
    fatal_patterns = [
        r"Error occurred while enabling Probe",
        r"Could not load 'plugins[/\\]Probe",
        r"MissingPluginContextException",
        r"REFUSE_SPLIT_RUNTIME",
        r"VerifyError",
        r"NoClassDefFoundError",
        r"ClassNotFoundException",
        r"ExceptionInInitializerError",
    ]
    for pat in fatal_patterns:
        hits = [ln for ln in lines if re.search(pat, ln)]
        if hits:
            failures.append(f"Fatal log matched /{pat}/: {hits[0]}")

    return {
        "target": target,
        "phase": phase,
        "passed": len(failures) == 0,
        "failures": failures,
        "probes": enable_matches,
    }


def setup_isolated_server_dir(work_dir: Path, port: int):
    work_dir.mkdir(parents=True, exist_ok=True)
    (work_dir / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    (work_dir / "server.properties").write_text(
        "\n".join([
            f"server-port={port}",
            "server-ip=127.0.0.1",
            "online-mode=false",
            "level-type=flat",
            "allow-nether=false",
            "spawn-monsters=false",
            "spawn-animals=false",
            "spawn-npcs=false",
            "generate-structures=false",
            "view-distance=4",
            "max-players=4",
            "enable-rcon=false",
            "enable-query=false",
            "snooper-enabled=false",
        ]) + "\n",
        encoding="utf-8",
    )
    (work_dir / "bukkit.yml").write_text("settings:\n  allow-end: false\n", encoding="utf-8")


def run_target_e2e(target: str, index: dict, repo_map: dict, keep_workdir: bool) -> dict:
    server_jar = CACHE_DIR / f"{target}.jar"
    if not server_jar.is_file():
        return {"target": target, "passed": False, "error": f"Cached server jar not found: {server_jar}"}

    mc_version = target.split("-", 1)[1]
    java_cmd = find_java_for_version(mc_version)
    api_ver = api_version_for_mc(mc_version)
    port = find_free_port()

    work_dir = Path(tempfile.mkdtemp(prefix=f"tb-l4-{target}-"))
    log("L4", f"=== Target {target} | JDK={Path(java_cmd).parent.parent.name} | port={port} | dir={work_dir} ===")

    # 启动独立离线回环 HTTP Maven 仓库
    req_counter = [0]
    handler_cls = type(
        f"MavenHandler_{target.replace('-', '_').replace('.', '_')}",
        (OfflineMavenHandler,),
        {"repo_map": repo_map, "request_counter": req_counter},
    )
    httpd = ThreadedHTTPServer(("127.0.0.1", 0), handler_cls)
    http_port = httpd.server_address[1]
    http_thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    http_thread.start()
    repo_url = f"http://127.0.0.1:{http_port}"

    result = {"target": target, "java": java_cmd, "passed": False, "cold": None, "warm": None}
    try:
        setup_isolated_server_dir(work_dir, port)
        plugins_dir = work_dir / "plugins"
        compile_and_package_probes(index, plugins_dir, repo_url, api_ver, find_packager_java())

        # Boot 1: 冷启动 + /taboo dev list + /taboo dev reload ProbeAlpha + 优雅停服
        log("L4", f"[{target}] Cold boot (HTTP repo online at {repo_url})...")
        cold_cmds = [
            ("taboo dev list", 1.5),
            ("taboo light list", 1.0),
            ("taboo light reload economy", 2.0),
            ("taboo light reload nmsprobe", 2.0),
            ("taboo light unload nmsprobe", 1.5),
            ("taboo light load nmsprobe.jar", 2.0),
            ("taboo dev reload ProbeAlpha", 3.5),
        ]
        cold_sec, cold_lines = run_server_boot(work_dir, server_jar, java_cmd, cold_cmds)
        cold_http_reqs = req_counter[0]
        cold_check = assert_boot_log(target, "cold", cold_lines, expect_reload=True)
        cold_check["elapsed_sec"] = cold_sec
        cold_check["http_requests"] = cold_http_reqs

        # 验证磁盘缓存落盘目录
        deps_dir = work_dir / "cache" / "taboolib" / "deps"
        core_dir = work_dir / "cache" / "taboolib" / "core" / "6.5"
        cold_check["cached_deps_jars"] = len(list(deps_dir.glob("*.jar"))) if deps_dir.is_dir() else 0
        cold_check["cached_core_jars"] = len(list(core_dir.glob("*.jar"))) if core_dir.is_dir() else 0
        if cold_check["cached_deps_jars"] != 7 or cold_check["cached_core_jars"] < 12:
            cold_check["passed"] = False
            cold_check["failures"].append(
                f"Unexpected cache jar counts: deps={cold_check['cached_deps_jars']}, core={cold_check['cached_core_jars']}"
            )
        result["cold"] = cold_check
        log("L4", f"[{target}] Cold boot done in {cold_sec}s (http={cold_http_reqs}, deps={cold_check['cached_deps_jars']}, core={cold_check['cached_core_jars']}, pass={cold_check['passed']})")

        # 关闭 HTTP 仓库，准备 100% 离线温启动验证
        httpd.shutdown()
        httpd.server_close()
        httpd = None

        # Boot 2: 离线温启动（HTTP 仓库已关，验证 0 下载 / 0 重定位全命中缓存）
        log("L4", f"[{target}] Warm boot (HTTP repo STOPPED -> 100% offline cache hit)...")
        warm_sec, warm_lines = run_server_boot(work_dir, server_jar, java_cmd, [("taboo dev list", 1.0)])
        warm_check = assert_boot_log(target, "warm", warm_lines, expect_reload=False)
        warm_check["elapsed_sec"] = warm_sec
        result["warm"] = warm_check
        log("L4", f"[{target}] Warm boot done in {warm_sec}s (pass={warm_check['passed']})")

        result["passed"] = cold_check["passed"] and warm_check["passed"]
        if not result["passed"]:
            # 保留失败日志片段方便排障
            (work_dir / "cold.log").write_text("\n".join(cold_lines), encoding="utf-8")
            (work_dir / "warm.log").write_text("\n".join(warm_lines), encoding="utf-8")
            result["debug_dir"] = str(work_dir)
            keep_workdir = True
    except Exception as ex:
        result["error"] = str(ex)
        result["debug_dir"] = str(work_dir)
        keep_workdir = True
    finally:
        if httpd is not None:
            httpd.shutdown()
            httpd.server_close()
        if not keep_workdir:
            shutil.rmtree(work_dir, ignore_errors=True)
    return result


def run_gradle_layers(run_full_check: bool) -> dict:
    gradle = str(ROOT_DIR / ("gradlew.bat" if sys.platform == "win32" else "gradlew"))
    tasks = ["check"] if run_full_check else [
        ":common:boot:test",
        ":common:common-core:test",
        ":common:common-platform-api:test",
        ":platform:platform-bukkit:test",
        ":platform:platform-bungee:test",
        ":platform:platform-velocity:test",
        ":platform:platform-afybroker:test",
        ":verification:test",
    ]
    log("L1-L3", f"Running Gradle: {' '.join(tasks)}")
    t0 = time.monotonic()
    res = subprocess.run([gradle, *tasks], cwd=ROOT_DIR)
    return {
        "tasks": tasks,
        "elapsed_sec": round(time.monotonic() - t0, 2),
        "passed": res.returncode == 0,
    }


def main():
    parser = argparse.ArgumentParser(description="TabooLib 6.5/7.0 共享底座四层自动化验收")
    parser.add_argument("--targets", default=",".join(DEFAULT_TARGETS), help="逗号分隔的真服目标（默认: paper-1.21.1,spigot-1.20.4,paper-1.16.5）")
    parser.add_argument("--skip-gradle", action="store_true", help="跳过 L1~L3 Gradle 测试，仅运行 L4 真服 E2E（要求已生成 verification-index.properties）")
    parser.add_argument("--full-check", action="store_true", help="运行全仓 ./gradlew check（覆盖全部 60 个子工程）")
    parser.add_argument("--keep-workdir", action="store_true", help="保留临时服务端工作目录")
    args = parser.parse_args()

    report = {"timestamp": time.strftime("%Y-%m-%d %H:%M:%S"), "gradle": None, "servers": [], "passed": False}

    if not args.skip_gradle:
        gradle_res = run_gradle_layers(args.full_check)
        report["gradle"] = gradle_res
        if not gradle_res["passed"]:
            log("FAIL", "L1~L3 Gradle verification failed; aborting L4.")
            save_report(report)
            sys.exit(1)
    elif not INDEX_FILE.is_file():
        gradle = str(ROOT_DIR / ("gradlew.bat" if sys.platform == "win32" else "gradlew"))
        subprocess.run([gradle, ":verification:generateVerificationIndex"], cwd=ROOT_DIR, check=True)

    index = parse_properties(INDEX_FILE)
    repo_map = build_offline_maven_map(index)
    log("L4", f"Offline Maven repository indexed {len(repo_map) // 2} artifacts (version={index['taboolib.version']})")

    targets = [t.strip() for t in args.targets.split(",") if t.strip()]
    all_servers_ok = True
    for target in targets:
        res = run_target_e2e(target, index, repo_map, args.keep_workdir)
        report["servers"].append(res)
        if not res["passed"]:
            all_servers_ok = False
            log("FAIL", f"[{target}] FAILED: {res.get('error') or res}")

    report["passed"] = all_servers_ok and (report["gradle"] is None or report["gradle"]["passed"])
    save_report(report)

    print("\n================ TabooLib Foundation Verification Summary ================")
    if report["gradle"] is not None:
        print(f"  L1-L3 Gradle ({', '.join(report['gradle']['tasks'])}): {'PASS' if report['gradle']['passed'] else 'FAIL'} ({report['gradle']['elapsed_sec']}s)")
    for s in report["servers"]:
        cold = s.get("cold") or {}
        warm = s.get("warm") or {}
        status = "PASS" if s["passed"] else "FAIL"
        print(
            f"  L4 {s['target']:15s}: {status} | "
            f"cold={cold.get('elapsed_sec', '?')}s (http={cold.get('http_requests', '?')}) | "
            f"warm={warm.get('elapsed_sec', '?')}s (offline)"
        )
    print(f"  Report: {REPORT_PATH}")
    print("==========================================================================\n")
    sys.exit(0 if report["passed"] else 1)


def save_report(report: dict):
    REPORT_PATH.parent.mkdir(parents=True, exist_ok=True)
    REPORT_PATH.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")


if __name__ == "__main__":
    main()
