# /// script
# requires-python = ">=3.11"
# dependencies = ["matplotlib>=3.8"]
# ///
import csv
import os
import platform
import shutil
import statistics
import subprocess
from datetime import UTC, datetime
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
from generate import generate

HERE = Path(__file__).resolve().parent
ENGINE = HERE.parent / "engine"
RESULTS = HERE / "results"
REPS = 5
HEAP = "-Xmx4g"
WHERE = "WHERE o_custname = s_custname AND s_custname = c_name AND c_city = 'city042'"
MIN_FROM = "customers, shipments, orders"
MAX_FROM = "orders, shipments, customers"
CONFIGS = {
    "min": ("syntax", MIN_FROM),
    "max": ("syntax", MAX_FROM),
    "optimized_min": ("optimized", MIN_FROM),
    "optimized_max": ("optimized", MAX_FROM),
}


def engine(cwd, *args, stdout=None):
    env = {**os.environ, "ENGINE_JAVA_OPTS": HEAP}
    subprocess.run([ENGINE, *args], cwd=cwd, env=env, check=True,
                   stdout=stdout or subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def output(*command):
    result = subprocess.run(command, capture_output=True, text=True, check=False)
    return (result.stdout or result.stderr).splitlines()[0]


def cpu():
    try:
        return output("sysctl", "-n", "machdep.cpu.brand_string")
    except FileNotFoundError:
        return platform.processor()


def run():
    for name in ["data", "logs", "input", "results", "analysis"]:
        shutil.rmtree(HERE / name, ignore_errors=True)
    RESULTS.mkdir()
    (HERE / "analysis").mkdir()
    generate(HERE / "input")
    engine(HERE, "-f", "load.sql")

    log = HERE / "logs" / "engine.log"
    runs = []
    for repetition in range(REPS + 1):
        for config, (mode, tables) in CONFIGS.items():
            engine(HERE, "-j", mode, "-c", f"SELECT * FROM {tables} {WHERE}")
            session = log.read_text().splitlines()[-1].split(",")[1]
            runs.append(f"{session},{config},{repetition}\n")
    if list((HERE / "logs").glob("engine-*.log")):
        raise SystemExit("the log rotated; the analysis expects one file")
    (RESULTS / "runs.csv").write_text("".join(runs))
    shutil.copy(log, RESULTS / "benchmark-log.csv")

    (RESULTS / "conditions.txt").write_text(
        f"date: {datetime.now(UTC):%Y-%m-%dT%H:%M:%SZ}\n"
        f"commit: {output('git', 'rev-parse', '--short', 'HEAD')}\n"
        f"machine: {platform.platform()}, {cpu()}\n"
        f"java: {output('java', '-version')}\n"
        f"ENGINE_JAVA_OPTS: {HEAP}\n"
        "data: 1000 customers, 100000 orders, 100000 shipments, seed 42, filter c_city = 'city042'\n"
        f"runs: round 0 is a discarded warm-up, then {REPS} rounds of all configurations in rotation\n"
        "each run: a fresh JVM (cold JIT), OS page cache warm, rows written to /dev/null\n")

    with open(RESULTS / "analysis.csv", "w") as f:
        engine(HERE / "analysis", "-f", "../analysis.sql", stdout=f)


def fields(message):
    return dict(part.split("=", 1) for part in message.split(" ") if "=" in part)


def report():
    runtimes = {config: [] for config in CONFIGS}
    joins = {}
    with open(RESULTS / "analysis.csv") as f:
        for row in csv.reader(f):
            class_name, message, config, repetition = row[5], row[6], row[8], int(row[9])
            if repetition == 0:
                continue
            values = fields(message)
            if class_name == "Executor" and values.get("statement") == "SELECT":
                runtimes[config].append(int(values["durationMs"]))
            if class_name == "HashJoinOperator":
                sizes = (int(values["estRows"]), int(values["rowsOut"]))
                joins.setdefault((config, values["tables"]), set()).add(sizes)

    with open(RESULTS / "runtime.csv", "w", newline="") as f:
        writer = csv.writer(f)
        writer.writerow(["config", "runs", "median_ms", "min_ms", "max_ms"])
        for config, ms in runtimes.items():
            writer.writerow([config, len(ms), statistics.median(ms), min(ms), max(ms)])

    with open(RESULTS / "estimates.csv", "w", newline="") as f:
        writer = csv.writer(f)
        writer.writerow(["config", "join", "estRows", "rowsOut", "est_over_actual"])
        for (config, tables), sizes in joins.items():
            if len(sizes) != 1:
                raise SystemExit(f"{config} {tables}: sizes differ between runs: {sizes}")
            est, actual = sizes.pop()
            writer.writerow([config, tables, est, actual, round(est / actual, 2)])

    fig, ax = plt.subplots(figsize=(6, 4))
    for x, (config, ms) in enumerate(runtimes.items()):
        ax.scatter([x] * len(ms), ms, color="tab:blue", alpha=0.6)
        ax.hlines(statistics.median(ms), x - 0.25, x + 0.25, color="black")
    ax.set_xticks(range(len(runtimes)), list(runtimes))
    ax.set_xlabel("configuration")
    ax.set_ylabel("statement durationMs (ms)")
    ax.set_ylim(bottom=0)
    ax.set_title("Join order: each run as a dot, median as a line")
    fig.savefig(RESULTS / "runtime.png", dpi=150, bbox_inches="tight")


if __name__ == "__main__":
    run()
    report()
