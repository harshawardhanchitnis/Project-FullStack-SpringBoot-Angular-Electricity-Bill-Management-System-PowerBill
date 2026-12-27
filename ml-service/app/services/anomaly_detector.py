"""Explainable anomaly and tamper detection on hourly smart meter data.

Rules catch the patterns field engineers care about and explain them in plain language:

* ZERO_READ: no import and no export for at least 24 consecutive hours (stuck meter or bypass).
* TAMPER_SUSPECTED: at least 36 hours below 15% of the meter's own 28-day hourly median, while not zero.
* SPIKE: night baseload (00:00 to 05:00) above 1.8 times its 30-day median for 3 or more consecutive days.

An Isolation Forest over daily load-shape features then flags remaining unusual days in the last 30 days.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone

import numpy as np
from numpy.lib.stride_tricks import sliding_window_view
from sklearn.ensemble import IsolationForest

IST = timezone(timedelta(hours=5, minutes=30))
MODEL_NAME = "rules + isolation-forest (daily load shape)"


@dataclass
class Finding:
    start: datetime
    end: datetime
    anomaly_type: str
    severity: str
    score: float
    reasons: list[dict[str, str]] = field(default_factory=list)


def _hourly_grid(readings: list[tuple[datetime, float, float]]):
    """Lays readings on whole IST days: index 0 is 00:00 IST on the first reading's local day.

    Hours without a reading, including the leading and trailing hours of partial days, are NaN, so a day slice such
    as ``imports[d * 24 : d * 24 + 5]`` always covers the same clock hours. Also returns the [first, last) indices
    that readings actually cover, so findings never extend beyond the data.
    """
    ordered = sorted(readings)
    first = ordered[0][0].astimezone(IST)
    start = first.replace(hour=0, minute=0, second=0, microsecond=0)
    last = ordered[-1][0].astimezone(IST)
    covered = int((last - start).total_seconds() // 3600) + 1
    days = -(-covered // 24)
    imports = np.full(days * 24, np.nan)
    exports = np.full(days * 24, np.nan)
    for moment, imported, exported in ordered:
        index = int((moment.astimezone(IST) - start).total_seconds() // 3600)
        imports[index] = imported
        exports[index] = exported
    return start, imports, exports, (int((first - start).total_seconds() // 3600), covered)


def _finite_mean(values: np.ndarray, minimum: int = 1) -> float:
    """Mean of the non-NaN values, or NaN (without numpy's empty-slice RuntimeWarning) if fewer than ``minimum``."""
    finite = values[~np.isnan(values)]
    return float(finite.mean()) if len(finite) >= minimum else float("nan")


def _runs(mask: np.ndarray) -> list[tuple[int, int]]:
    """Returns [start, end) index pairs of consecutive True values."""
    runs, begin = [], None
    for index, value in enumerate(mask):
        if value and begin is None:
            begin = index
        elif not value and begin is not None:
            runs.append((begin, index))
            begin = None
    if begin is not None:
        runs.append((begin, len(mask)))
    return runs


def _zero_reads(start, imports, exports) -> list[Finding]:
    findings = []
    zero = np.nan_to_num(imports, nan=1) == 0
    zero &= np.nan_to_num(exports, nan=1) == 0
    for begin, end in _runs(zero):
        hours = end - begin
        if hours >= 24:
            findings.append(Finding(
                start + timedelta(hours=begin), start + timedelta(hours=end), "ZERO_READ",
                "CRITICAL" if hours >= 48 else "HIGH", min(100.0, 70 + hours / 2),
                [{"code": "FLATLINE_ZERO_READ",
                  "detail": f"No import or export recorded for {hours} consecutive hours"}]))
    return findings


def _expected_by_hour(imports: np.ndarray) -> np.ndarray:
    """Median of the same local hour over the trailing 28 days, excluding the current day; NaN below 7 values."""
    padded = np.vstack([np.full((28, 24), np.nan), imports.reshape(-1, 24)])
    history = np.sort(sliding_window_view(padded, 28, axis=0)[:-1], axis=-1)  # days x hours x 28, NaNs last
    counts = np.count_nonzero(~np.isnan(history), axis=-1, keepdims=True)
    middle = np.concatenate([(counts - 1) // 2, counts // 2], axis=-1)
    medians = np.take_along_axis(history, middle, axis=-1).sum(axis=-1) / 2
    return np.where(counts[..., 0] >= 7, medians, np.nan).ravel()


def _near_zero(start, imports, exports, solar: bool, zero_spans, covered: tuple[int, int]) -> list[Finding]:
    expected_by_hour = _expected_by_hour(imports)
    ratio = np.divide(imports, expected_by_hour, out=np.full(len(imports), np.nan), where=expected_by_hour > 0.05)
    # The window of an hour is the 12 hours before it and the 12 from it on; the first and last 12 hours have none.
    windows = sliding_window_view(ratio, 24)[:-1]
    usable = np.count_nonzero(~np.isnan(windows), axis=1) >= 18
    smoothed = np.full(len(imports), np.nan)
    smoothed[12:-12][usable] = np.nanmean(windows[usable], axis=1)
    low = np.nan_to_num(smoothed, nan=1) < 0.15
    findings = []
    for begin, end in _runs(low):
        begin, end = max(begin - 12, covered[0]), min(end + 12, covered[1])
        if end - begin < 36 or any(begin < e and end > b for b, e in zero_spans):
            continue
        actual = float(np.nansum(imports[begin:end]))
        expected = sum(np.nan_to_num(expected_by_hour[begin:end]).tolist())
        drop = 100 * (1 - actual / expected) if expected else 100
        hours = end - begin
        local = (start + timedelta(hours=begin))
        detail = (f"Sudden {hours}h near-zero draw ({drop:.0f}% below the meter's 28-day hourly median)"
                  f" starting {local:%d %b %H:%M} IST")
        reasons = [{"code": "SUSTAINED_LOW_DRAW", "detail": detail}]
        if solar:
            reasons.append({"code": "CHECK_SOLAR_EXPORT",
                            "detail": "Solar meter: confirm export did not rise to explain the drop"})
        findings.append(Finding(start + timedelta(hours=begin), start + timedelta(hours=end),
                                "TAMPER_SUSPECTED", "CRITICAL" if hours >= 72 else "HIGH",
                                min(100.0, 60 + drop * 0.35), reasons))
    return findings


def _night_baseload(start, imports) -> list[Finding]:
    days = len(imports) // 24
    if days < 21:
        return []
    # A night needs at least 3 of its 5 hours; nights lost to gaps stay NaN and are never flagged.
    night = np.array([_finite_mean(imports[d * 24 : d * 24 + 5], minimum=3) for d in range(days)])
    flags = np.zeros(days, dtype=bool)
    baseline = np.full(days, np.nan)
    for day in range(14, days):
        history = night[max(0, day - 30) : day - 3]
        history = history[~np.isnan(history)]
        if len(history) >= 10:
            baseline[day] = float(np.median(history))
            flags[day] = night[day] > 1.8 * baseline[day] and night[day] - baseline[day] > 0.3
    findings = []
    for begin, end in _runs(flags):
        if end - begin < 3:
            continue
        # Flagged nights always have both a level and a baseline, so these means are never empty.
        reference = _finite_mean(baseline[begin:end])
        level = _finite_mean(night[begin:end])
        jump = 100 * (level - reference) / reference if reference else 0
        findings.append(Finding(
            start + timedelta(days=begin), start + timedelta(days=end), "SPIKE",
            "HIGH" if jump >= 150 else "MEDIUM", min(100.0, 50 + jump / 5),
            [{"code": "NIGHT_BASELOAD_JUMP",
              "detail": f"Nighttime baseload jumped +{jump:.0f}% vs 30-day median for {end - begin} nights"},
             {"code": "LIKELY_CAUSE",
              "detail": "Typical causes: a faulty compressor, a heater left on, or a new always-on load"}]))
    return findings


def _isolation_forest(start, imports, explained: list[Finding]) -> list[Finding]:
    days = len(imports) // 24
    if days < 21:
        return []
    grid = imports.reshape(days, 24)
    # Skipping days with more than 4 missing hours (partial first and last days included) leaves at least one
    # reading in the 5 night hours and 20 in the day, so none of the nan-reductions below sees an empty slice.
    keep = np.flatnonzero(np.count_nonzero(np.isnan(grid), axis=1) <= 4).tolist()
    if len(keep) < 21:
        return []
    totals = np.nansum(grid[keep], axis=1)
    median_total = float(np.median(totals))
    ratios = totals / median_total if median_total else np.ones(len(keep))

    def reportable(day: int, ratio: float) -> bool:
        begin = start + timedelta(days=day)
        return day >= days - 30 and (ratio >= 1.5 or ratio <= 0.5) and not any(
            item.start <= begin < item.end or item.start < begin + timedelta(days=1) <= item.end
            for item in explained)

    # Fitting the forest dominates the run time, so skip it when no day could be reported whatever its score.
    candidates = [position for position, day in enumerate(keep) if reportable(day, ratios[position])]
    if not candidates:
        return []
    matrix = np.asarray([
        [total, _finite_mean(hours[0:5]), float(np.nansum(hours[18:22])) / (total or 1),
         float(np.nanmax(hours)), float(np.nanstd(hours))]
        for total, hours in zip(totals, grid[keep], strict=True)])
    scaled = (matrix - matrix.mean(axis=0)) / (matrix.std(axis=0) + 1e-9)
    model = IsolationForest(n_estimators=200, contamination=0.03, random_state=11).fit(scaled)
    scores = model.decision_function(scaled)
    findings = []
    for position in candidates:
        if scores[position] >= 0:  # predict() labels exactly the negative scores as outliers
            continue
        begin, ratio = start + timedelta(days=keep[position]), ratios[position]
        if ratio >= 1.5:
            kind, detail = "SPIKE", f"Daily consumption {ratio:.1f}x the {len(keep)}-day median"
        else:
            kind, detail = "TAMPER_SUSPECTED", f"Daily consumption {100 * (1 - ratio):.0f}% below the median"
        depth = min(1.0, abs(float(scores[position])) * 4)
        findings.append(Finding(begin, begin + timedelta(days=1), kind, "MEDIUM" if depth < 0.6 else "HIGH",
                                round(50 + 40 * depth, 1),
                                [{"code": "ISOLATION_FOREST_OUTLIER", "detail": detail}]))
    return findings


def detect(readings: list[tuple[datetime, float, float]], solar: bool) -> list[Finding]:
    start, imports, exports, covered = _hourly_grid(readings)
    zero = _zero_reads(start, imports, exports)
    zero_spans = [(int((f.start - start).total_seconds() // 3600), int((f.end - start).total_seconds() // 3600))
                  for f in zero]
    findings = zero + _near_zero(start, imports, exports, solar, zero_spans, covered)
    findings += _night_baseload(start, imports)
    findings += _isolation_forest(start, imports, findings)
    # Day-level findings span whole local days; clip them to the hours the readings actually cover.
    first, last = start + timedelta(hours=covered[0]), start + timedelta(hours=covered[1])
    for finding in findings:
        finding.start, finding.end = max(finding.start, first), min(finding.end, last)
        finding.score = round(float(finding.score), 1)
    return sorted(findings, key=lambda item: item.start)
