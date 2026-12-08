"""A bounded, thread-safe cache of fitted forecasting models.

Fitting is most of a forecast's cost: the three quantile models on the full history, and one median model per
eight-week group of backtest origins. The forecaster keys each fit on the meter, the version of its history (first
and latest reading day, number of days and a digest of the daily values), the history prefix the model was fitted
on, the quantiles and the model settings. A repeat request for the same meter and data therefore fits nothing, and
a request for another horizon reuses the live models and refits only the backtest.

The Core API already caches each meter's forecast per day for 20 minutes (ForecastService). This cache sits below
that one and serves the requests that miss it: other horizons, other Core API instances and restarts of the Core
API. Each uvicorn worker process keeps its own cache.

Entries are evicted least recently used first. Concurrent requests for the same fit share one fit: the first
fits, the others wait for its result.
"""

from __future__ import annotations

import threading
from collections import OrderedDict
from collections.abc import Callable, Hashable
from concurrent.futures import Future
from typing import Any

from prometheus_client import Counter, Histogram

FIT_SECONDS = Histogram(
    "gridiq_ml_forecast_fit_seconds",
    "Time spent fitting forecast models; fit is live (three quantile models) or backtest (one median model).",
    ["fit"],
    buckets=(0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 4.0, 8.0, 16.0),
)
CACHE_HITS = Counter(
    "gridiq_ml_forecast_fit_cache_hits",
    "Forecast model fits served from the cache, including fits shared with a concurrent request.",
    ["fit"],
)
CACHE_MISSES = Counter("gridiq_ml_forecast_fit_cache_misses", "Forecast model fits that had to be computed.", ["fit"])


class ModelCache:
    """Least-recently-used fitted models, at most `max_entries` of them; 0 turns caching off."""

    def __init__(self, max_entries: int) -> None:
        self.max_entries = max_entries
        self._lock = threading.Lock()
        self._entries: OrderedDict[Hashable, Any] = OrderedDict()
        self._fitting: dict[Hashable, Future[Any]] = {}

    def __len__(self) -> int:
        with self._lock:
            return len(self._entries)

    def __contains__(self, key: Hashable) -> bool:
        with self._lock:
            return key in self._entries

    def get_or_fit[T](self, key: Hashable, fit_name: str, fit: Callable[[], T]) -> T:
        """Returns the cached models for `key`, or fits them once with `fit` and keeps them."""
        with self._lock:
            if key in self._entries:
                self._entries.move_to_end(key)
                CACHE_HITS.labels(fit_name).inc()
                return self._entries[key]
            running = self._fitting.get(key)
            owner = running is None
            if running is None:
                running = self._fitting[key] = Future()
        if not owner:
            value = running.result()
            CACHE_HITS.labels(fit_name).inc()
            return value

        CACHE_MISSES.labels(fit_name).inc()
        try:
            with FIT_SECONDS.labels(fit_name).time():
                value = fit()
        except BaseException as error:
            with self._lock:
                del self._fitting[key]
            running.set_exception(error)
            raise
        with self._lock:
            del self._fitting[key]
            if self.max_entries > 0:
                self._entries[key] = value
                while len(self._entries) > self.max_entries:
                    self._entries.popitem(last=False)
        running.set_result(value)
        return value
