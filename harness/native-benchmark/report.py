"""Summarize whole runs, never average per-instance percentiles."""
from statistics import median

MIB = 1024**2


def spread(xs):
    return f"{median(xs):.2f} [{min(xs):.2f}–{max(xs):.2f}]"


def compare(xs, base):
    change = 100 * (median(xs) / median(base) - 1)
    overlap = max(min(xs), min(base)) <= min(max(xs), max(base))
    noisy = abs(change) < 3 or overlap
    return f"{change:+.1f}%" + (" ~" if noisy else "")


def summary(data):
    opt = data["options"]
    cold, loads = data["cold"], data["loads"]
    def series(rows, key):
        return [v for k, v in rows.items() if k.startswith(key + "/")]
    lines = ["# Linux benchmark", "",
             f"CPU sets (application, PostgreSQL, k6) {data['inputs']['cpus']}.",
             f"PostgreSQL storage: {data['inputs']['pg_storage']}.",
             f"Each group shares {data['inputs']['memory_mib']} MiB and {data['inputs']['connections']} pooled connections.",
             "Medians [min–max] in ms and MiB. Deltas compare with the same engine's trained JVM.",
             "A ~ marks overlapping ranges or a difference below 3% (indistinguishable here, not a confidence test).", ""]
    if opt["starts"] < 30 or "native" not in opt["variants"]:
        lines.append("**Pipeline check only. Do not use these results for gates.**")
    for engine in ("cio", "netty"):
        lines.extend(["", f"## {engine}", "", "### Process start to first database response", "",
                      "| Runtime | Empty | Δ | Existing | Δ | Trust, existing |",
                      "|---|---|---|---|---|---|"])
        def column(v, case, field="total"):
            return [x[field] for x in series(cold, f"{engine}/{v}/{case}")]
        for v in opt["variants"]:
            cells = [v]
            for case in ("empty", "existing", "trust"):
                xs = column(v, case)
                cells.append(spread(xs))
                if case != "trust":
                    cells.append(compare(xs, column("aot", case)))
            lines.append("| " + " | ".join(cells) + " |")
        lines.extend(["", "Median startup intervals in ms. Nested intervals overlap.", "",
                      "| Runtime | Schema | Docker wall | DNS | TCP | Auth | Pool | Lock auth | Lock setup | Lock SQL | Migrations | Schema check | Scheduler | Ready hooks | First HTTP |",
                      "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"])
        for v in opt["variants"]:
            for case in ("empty", "existing", "trust"):
                fields = "docker_wall dns tcp auth pool lock_auth lock_setup lock_sql migrations schema scheduler readiness first_http"
                times = [f"{median(column(v, case, key)):.2f}" for key in fields.split()]
                lines.append("| " + " | ".join([v, case, *times]) + " |")
        for density in (False, True):
            lines.extend(["", "### Density" if density else "### Single instance", "",
                          "| Runtime | N | Idle current | Δ | Idle anon | Closed current | Closed req/s | Δ | Closed p50 / p99 | Fixed req/s | Fixed p50 / p99 | Errors |",
                          "|---|---|---|---|---|---|---|---|---|---|---|---|"])
            def samples(v):
                key = f"{engine}/{v}"
                n = data["density"][key] if density else 1
                return n, series(loads, f"{key}/{n}")
            def memory(rows, phase, field):
                return [row[phase]["total"][field]/MIB for row in rows]
            _, baseline = samples("aot")
            for v in opt["variants"]:
                n, rows = samples(v)
                if len(rows) != opt["reps"] or not all(row["ok"] for row in rows):
                    raise ValueError(f"incomplete {engine}/{v}/{n}")
                idle = memory(rows, "idle", "current")
                cells = [v, str(n), spread(idle), compare(idle, memory(baseline, "idle", "current")),
                         spread(memory(rows, "idle", "anon")), spread(memory(rows, "closed_memory", "current"))]
                for mode in ("closed", "fixed"):
                    rates = [row[mode]["rps"] for row in rows]
                    cells.append(spread(rates))
                    if mode == "closed":
                        cells.append(compare(rates, [row[mode]["rps"] for row in baseline]))
                    cells.append(" / ".join(spread([row[mode][p] for row in rows]) for p in ("p50", "p99")))
                cells.append(str(sum(row[m]["errors"] for row in rows for m in ("warm", "closed", "fixed"))))
                lines.append("| " + " | ".join(cells) + " |")
    lines += ["", "### Rejected groups", ""]
    lines.extend(f"- {key} — {row['reason']}" for key, row in loads.items() if not row["ok"])
    retried = [(key, row) for failure in data.get("failures", []) for key, row in failure.items()]
    if retried:
        lines += ["", "### Retried single-instance trials", "",
                  "These failed, stopped the run and were measured again. The tables contain only the retry.", ""]
        for key, row in retried:
            dropped = sum(row[mode]["dropped"] for mode in ("warm", "closed", "fixed") if mode in row)
            lines.append(f"- {key} — {row['reason']}, {dropped} dropped arrivals")
    return "\n".join(lines) + "\n"
