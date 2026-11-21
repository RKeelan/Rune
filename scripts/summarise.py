"""Summarises the rounds of timings that round.sh leaves, pooling rounds by label.

Each round has its own directory in the results directory, named r<round>-<label>, such as
r1-b58fa12. Rounds with the same label are pooled, so naming each round after its build and
alternating the builds compares them. Other directories are ignored.

Usage: python scripts/summarise.py <results directory>
"""

import math
import re
import statistics
import sys
from collections import defaultdict
from pathlib import Path

FILES = ("10mb.md", "500mb.md", "2gb.md")
QUARTERS = ("line index 1/4", "line index 1/2", "line index 3/4")
ROUND = re.compile(r"r(\d+)-(.+)")


def pct(values, p):
    """Nearest-rank percentile."""
    s = sorted(values)
    if not s:
        return float("nan")
    return s[max(0, math.ceil(p / 100 * len(s)) - 1)]


def hist_pct(hist, p):
    total = sum(hist.values())
    need = p / 100 * total
    run = 0
    for ms in sorted(hist):
        run += hist[ms]
        if run >= need:
            return ms
    return float("nan")


def app_pids(log):
    """The processes that logged the app's start."""
    return set(
        re.findall(
            r"^\S+ \S+\s+(\d+)\s+\d+ I Rune\s*: RUNE application created",
            log,
            re.MULTILINE,
        )
    )


def problems(log, where, pids=()):
    """Errors, crashes, ANRs, and skipped frames that the app's processes logged: those in pids,
    and those whose start the log holds."""
    found = []
    pids = app_pids(log) | set(pids)
    for line in log.splitlines():
        m = re.match(r"^\S+ \S+\s+(\d+)\s+\d+ ([EWF]) (.*)$", line)
        if m and m.group(1) in pids and m.group(2) in "EF":
            found.append(f"{where}: {line}")
        if re.search(
            r"FATAL EXCEPTION|ANR in com\.rkeelan|Application Not Responding.*rkeelan",
            line,
        ):
            found.append(f"{where}: {line}")
        if re.search(r"Choreographer.*Skipped \d+ frames", line):
            m = re.match(r"^\S+ \S+\s+(\d+)", line)
            if m and m.group(1) in pids:
                found.append(f"{where}: {line}")
    return found


def meminfo(text):
    out = {}
    for key, label in (
        ("Java Heap:", "java"),
        ("Native Heap:", "native"),
        ("TOTAL PSS:", "pss"),
    ):
        m = re.search(re.escape(key) + r"\s+(\d+)", text)
        if m:
            out[label] = int(m.group(1)) / 1024
    return out


