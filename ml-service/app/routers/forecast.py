from fastapi import APIRouter, HTTPException, Request

from app.schemas import DailyBand, ForecastRequest, ForecastResponse
from app.services import forecaster

router = APIRouter(prefix="/ml/v1", tags=["forecast"])
MIN_HISTORY_DAYS = 7


@router.post("/forecast")
def forecast(body: ForecastRequest, request: Request) -> ForecastResponse:
    history = [(point.day, point.importKwh) for point in body.history if point.day < body.asOf]
    days = len({day for day, _ in history})
    if days < MIN_HISTORY_DAYS:
        raise HTTPException(status_code=422, detail=(
            f"At least {MIN_HISTORY_DAYS} days of history before asOf are required; {days} provided."))
    # Fitted models are reused while the meter's history is unchanged (see services/model_cache).
    result = forecaster.forecast(history, body.asOf, body.cycleEnd, request.app.state.forecast_models, body.meterId)
    return ForecastResponse(
        meterId=body.meterId,
        horizonDays=len(result.bands),
        # The cycle band is calibrated on backtests, not added up from the daily quantiles (see forecaster).
        predictedKwhP10=result.total_p10,
        predictedKwhP50=result.total_p50,
        predictedKwhP90=result.total_p90,
        bandBacktestOrigins=result.band_origins,
        daily=[DailyBand(day=b.day, p10=b.p10, p50=b.p50, p90=b.p90) for b in result.bands],
        trendPct=result.trend_pct,
        model=result.model,
        backtestMapePct=result.backtest_mape_pct,
    )
