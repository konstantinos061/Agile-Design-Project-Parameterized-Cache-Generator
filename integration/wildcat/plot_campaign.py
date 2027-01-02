"""Turn a campaign CSV into the report figures: python3 plot_campaign.py results.csv

Writes next to the CSV: reliability.png (experiment A), regions.png (B), parity.png (C), summary.md
"""
import csv
import math
import os
import sys
from collections import Counter, defaultdict

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

INK, INK2, GRID, AXIS = "#191919", "#666666", "#e7e7e7", "#c2c2c2"
WAYS = {"1": "#257de0", "2": "#f47230", "4": "#00b894"}
OUTCOMES = [("correct", "Correct", "#dcdcdc"), ("correct_slow", "Correct, slower", "#a3a3a3"), ("correct_fast", "Correct, faster", "#9ed3a6"),
            ("detected", "Detected", "#257de0"), ("hang", "Hang", "#f2a600"), ("wrong", "Wrong result", "#dc3c3d")]
POLICY = {"WriteBack": "Write-back", "WriteThrough": "Write-through"}
PROTECTION = [(("false", "false"), "No parity"), (("true", "false"), "Data parity"),
              (("false", "true"), "Metadata parity"), (("true", "true"), "Data + metadata parity")]

plt.rcParams.update({"font.size": 10, "text.color": INK, "axes.labelcolor": INK2, "xtick.color": INK2,
                     "ytick.color": INK2, "axes.edgecolor": AXIS, "axes.spines.top": False,
                     "axes.spines.right": False, "axes.titlesize": 11, "axes.titlelocation": "left"})


def interval(k, n, z=1.96):
    """95 % Wilson interval of a percentage: how far off k out of n runs can be."""
    p, d = k / n, 1 + z * z / n
    mid, half = (p + z * z / (2 * n)) / d, z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / d
    return 100 * max(0, mid - half), 100 * min(1, mid + half)


def correct(c):
    return c["correct"] + c["correct_slow"] + c["correct_fast"]


def n50(points):
    """Number of faults at which half of the runs are no longer correct (points: n -> percentage)."""
    last = None
    for n, pct in sorted(points.items()):
        if pct <= 50:
            if last is None:
                return f"<= {n}"
            n0, p0 = last
            f = (p0 - 50) / (p0 - pct)
            return f"{2 ** (math.log2(n0) + f * (math.log2(n) - math.log2(n0))):.0f}"
        last = (n, pct)
    return f"> {max(points)}" if points else "-"


def stacked(ax, positions, counters, horizontal=False, labels=True):
    start = [0.0] * len(counters)
    for key, _, color in OUTCOMES:
        size = [100 * c[key] / sum(c.values()) for c in counters]
        draw = ax.barh if horizontal else ax.bar
        draw(positions, size, 0.72, start, color=color, edgecolor="white", linewidth=1.2)
        for p, s, b in zip(positions, size, start):
            if labels and s >= 9:
                x, y = (b + s / 2, p) if horizontal else (p, b + s / 2)
                ax.text(x, y, f"{s:.0f}", ha="center", va="center", fontsize=8,
                        color="white" if key in ("detected", "wrong") else INK)
        start = [a + b for a, b in zip(start, size)]


def outcome_legend(fig):
    fig.legend([plt.Rectangle((0, 0), 1, 1, color=c) for _, _, c in OUTCOMES], [l for _, l, _ in OUTCOMES],
               loc="lower center", ncol=5, frameon=False, fontsize=9)


def count_axis(ax, ns):
    ax.set_xscale("log", base=2)
    ax.set_xticks(ns, [str(n) for n in ns])
    ax.minorticks_off()


def reliability(groups, folder, md):
    data = {k: c for k, c in groups.items() if k[5] == "random" and k[2:4] == ("false", "false")}
    apps = sorted({k[4] for k in data}, reverse=True)
    pols = [p for p in POLICY if any(k[0] == p for k in data)]
    if not data:
        return
    fig, axes = plt.subplots(len(apps), len(pols), figsize=(4.6 * len(pols), 3.1 * len(apps) + 0.6),
                             sharex=True, sharey=True, squeeze=False)
    md += ["## Reliability (random faults, no parity)", "",
           "N50 = number of faults at which half of the runs are no longer correct.", "",
           "| Benchmark | Policy | Ways | N50 |", "| --- | --- | --- | --- |"]
    for row, app in zip(axes, apps):
        for ax, pol in zip(row, pols):
            for ways, color in WAYS.items():
                pts = {int(k[7]): c for k, c in data.items() if k[0] == pol and k[1] == ways and k[4] == app}
                if not pts:
                    continue
                ns = sorted(pts)
                pct = {n: 100 * correct(pts[n]) / sum(pts[n].values()) for n in ns}
                band = [interval(correct(pts[n]), sum(pts[n].values())) for n in ns]
                ax.fill_between(ns, [b[0] for b in band], [b[1] for b in band], color=color, alpha=0.12, lw=0)
                ax.plot(ns, [pct[n] for n in ns], color=color, lw=2, marker="o", ms=6, mec="white", mew=1.2,
                        label=f"{ways}-way")
                count_axis(ax, ns)
                md.append(f"| {app} | {POLICY[pol]} | {ways} | {n50(pct)} |")
            ax.axhline(50, color=AXIS, lw=1, ls=(0, (4, 3)))
            ax.set_title(f"{app}, {POLICY[pol].lower()}")
            ax.set_ylim(0, 103)
            ax.grid(axis="y", color=GRID, lw=0.8)
            ax.set_axisbelow(True)
    for ax in axes[-1]:
        ax.set_xlabel("Random bit flips per run")
    for row in axes:
        row[0].set_ylabel("Correct runs (%)")
    handles, labels = axes[0][0].get_legend_handles_labels()
    fig.legend(handles, labels, loc="lower center", ncol=3, frameon=False)
    fig.tight_layout(rect=(0, 0.05, 1, 1))
    fig.savefig(os.path.join(folder, "reliability.png"), dpi=200)
    md.append("")


