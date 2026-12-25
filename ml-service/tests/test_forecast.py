from datetime import date, timedelta

import numpy as np

from app.services import forecaster


def _series(days: int, seed: int = 5):
    rng = np.random.default_rng(seed)
    start = date(2025, 10, 1)
    points = []
    for index in range(days):
        day = start + timedelta(days=index)
        seasonal = 4 * np.sin(2 * np.pi * index / 365)
        weekly = 3.0 if day.weekday() >= 5 else 0.0
        points.append((day, 22 + seasonal + weekly + rng.normal(0, 1.0)))
    return points


def test_forecast_tracks_a_seasonal_benchmark_within_15_percent_mape():
    history = _series(400)
    as_of = history[-1][0] + timedelta(days=1)
    result = forecaster.forecast(history, as_of, as_of + timedelta(days=20))
    assert result.backtest_mape_pct is not None
    assert result.backtest_mape_pct < 15
    assert "gradient-boosting" in result.model
    assert len(result.bands) == 20
    assert all(b.p10 <= b.p50 <= b.p90 for b in result.bands)


def _persistent(days: int, seed: int, phi: float, sigma: float):
    """Seasonal consumption whose daily noise is AR(1): warm or cold spells carry over from day to day."""
    rng = np.random.default_rng(seed)
    start = date(2024, 10, 1)
    noise, points = 0.0, []
    for index in range(days):
        day = start + timedelta(days=index)
        noise = phi * noise + rng.normal(0, sigma)
        weekly = 3.0 if day.weekday() >= 5 else 0.0
        points.append((day, 22 + 4 * np.sin(2 * np.pi * index / 365) + weekly + noise))
    return points


def test_the_cycle_band_is_not_too_narrow_for_persistent_errors():
    # Daily errors that persist (phi = 0.6) are what break both simple rules: on this series the old band, days
    # combined as independent, covered 26% and summed daily quantiles 91%. The backtest-calibrated band is
    # checked against the true 20-day totals from 18 origins, eight days apart, that the model has not seen. Each
    # origin costs seven model fits, and closer ones mostly repeat each other's days.
    series = _persistent(560, seed=12, phi=0.6, sigma=1.2)
    horizon, hits, widths, origins = 20, 0, [], range(400, 540, 8)
    for origin in origins:
        as_of = series[origin][0]
        result = forecaster.forecast(series[:origin], as_of, as_of + timedelta(days=horizon))
        actual = sum(value for _, value in series[origin : origin + horizon])
        hits += result.total_p10 <= actual <= result.total_p90
        widths.append((result.total_p90 - result.total_p10) / result.total_p50)
        assert result.band_origins == forecaster.BACKTEST_ORIGINS
        # The median is the plain sum of the daily medians; only the band is calibrated.
        assert result.total_p50 == round(sum(band.p50 for band in result.bands), 2)
        assert result.total_p10 <= result.total_p50 <= result.total_p90
    coverage = hits / len(origins)
    assert coverage >= 0.75, coverage
    # Wide enough must not mean uselessly wide.
    assert np.mean(widths) < 0.25, np.mean(widths)


def test_short_histories_add_the_daily_quantiles_for_the_cycle_band():
    history = _series(30)
    as_of = history[-1][0] + timedelta(days=1)
    result = forecaster.forecast(history, as_of, as_of + timedelta(days=10))
    assert result.band_origins == 0
    assert result.total_p10 == round(sum(band.p10 for band in result.bands), 2)
    assert result.total_p90 == round(sum(band.p90 for band in result.bands), 2)


def test_short_histories_fall_back_to_holt_winters():
    history = _series(21)
    as_of = history[-1][0] + timedelta(days=1)
    result = forecaster.forecast(history, as_of, as_of + timedelta(days=10))
    assert result.model.startswith("holt-winters")
    assert all(b.p50 >= 0 for b in result.bands)


def test_the_forecast_endpoint_returns_ordered_bands(client):
    history = _series(120)
    as_of = history[-1][0] + timedelta(days=1)
    response = client.post("/ml/v1/forecast", json={
        "meterId": "m-1", "asOf": as_of.isoformat(), "cycleEnd": (as_of + timedelta(days=12)).isoformat(),
        "history": [{"day": d.isoformat(), "importKwh": round(v, 3)} for d, v in history]})
    assert response.status_code == 200
    body = response.json()
    assert body["horizonDays"] == 12
    assert body["predictedKwhP10"] <= body["predictedKwhP50"] <= body["predictedKwhP90"]
    assert isinstance(body["bandBacktestOrigins"], int)


def test_the_forecast_rejects_invalid_horizons(client):
    response = client.post("/ml/v1/forecast", json={
        "meterId": "m-1", "asOf": "2026-11-20", "cycleEnd": "2026-11-10",
        "history": [{"day": f"2026-11-{d:02d}", "importKwh": 10} for d in range(1, 15)]})
    assert response.status_code == 422


def _request(as_of: date, days_before: int, days_after: int = 7):
    days = [as_of - timedelta(days=d) for d in range(days_before, 0, -1)]
    days += [as_of + timedelta(days=d) for d in range(days_after)]
    return {"meterId": "m-1", "asOf": as_of.isoformat(), "cycleEnd": (as_of + timedelta(days=10)).isoformat(),
            "history": [{"day": d.isoformat(), "importKwh": 12.5} for d in days]}


def test_the_forecast_needs_a_week_of_history_before_as_of(client):
    as_of = date(2026, 11, 20)
    for days_before in (0, 6):
        response = client.post("/ml/v1/forecast", json=_request(as_of, days_before))
        assert response.status_code == 422
        assert "7 days of history before asOf" in response.json()["detail"]
    assert client.post("/ml/v1/forecast", json=_request(as_of, 7)).status_code == 200
