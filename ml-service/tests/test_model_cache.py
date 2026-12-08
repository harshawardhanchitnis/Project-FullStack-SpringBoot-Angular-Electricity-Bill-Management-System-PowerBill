import threading
import time
from datetime import date, timedelta

import numpy as np
import pytest
from prometheus_client import REGISTRY

from app.services import forecaster
from app.services.model_cache import ModelCache

HITS = "gridiq_ml_forecast_fit_cache_hits_total"
MISSES = "gridiq_ml_forecast_fit_cache_misses_total"
FITS = "gridiq_ml_forecast_fit_seconds_count"


def _series(days: int, seed: int = 5):
    rng = np.random.default_rng(seed)
    calendar = [date(2025, 10, 1) + timedelta(days=i) for i in range(days)]
    return [(day, 22 + (3.0 if day.weekday() >= 5 else 0.0) + rng.normal(0, 1.0)) for day in calendar]


def _payload(history, as_of: date, horizon: int = 12):
    return {"meterId": "m-cache", "asOf": as_of.isoformat(), "cycleEnd": (as_of + timedelta(days=horizon)).isoformat(),
            "history": [{"day": d.isoformat(), "importKwh": round(v, 3)} for d, v in history]}


def _metric(name: str, fit: str) -> float:
    return REGISTRY.get_sample_value(name, {"fit": fit}) or 0.0


def _metrics() -> dict[str, float]:
    return {f"{name}:{fit}": _metric(name, fit) for name in (HITS, MISSES, FITS) for fit in ("live", "backtest")}


def _moved(before: dict[str, float]) -> dict[str, float]:
    return {key: value - before[key] for key, value in _metrics().items() if value != before[key]}


@pytest.fixture
def fits(monkeypatch):
    """Records the history length and quantiles of every gradient-boosting fit."""
    calls = []
    original = forecaster._fit_gbm

    def counting(values, start, quantiles=forecaster.QUANTILES):
        calls.append((len(values), quantiles))
        return original(values, start, quantiles)

    monkeypatch.setattr(forecaster, "_fit_gbm", counting)
    return calls


@pytest.fixture
def models(client):
    previous = client.app.state.forecast_models
    client.app.state.forecast_models = ModelCache(16)
    yield client.app.state.forecast_models
    client.app.state.forecast_models = previous


def test_a_repeat_request_reuses_the_fitted_models(client, models, fits):
    history = _series(120)
    as_of = history[-1][0] + timedelta(days=1)
    before = _metrics()
    first = client.post("/ml/v1/forecast", json=_payload(history, as_of))
    assert first.status_code == 200
    # The live quantile set and one backtest group.
    assert [quantiles for _, quantiles in fits] == [forecaster.QUANTILES, (0.5,)]
    assert len(models) == 2
    assert _moved(before) == {f"{MISSES}:live": 1, f"{MISSES}:backtest": 1, f"{FITS}:live": 1, f"{FITS}:backtest": 1}

    before = _metrics()
    second = client.post("/ml/v1/forecast", json=_payload(history, as_of))
    assert second.json() == first.json()
    assert len(fits) == 2
    assert _moved(before) == {f"{HITS}:live": 1, f"{HITS}:backtest": 1}

    exposed = client.get("/metrics").text
    for line in (f'{HITS}{{fit="live"}}', f'{MISSES}{{fit="backtest"}}', 'gridiq_ml_forecast_fit_seconds_bucket{'):
        assert line in exposed


def test_a_new_or_corrected_reading_refits_and_another_horizon_reuses_the_live_models(client, models, fits):
    history = _series(121)
    as_of = history[-2][0] + timedelta(days=1)
    assert client.post("/ml/v1/forecast", json=_payload(history[:-1], as_of)).status_code == 200
    assert len(fits) == 2

    # A new latest reading is a new version of the history.
    newer = _payload(history, as_of + timedelta(days=1))
    assert client.post("/ml/v1/forecast", json=newer).status_code == 200
    assert [length for length, _ in fits[2:]] == [121, 65]

    # So is a corrected earlier reading, although the latest reading day is unchanged.
    corrected = _payload(history, as_of + timedelta(days=1))
    corrected["history"][50]["importKwh"] += 4
    assert client.post("/ml/v1/forecast", json=corrected).status_code == 200
    assert len(fits) == 6

    # Another horizon moves the backtest origins, but the live models are the same.
    before = _metrics()
    longer = _payload(history, as_of + timedelta(days=1), horizon=30)
    assert client.post("/ml/v1/forecast", json=longer).status_code == 200
    assert [quantiles for _, quantiles in fits[6:]] == [(0.5,)]
    assert _moved(before) == {f"{HITS}:live": 1, f"{MISSES}:backtest": 1, f"{FITS}:backtest": 1}


def test_the_cache_does_not_change_the_forecast():
    history = _series(200)
    as_of = history[-1][0] + timedelta(days=1)
    cycle_end = as_of + timedelta(days=20)
    cache = ModelCache(8)
    plain = forecaster.forecast(history, as_of, cycle_end)
    fitted = forecaster.forecast(history, as_of, cycle_end, cache, "m-1")
    reused = forecaster.forecast(history, as_of, cycle_end, cache, "m-1")
    assert len(cache) == 4  # the live set and three backtest groups
    assert plain == fitted == reused


def _fit(name: str, calls: list[str]):
    def fit() -> str:
        calls.append(name)
        return name

    return fit


def test_the_cache_evicts_the_least_recently_used_models_beyond_its_bound():
    cache, calls = ModelCache(2), []
    for key in ("a", "b", "a", "c"):
        assert cache.get_or_fit(key, "unit", _fit(key, calls)) == key
    # "a" was used after "b", so "b" made way for "c".
    assert len(cache) == 2 and "a" in cache and "c" in cache and "b" not in cache
    cache.get_or_fit("b", "unit", _fit("b", calls))
    assert calls == ["a", "b", "c", "b"]

    off, calls = ModelCache(0), []
    for _ in range(2):
        off.get_or_fit("a", "unit", _fit("a", calls))
    assert calls == ["a", "a"] and len(off) == 0


def test_concurrent_requests_for_the_same_models_fit_once():
    cache, calls, results = ModelCache(4), [], []
    started, release = threading.Event(), threading.Event()

    def slow_fit() -> str:
        calls.append("fit")
        started.set()
        release.wait(5)
        return "models"

    threads = [threading.Thread(target=lambda: results.append(cache.get_or_fit("k", "unit", slow_fit)))
               for _ in range(3)]
    threads[0].start()
    assert started.wait(5)
    for thread in threads[1:]:
        thread.start()
    time.sleep(0.2)  # the other two now wait for the first one's fit
    release.set()
    for thread in threads:
        thread.join(5)
    assert results == ["models"] * 3
    assert calls == ["fit"]


def test_a_failed_fit_is_not_cached():
    cache = ModelCache(4)

    def broken() -> str:
        raise ValueError("no fit")

    with pytest.raises(ValueError):
        cache.get_or_fit("k", "unit", broken)
    assert cache.get_or_fit("k", "unit", lambda: "models") == "models"