def regions(groups, folder, md):
    data = {k: c for k, c in groups.items() if k[5] == "targeted"}
    if not data:
        return
    cfgs = [(p, w) for p in POLICY for w in WAYS if any(k[:2] == (p, w) for k in data)]
    names = [r for r in ("data", "tag", "valid", "dirty") if any(k[6] == r for k in data)]
    fig, axes = plt.subplots(1, len(names), figsize=(2.9 * len(names) + 1.2, 0.45 * len(cfgs) + 1.6), sharey=True,
                             squeeze=False)
    md += ["## One flip in one region (no parity)", "",
           "| Region | Policy | Ways | " + " | ".join(l for _, l, _ in OUTCOMES) + " | Runs |",
           "| --- " * (len(OUTCOMES) + 4) + "|"]
    for ax, region in zip(axes[0], names):
        rows = []
        for i, (pol, ways) in enumerate(cfgs):
            c = sum((c for k, c in data.items() if k[:2] == (pol, ways) and k[6] == region), Counter())
            if c:
                rows.append((i, c))
                total = sum(c.values())
                md.append(f"| {region} | {POLICY[pol]} | {ways} | " +
                          " | ".join(f"{100 * c[k] / total:.1f} %" for k, _, _ in OUTCOMES) + f" | {total} |")
            else:
                ax.text(2, i, "no dirty bits", va="center", fontsize=8, color=INK2)
        stacked(ax, [i for i, _ in rows], [c for _, c in rows], horizontal=True)
        ax.set_title(f"{region.capitalize()} bit")
        ax.set_xlim(0, 100)
        ax.set_xlabel("Runs (%)")
        ax.tick_params(axis="y", length=0)
    axes[0][0].set_yticks(range(len(cfgs)), [f"{POLICY[p]}, {w}-way" for p, w in cfgs])
    axes[0][0].invert_yaxis()
    outcome_legend(fig)
    fig.tight_layout(rect=(0, 0.09, 1, 1))
    fig.savefig(os.path.join(folder, "regions.png"), dpi=200)
    md.append("")


def parity(groups, folder, md):
    data = {k: c for k, c in groups.items() if k[5] == "random" and k[4] == "prefix" and k[:2] == ("WriteBack", "2")}
    panels = [(p, t) for p, t in PROTECTION if any(k[2:4] == p for k in data)]
    if len(panels) < 2:
        return
    fig, axes = plt.subplots(1, len(panels), figsize=(3 * len(panels), 3.4), sharey=True)
    md += ["## Parity (2-way write-back, prefix, random faults)", "",
           "| Protection | Faults | " + " | ".join(l for _, l, _ in OUTCOMES) + " | Runs |",
           "| --- " * (len(OUTCOMES) + 3) + "|"]
    for ax, (prot, title) in zip(axes, panels):
        pts = {int(k[7]): c for k, c in data.items() if k[2:4] == prot}
        ns = sorted(pts)
        stacked(ax, range(len(ns)), [pts[n] for n in ns], labels=False)
        ax.set_xticks(range(len(ns)), [str(n) for n in ns])
        ax.set_title(title)
        ax.set_xlabel("Random bit flips per run")
        for n in ns:
            total = sum(pts[n].values())
            md.append(f"| {title} | {n} | " +
                      " | ".join(f"{100 * pts[n][k] / total:.1f} %" for k, _, _ in OUTCOMES) + f" | {total} |")
    axes[0].set_ylabel("Runs (%)")
    axes[0].set_ylim(0, 100)
    outcome_legend(fig)
    fig.tight_layout(rect=(0, 0.09, 1, 1))
    fig.savefig(os.path.join(folder, "parity.png"), dpi=200)
    md.append("")


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else "build/fi/results.csv"
    known = {k for k, _, _ in OUTCOMES}
    groups, bad = defaultdict(Counter), Counter()
    with open(path, newline="") as f:
        for r in csv.DictReader(f):
            if r["faults"] is None:
                continue                                  # row cut off by a crash
            if r["outcome"] not in known:
                bad[r["outcome"]] += 1
                continue
            groups[(r["policy"], r["ways"], r["data_parity"], r["meta_parity"], r["app"], r["mode"], r["region"],
                    r["n"])][r["outcome"]] += 1
    if bad:
        sys.exit(f"Unknown outcomes {dict(bad)}: is SignatureAnalyzer.classify finished?")
    folder, md = os.path.dirname(path) or ".", ["# Campaign summary", ""]
    reliability(groups, folder, md)
    regions(groups, folder, md)
    parity(groups, folder, md)
    with open(os.path.join(folder, "summary.md"), "w") as f:
        f.write("\n".join(md) + "\n")
    print(f"{sum(sum(c.values()) for c in groups.values())} runs -> figures and summary.md in {folder}")


if __name__ == "__main__":
    main()