def main(results):
    rounds = sorted(
        (int(m.group(1)), m.group(2), d)
        for d in results.iterdir()
        if d.is_dir() and (m := ROUND.fullmatch(d.name))
    )
    labels = list(dict.fromkeys(label for _, label, _ in rounds))
    # label -> (file, metric) -> values
    opens = defaultdict(lambda: defaultdict(list))
    # label -> InputConnection call -> ms
    typing = defaultdict(lambda: defaultdict(list))
    typing_rounds = defaultdict(list)
    scroll_rounds = defaultdict(list)
    scroll_hist = defaultdict(lambda: defaultdict(int))
    issues = []

    for _, label, d in rounds:
        for am in sorted(d.glob("open-*.am.txt")):
            stem = am.name[: -len(".am.txt")]
            file = stem.split("-")[1]
            if not (d / f"{stem}.meminfo.txt").exists():
                continue
            a = am.read_text(errors="replace")
            log = (d / f"{stem}.logcat.txt").read_text(errors="replace")
            mem = meminfo((d / f"{stem}.meminfo.txt").read_text(errors="replace"))
            total = re.search(r"TotalTime: (\d+)", a)
            state = re.search(r"LaunchState: (\w+)", a)
            frame = re.search(r"editor first text frame ([\d.]+) ms after (\w+)", log)
            index = re.search(
                r"line index \S+ lines=\d+ bytes=\d+ ms=(\d+)(?: quarters=(\d+),(\d+),(\d+),\d+)?",
                log,
            )
            created = re.search(r"application created \(\+(\d+) ms\)", log)
            if state and state.group(1) != "COLD":
                issues.append(f"{d.name}/{stem}: launch state {state.group(1)}")
            if total:
                opens[label][(file, "TotalTime")].append(int(total.group(1)))
            if frame:
                opens[label][(file, "first text frame")].append(float(frame.group(1)))
            if index:
                opens[label][(file, "line index")].append(int(index.group(1)))
                # When the scan had read a quarter, a half, and three quarters of the file.
                if index.group(2):
                    for i, part in enumerate(QUARTERS):
                        opens[label][(file, part)].append(int(index.group(i + 2)))
            if created:
                opens[label][(file, "app created")].append(int(created.group(1)))
            for k, v in mem.items():
                opens[label][(file, k)].append(v)
            issues += problems(log, f"{d.name}/{stem}")

        t = d / "typing-logcat.txt"
        close = d / "after-close.txt"
        if t.exists() and close.exists():
            log = t.read_text(errors="replace")
            pid = d / "typing-pid.txt"
            pids = pid.read_text(errors="replace").split() if pid.exists() else []
            vals = []
            for op, ms in re.findall(r"RUNE interaction (\S+) ([\d.]+) ms", log):
                typing[label][op].append(float(ms))
                vals.append(float(ms))
            typing_rounds[label].append((d.name, vals))
            issues += problems(log, f"{d.name}/typing", pids)
            closed = close.read_text(errors="replace")
            if not re.search(r'journals: "\s*$', closed):
                issues.append(
                    f"{d.name}: document may not have closed: {closed.strip()}"
                )
        elif t.exists():
            issues.append(f"{d.name}: typing not summarised: 2gb.md was not closed")

        g = d / "scroll-gfxinfo.txt"
        if g.exists() and (d / "scroll-logcat.txt").exists():
            text = g.read_text(errors="replace")
            # The first block of stats is the app's own; later ones are per window.
            block = text[text.find("Stats since") :]
            stats = {}
            for key in (
                "Total frames rendered",
                "Janky frames",
                "Janky frames (legacy)",
                "50th percentile",
                "90th percentile",
                "95th percentile",
                "99th percentile",
                "Number Missed Vsync",
                "Number High input latency",
                "Number Slow UI thread",
                "Number Frame deadline missed",
                "Number Frame deadline missed (legacy)",
            ):
                m = re.search(r"^" + re.escape(key) + r": (\d+)", block, re.MULTILINE)
                if m:
                    stats[key] = int(m.group(1))
            gpu = {}
            for p in (50, 90, 95, 99):
                m = re.search(rf"^{p}th gpu percentile: (\d+)", block, re.MULTILINE)
                if m:
                    gpu[p] = int(m.group(1))
            stats["gpu"] = gpu
            m = re.search(r"^HISTOGRAM: (.*)$", block, re.MULTILINE)
            if m:
                for ms, n in re.findall(r"(\d+)ms=(\d+)", m.group(1)):
                    scroll_hist[label][int(ms)] += int(n)
            counts = []
            for name in ("scroll-dump-before.txt", "scroll-dump-after.txt"):
                f = d / name
                m = f.exists() and re.search(r"notReady=(\d+)", f.read_text(errors="replace"))
                counts.append(int(m.group(1)) if m else None)
            if None not in counts:
                stats["not ready"] = counts[1] - counts[0]
            m = d / "scroll-meminfo.txt"
            if m.exists():
                stats["memory"] = meminfo(m.read_text(errors="replace"))
            scroll_rounds[label].append((d.name, stats))
            issues += problems(
                (d / "scroll-logcat.txt").read_text(errors="replace"),
                f"{d.name}/scroll",
            )

    print("Rounds:", ", ".join(d.name for _, _, d in rounds))
    print()
    print("== Opening (cold process)")
    for file in FILES:
        print(f"-- {file}")
        for label in labels:
            o = opens[label]
            parts = []
            for metric in (
                "TotalTime",
                "first text frame",
                *QUARTERS,
                "line index",
                "app created",
            ):
                v = o.get((file, metric), [])
                if v:
                    parts.append(
                        f"{metric} median {statistics.median(v):.1f} p90 {pct(v, 90):.1f} ms (n={len(v)})"
                    )
            for metric in ("pss", "java", "native"):
                v = o.get((file, metric), [])
                if v:
                    parts.append(f"{metric} median {statistics.median(v):.1f} MB")
            print(f"  {label}:")
            for p in parts:
                print(f"    {p}")

    print()
    print(
        "== Typing in 2gb.md at 1.5 GB (RUNE interaction, InputConnection call to frame commit)"
    )
    for label in labels:
        allv = [v for vals in typing[label].values() for v in vals]
        if not allv:
            continue
        print(
            f"  {label}: all median {statistics.median(allv):.1f} p90 {pct(allv, 90):.1f} "
            f"p99 {pct(allv, 99):.1f} max {max(allv):.1f} ms (n={len(allv)})"
        )
        print(f"    within 17 ms: {sum(v <= 17 for v in allv) / len(allv):.0%}")
        for op, vals in sorted(typing[label].items()):
            print(
                f"    {op}: median {statistics.median(vals):.1f} p90 {pct(vals, 90):.1f} ms (n={len(vals)})"
            )
        for name, vals in typing_rounds[label]:
            if vals:
                print(
                    f"    {name}: median {statistics.median(vals):.1f} p90 {pct(vals, 90):.1f} "
                    f"max {max(vals):.1f} (n={len(vals)})"
                )

    print()
    print("== Scrolling in 2gb.md at 1.5 GB (gfxinfo)")
    for label in labels:
        h = scroll_hist[label]
        if not h:
            continue
        total = sum(h.values())
        print(
            f"  {label}: pooled p50 {hist_pct(h, 50)} p90 {hist_pct(h, 90)} p95 {hist_pct(h, 95)} "
            f"p99 {hist_pct(h, 99)} ms (frames={total}); "
            f"over 8 ms: {sum(n for ms, n in h.items() if ms > 8)}, "
            f"over 16 ms: {sum(n for ms, n in h.items() if ms > 16)}"
        )
        for name, s in scroll_rounds[label]:
            print(
                f"    {name}: frames {s.get('Total frames rendered')} janky {s.get('Janky frames')} "
                f"legacy {s.get('Janky frames (legacy)')} "
                f"p50/90/95/99 {s.get('50th percentile')}/{s.get('90th percentile')}/"
                f"{s.get('95th percentile')}/{s.get('99th percentile')} "
                f"gpu p50/90/99 {s['gpu'].get(50)}/{s['gpu'].get(90)}/{s['gpu'].get(99)} "
                f"missed vsync {s.get('Number Missed Vsync')} slow UI {s.get('Number Slow UI thread')} "
                f"deadline missed {s.get('Number Frame deadline missed')}/"
                f"{s.get('Number Frame deadline missed (legacy)')} "
                f"high input latency {s.get('Number High input latency')} "
                f"not ready {s.get('not ready')} "
                + " ".join(f"{k} {v:.1f} MB" for k, v in s.get("memory", {}).items())
            )

    print()
    print("== Issues")
    for i in issues or ["none"]:
        print(" ", i)


if __name__ == "__main__":
    main(Path(sys.argv[1]))
