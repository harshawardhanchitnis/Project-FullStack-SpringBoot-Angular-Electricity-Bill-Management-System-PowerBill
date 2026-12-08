"""Daily consumption forecasting for the current billing cycle.

Two models are combined:

* an additive Holt-Winters model with weekly seasonality (works from 14 days of history), and
* three quantile HistGradientBoosting models (P10/P50/P90) on calendar and lag features (60+ days).

The gradient-boosted median is blended with Holt-Winters, and both quantile bands are widened so they
always contain the blended median.

The band for the cycle total is calibrated separately. Daily quantiles do not add up to quantiles of a total:
summing every day's P10 assumes all days miss together, and combining days as independent assumes they never do.
On 3,600 synthetic forecasts with known noise the summed band covered the true total 42-97% of the time and the
independent one 12-48%, against a nominal 80%. Instead, the same model is backtested from weekly origins over
the last six months of this meter's history (refitted every eight weeks, so each origin sees only data before
it), and the band is the median total plus or minus 1.2816 times the root-mean-square of the backtest's total
errors. Errors that persist from day to day, and any bias, are therefore measured rather than assumed. That band
covered 78-98%: it errs wide when history is long and steady, because the earlier backtest models had less of it to
learn from. The same backtest gives the reported MAPE over its first 14 days.

The service passes a ModelCache (see model_cache), so the gradient-boosted models of a meter's history are reused
while they stay in the cache and no new or corrected reading has changed the history. The fits are deterministic, so
a forecast is the same with and without the cache.
"""

from __future__ import annotations

import hashlib
import math
from dataclasses import dataclass
from datetime import date, timedelta

import numpy as np
from sklearn.ensemble import HistGradientBoostingRegressor

from app.services.model_cache import ModelCache

QUANTILES = (0.1, 0.5, 0.9)
GBM_SETTINGS = {"max_iter": 150, "learning_rate": 0.06, "max_leaf_nodes": 15, "min_samples_leaf": 8, "random_state": 7}
MIN_GBM_DAYS = 60
SEASON = 7
Z80 = 1.2815516  # standard normal quantile for a central 80% band
BACKTEST_SPACING = 7  # days between backtest origins
BACKTEST_ORIGINS = 26  # weekly origins over about six months
BACKTEST_REFIT = 56  # each backtest model serves origins up to eight weeks after its fit
MIN_BACKTEST_ORIGINS = 8
MAPE_DAYS = 14


@dataclass(frozen=True)
class Band:
    day: date
    p10: float
    p50: float
    p90: float


@dataclass(frozen=True)
class Forecast:
    bands: list[Band]
    trend_pct: float | None
    model: str
    backtest_mape_pct: float | None
    total_p10: float
    total_p50: float
    total_p90: float
    band_origins: int  # backtest origins behind the cycle band; 0 when history was too short and days were summed


def fill_series(points: list[tuple[date, float]]) -> tuple[date, np.ndarray]:
    """Returns a gap-free daily series, linearly interpolating missing days."""
    ordered = sorted(points)
    start, end = ordered[0][0], ordered[-1][0]
    length = (end - start).days + 1
    values = np.full(length, np.nan)
    for day, value in ordered:
        values[(day - start).days] = value
    missing = np.isnan(values)
    if missing.any():
        index = np.arange(length)
        values[missing] = np.interp(index[missing], index[~missing], values[~missing])
    return start, values


def holt_winters(
    y: np.ndarray, horizon: int, alpha: float = 0.3, beta: float = 0.03, gamma: float = 0.25
) -> tuple[np.ndarray, float]:
    """Additive Holt-Winters with a weekly season. Returns the forecast and residual std."""
    m = SEASON
    if len(y) < 2 * m:
        level = float(np.mean(y))
        residual = float(np.std(y)) if len(y) > 1 else 0.0
        return np.full(horizon, level), residual
    level = float(np.mean(y[:m]))
    trend = float((np.mean(y[m : 2 * m]) - np.mean(y[:m])) / m)
    season = list(y[:m] - level)
    fitted = []
    for t, value in enumerate(y):
        s = season[t % m]
        fitted.append(level + trend + s)
        previous_level = level
        level = alpha * (value - s) + (1 - alpha) * (level + trend)
        trend = beta * (level - previous_level) + (1 - beta) * trend
        season[t % m] = gamma * (value - level) + (1 - gamma) * s
    residual = float(np.std(np.asarray(fitted[m:]) - y[m:])) if len(y) > m + 1 else 0.0
    n = len(y)
    forecast = np.array([level + (h + 1) * trend + season[(n + h) % m] for h in range(horizon)])
    return np.maximum(forecast, 0.0), residual


