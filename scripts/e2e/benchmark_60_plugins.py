#!/usr/bin/env python3
"""
TabooLib 6.5 60 插件规模多维度基准与压力测试编排脚本：
1. 编译最新代码与测试类路径；
2. 在独立干净的 JVM 进程中运行 60 插件全冷启动（cold）+ 高频事件压测（100 万次）+ 150 MB JAR 指纹 A/B 对比 + 卸载 GC 回收；
3. 在第二个全新独立 JVM 进程中复用磁盘 BinaryCache 运行 60 插件真实温启动（warm）+ 卸载 GC 回收；
4. 汇总输出结构化 JSON 报告至 .e2e/reports/benchmark-60-plugins.json 并打印多维度可读汇总表。
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
GRADLEW = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
REPORT_DIR = ROOT / ".e2e" / "reports"


def run(cmd, cwd=None, check=True):
    print(f"+ {' '.join(str(c) for c in cmd)}", flush=True)
    proc = subprocess.run(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
    if check and proc.returncode != 0:
        print(proc.stdout)
        raise RuntimeError(f"Command failed with exit code {proc.returncode}")
    return proc.stdout


def resolve_java():
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if candidate.is_file():
            return str(candidate)
    return "java"


def build_and_get_classpath():
    out = run([str(GRADLEW), ":platform:platform-bukkit:testClasses", ":platform:platform-bukkit:printTestClasspath", "-q"], cwd=ROOT)
    for line in reversed(out.splitlines()):
        if line.startswith("TABOOLIB_TEST_CP="):
            return line[len("TABOOLIB_TEST_CP="):].strip()
    raise RuntimeError(f"Failed to resolve test classpath from Gradle output:\n{out}")


def run_benchmark_jvm(java_bin, classpath, mode, workdir, report_path, args):
    cmd = [
        java_bin,
        f"-Xms{args.heap}",
        f"-Xmx{args.heap}",
        "-XX:+UseG1GC",
        "-cp",
        classpath,
        "taboolib.platform.SixtyPluginBenchmarkRunner",
        "--mode", mode,
        "--workdir", str(workdir),
        "--report", str(report_path),
        "--plugins", str(args.plugins),
        "--classes", str(args.classes_per_plugin),
        "--events", str(args.events),
        "--bigjars", str(args.plugins),
        "--bigjarkb", str(args.big_jar_kb),
    ]
    out = run(cmd, cwd=workdir)
    for line in out.splitlines():
        if line.strip():
            print(f"  {line}", flush=True)
    return json.loads(report_path.read_text(encoding="utf-8"))


def print_summary(cold, warm):
    cs, ws = cold["startup"], warm["startup"]
    ev_opt = cold["eventDispatchBenchmark"]["optimized"]
    ev_leg = cold["eventDispatchBenchmark"]["legacyBaseline"]
    fp = cold["fingerprintBenchmark"]
    trim = cold["classVisitorMemoryTrim"]
    print("\n" + "=" * 78)
    print(f"TabooLib 6.5 60-Plugin Benchmark Summary (JVM {cold['jvmVersion']}, Heap {cold['maxHeapMb']} MB)")
    print("=" * 78)
    print(f"[1] 60 Plugins ({cold['totalBusinessClasses']} classes, {cold['totalPluginJarMb']} MB JARs)")
    print(f"    Cold startup total : {cs['totalStartupMs']:8.2f} ms  (avg {cs['avgPerPluginMs']:.2f} ms/plugin | CONST={cs['constMs']} ms, ENABLE={cs['enableMs']} ms, ACTIVE={cs['activeMs']} ms)")
    print(f"    Warm startup total : {ws['totalStartupMs']:8.2f} ms  (avg {ws['avgPerPluginMs']:.2f} ms/plugin | CONST={ws['constMs']} ms, ENABLE={ws['enableMs']} ms, ACTIVE={ws['activeMs']} ms)")
    print(f"    Warm speedup       : {cs['totalStartupMs'] / max(0.01, ws['totalStartupMs']):.2f}x  (CONST P50={ws['constP50Ms']} ms, P95={ws['constP95Ms']} ms)")
    print(f"[2] ClassVisitorHandler ACTIVE Trim & Memory (60 Plugins)")
    print(f"    ReflexClass held   : {trim['reflexClassesBeforeActive']} -> {trim['reflexClassesAfterActive']} (-{trim['reductionPct']}%)")
    print(f"    Heap / OldGen      : {trim['memoryBeforeTrim']['heapUsedMb']} / {trim['memoryBeforeTrim']['oldGenUsedMb']} MB -> {trim['memoryAfterTrim']['heapUsedMb']} / {trim['memoryAfterTrim']['oldGenUsedMb']} MB (Metaspace={trim['memoryAfterTrim']['metaspaceUsedMb']} MB, Direct={trim['memoryAfterTrim']['directMemoryMb']} MB)")
    print(f"[3] Threads (bStats-Metrics)")
    print(f"    At 60-plugin peak  : total={cold['threadsAtPeak']['totalThreads']}, bStats={cold['threadsAtPeak']['bStatsThreads']} (non-daemon={cold['threadsAtPeak']['bStatsNonDaemonThreads']})")
    print(f"    After full unload  : total={cold['unloadGc']['threadsAfterUnload']['totalThreads']}, bStats={cold['unloadGc']['threadsAfterUnload']['bStatsThreads']}")
    print(f"[4] High-Frequency Event Dispatch ({cold['eventDispatchBenchmark']['iterations']:,} events across 60 plugins)")
    print(f"    Before (ArrayDeque): {ev_leg['elapsedMs']:7.2f} ms | {ev_leg['nsPerOp']:6.2f} ns/op | {ev_leg['bytesPerOp']:6.2f} B/op | total alloc={ev_leg['totalAllocatedBytes'] / (1024*1024):.2f} MB | YGC={ev_leg['gc']['youngCount']}")
    print(f"    After  (push/pop)  : {ev_opt['elapsedMs']:7.2f} ms | {ev_opt['nsPerOp']:6.2f} ns/op | {ev_opt['bytesPerOp']:6.2f} B/op | total alloc={ev_opt['totalAllocatedBytes'] / (1024*1024):.2f} MB | YGC={ev_opt['gc']['youngCount']} ({cold['eventDispatchBenchmark']['speedupX']}x faster)")
    print(f"[5] JAR Fingerprint I/O ({fp['jarCount']} JARs, {fp['totalSizeMb']} MB total)")
    print(f"    Full SHA-1         : {fp['fullSha1Ms']:7.2f} ms | alloc={fp['fullSha1AllocMb']:.2f} MB")
    print(f"    Fast Fingerprint   : {fp['fastFingerprintMs']:7.2f} ms | alloc={fp['fastFingerprintAllocMb']:.2f} MB ({fp['speedupX']}x faster)")
    print(f"[6] Full Unload & GC Leak Check")
    print(f"    Cold pass unload   : {cold['unloadGc']['collectedClassLoaders']}/{cold['unloadGc']['totalClassLoaders']} ClassLoaders collected ({cold['unloadGc']['collectionRatePct']}%), heap={cold['unloadGc']['memoryAfterUnload']['heapUsedMb']} MB")
    print(f"    Warm pass unload   : {warm['unloadGc']['collectedClassLoaders']}/{warm['unloadGc']['totalClassLoaders']} ClassLoaders collected ({warm['unloadGc']['collectionRatePct']}%), heap={warm['unloadGc']['memoryAfterUnload']['heapUsedMb']} MB")
    print(f"    Lifecycle hooks    : cold_ok={cold['lifecycleVerification']['allMatched']} ({cold['lifecycleVerification']['disableExecuted']}/60 DISABLE), warm_ok={warm['lifecycleVerification']['allMatched']} ({warm['lifecycleVerification']['disableExecuted']}/60 DISABLE)")
    print("=" * 78)


def main():
    parser = argparse.ArgumentParser(description="Run TabooLib 6.5 60-plugin multi-dimensional benchmark.")
    parser.add_argument("--plugins", type=int, default=60)
    parser.add_argument("--classes-per-plugin", type=int, default=120)
    parser.add_argument("--events", type=int, default=1_000_000)
    parser.add_argument("--big-jar-kb", type=int, default=2560)
    parser.add_argument("--heap", type=str, default="1024m")
    parser.add_argument("--keep-workdir", action="store_true")
    args = parser.parse_args()

    java_bin = resolve_java()
    classpath = build_and_get_classpath()

    workdir = Path(tempfile.mkdtemp(prefix="taboolib-bench60-"))
    REPORT_DIR.mkdir(parents=True, exist_ok=True)
    cold_report_path = workdir / "cold.json"
    warm_report_path = workdir / "warm.json"
    final_report_path = REPORT_DIR / "benchmark-60-plugins.json"

    try:
        print(f"[1/2] Running COLD JVM benchmark ({args.plugins} plugins x {args.classes_per_plugin} classes)...", flush=True)
        cold = run_benchmark_jvm(java_bin, classpath, "cold", workdir, cold_report_path, args)

        print(f"[2/2] Running WARM JVM benchmark (fresh JVM process reusing BinaryCache)...", flush=True)
        warm = run_benchmark_jvm(java_bin, classpath, "warm", workdir, warm_report_path, args)

        combined = {
            "timestamp": datetime.now().isoformat(),
            "config": vars(args),
            "cold": cold,
            "warm": warm,
        }
        final_report_path.write_text(json.dumps(combined, indent=2, ensure_ascii=False), encoding="utf-8")
        print_summary(cold, warm)
        print(f"\nFull JSON report saved to: {final_report_path}")

        # 硬性门禁断言：零泄漏、全生命周期命中、bStats 线程 <= 1 且全为 daemon、事件热路径 0 堆分配
        assert cold["lifecycleVerification"]["allMatched"], "Cold lifecycle hooks mismatch"
        assert warm["lifecycleVerification"]["allMatched"], "Warm lifecycle hooks mismatch"
        assert cold["unloadGc"]["leakedClassLoaders"] == 0, f"Cold leaked CLs: {cold['unloadGc']['leakedClassLoaders']}"
        assert warm["unloadGc"]["leakedClassLoaders"] == 0, f"Warm leaked CLs: {warm['unloadGc']['leakedClassLoaders']}"
        assert cold["threadsAtPeak"]["bStatsThreads"] <= 1, f"Too many bStats threads: {cold['threadsAtPeak']}"
        assert cold["threadsAtPeak"]["bStatsNonDaemonThreads"] == 0, f"Non-daemon bStats thread detected: {cold['threadsAtPeak']}"
        assert cold["unloadGc"]["threadsAfterUnload"]["bStatsThreads"] == 0, "bStats thread remained after full unload"
        assert cold["eventDispatchBenchmark"]["optimized"]["bytesPerOp"] <= 1.0, (
            f"Event dispatch must be near-zero alloc, got {cold['eventDispatchBenchmark']['optimized']['bytesPerOp']} B/op"
        )
    finally:
        if not args.keep_workdir:
            shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