def _features(values: np.ndarray, start: date, index: int) -> list[float]:
    day = start + timedelta(days=index)
    lag1 = values[index - 1]
    lag7 = values[index - 7]
    mean7 = float(np.mean(values[index - 7 : index]))
    mean28 = float(np.mean(values[max(0, index - 28) : index]))
    return [day.weekday(), day.month, day.day, lag1, lag7, mean7, mean28, mean7 - mean28]


def _fit_gbm(
    values: np.ndarray, start: date, quantiles: tuple[float, ...] = QUANTILES
) -> list[HistGradientBoostingRegressor]:
    rows = [_features(values, start, i) for i in range(28, len(values))]
    targets = values[28:]
    models = []
    for quantile in quantiles:
        model = HistGradientBoostingRegressor(loss="quantile", quantile=quantile, **GBM_SETTINGS)
        model.fit(np.asarray(rows), targets)
        models.append(model)
    return models


class _Fitter:
    """Fits the gradient-boosted models of one daily series, through the model cache when there is one."""

    def __init__(self, values: np.ndarray, start: date, cache: ModelCache | None, meter_id: str) -> None:
        self.values, self.start, self.cache = values, start, cache
        # The history's version: a new latest reading changes the last day and length, and a corrected earlier
        # reading changes the digest. The model settings are part of the key too.
        last = start + timedelta(days=len(values) - 1)
        digest = hashlib.blake2b(values.tobytes(), digest_size=16).hexdigest()
        self.version = (meter_id, start, last, len(values), digest, tuple(sorted(GBM_SETTINGS.items())))

    def gbm(self, length: int, quantiles: tuple[float, ...], fit_name: str) -> list[HistGradientBoostingRegressor]:
        """Models fitted on the first `length` days."""

        def fit() -> list[HistGradientBoostingRegressor]:
            return _fit_gbm(self.values[:length], self.start, quantiles)

        if self.cache is None:
            return fit()
        return self.cache.get_or_fit((*self.version, length, quantiles), fit_name, fit)


def _recursive(
    models: list[HistGradientBoostingRegressor], values: np.ndarray, start: date, horizon: int
) -> np.ndarray:
    """Predicts day by day, feeding the median back in as the lag for later days."""
    path = list(values)
    output = np.zeros((horizon, 3))
    for step in range(horizon):
        index = len(path)
        row = np.asarray([_features(np.asarray(path), start, index)])
        predictions = [float(model.predict(row)[0]) for model in models]
        output[step] = predictions
        path.append(max(predictions[1], 0.0))
    return output


def _predict(values: np.ndarray, start: date, horizon: int, fitter: _Fitter) -> tuple[np.ndarray, str]:
    hw, residual = holt_winters(values, horizon)
    if len(values) < MIN_GBM_DAYS:
        widths = np.array([1.2816 * residual * math.sqrt(1 + h / 7) for h in range(horizon)])
        bands = np.column_stack([np.maximum(hw - widths, 0), hw, hw + widths])
        return bands, "holt-winters (weekly)"
    gbm = _recursive(fitter.gbm(len(values), QUANTILES, "live"), values, start, horizon)
    median = 0.6 * gbm[:, 1] + 0.4 * hw
    low = np.minimum(gbm[:, 0], median)
    high = np.maximum(gbm[:, 2], median)
    return np.column_stack([np.maximum(low, 0), np.maximum(median, 0), high]), (
        "quantile hist-gradient-boosting + holt-winters"
    )


def _backtest(values: np.ndarray, start: date, length: int, fitter: _Fitter) -> tuple[np.ndarray, np.ndarray]:
    """Actual values and errors (actual minus median) of the live model setup from earlier origins.

    Both arrays have one row per origin and `length` columns.

    Origins are a week apart over about six months. One median model is fitted per eight-week group, on data
    before the group's first origin, and the paths of the whole group are predicted together, so the backtest
    costs a few fits rather than one per origin.
    """
    n = len(values)
    gbm = n >= MIN_GBM_DAYS
    earliest = MIN_GBM_DAYS if gbm else 2 * SEASON
    cuts = sorted(c for c in (n - length - BACKTEST_SPACING * k for k in range(BACKTEST_ORIGINS)) if c >= earliest)
    actuals, errors = [], []
    index = 0
    while index < len(cuts):
        group = [c for c in cuts[index:] if c < cuts[index] + BACKTEST_REFIT]
        index += len(group)
        boosted = np.zeros((len(group), length))
        if gbm:
            model = fitter.gbm(group[0], (0.5,), "backtest")[0]
            paths = [np.concatenate([values[:c], np.zeros(length)]) for c in group]
            for step in range(length):
                rows = np.asarray([_features(path, start, c + step) for path, c in zip(paths, group, strict=True)])
                predicted = model.predict(rows)
                boosted[:, step] = predicted
                for path, c, value in zip(paths, group, predicted, strict=True):
                    path[c + step] = max(value, 0.0)
        for row, cut in enumerate(group):
            hw, _ = holt_winters(values[:cut], length)
            median = np.maximum(0.6 * boosted[row] + 0.4 * hw, 0) if gbm else hw
            actuals.append(values[cut : cut + length])
            errors.append(values[cut : cut + length] - median)
    return np.asarray(actuals).reshape(-1, length), np.asarray(errors).reshape(-1, length)


def forecast(
    history: list[tuple[date, float]],
    as_of: date,
    cycle_end: date,
    cache: ModelCache | None = None,
    meter_id: str = "",
) -> Forecast:
    start, values = fill_series(history)
    fitter = _Fitter(values, start, cache, meter_id)
    last = start + timedelta(days=len(values) - 1)
    # Days between the last observation and as_of are forecast too, then discarded.
    gap = max((as_of - last).days - 1, 0)
    horizon = (cycle_end - as_of).days
    bands, model = _predict(values, start, gap + horizon, fitter)
    bands = bands[gap:]
    output = [
        Band(as_of + timedelta(days=i), round(b[0], 4), round(b[1], 4), round(b[2], 4))
        for i, b in enumerate(bands)
    ]

    trend = None
    if len(values) >= 35:
        recent = float(np.mean(values[-7:]))
        baseline = float(np.mean(values[-35:-7]))
        if baseline > 0:
            trend = round((recent - baseline) / baseline * 100, 1)

    # The backtest covers the gap days as well, so its errors line up with the forecast days that are kept.
    actuals, errors = _backtest(values, start, gap + max(horizon, MAPE_DAYS), fitter)
    median_total = float(sum(band.p50 for band in output))
    if len(errors) >= MIN_BACKTEST_ORIGINS:
        totals = errors[:, gap : gap + horizon].sum(axis=1)
        half = Z80 * float(np.sqrt(np.mean(totals**2)))
        total_p10, total_p90, origins = max(median_total - half, 0.0), median_total + half, len(errors)
    else:
        # Too little history to calibrate: adding the daily quantiles errs on the wide side unless the
        # day-to-day errors are strongly persistent.
        total_p10 = float(sum(band.p10 for band in output))
        total_p90 = float(sum(band.p90 for band in output))
        origins = 0

    mape = None
    if len(values) >= 42 and len(errors):
        actual, missed = actuals[:, :MAPE_DAYS], errors[:, :MAPE_DAYS]
        mask = actual > 0.05
        if mask.any():
            mape = round(float(np.mean(np.abs(missed[mask]) / actual[mask]) * 100), 2)
    return Forecast(
        output, trend, model, mape, round(total_p10, 2), round(median_total, 2), round(total_p90, 2), origins
    )
