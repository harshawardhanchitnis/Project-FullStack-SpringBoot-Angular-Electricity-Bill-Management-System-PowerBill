from pathlib import Path

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_prefix="GRIDIQ_ML_")

    service_name: str = "gridiq-ml"
    api_key: str = ""
    api_key_file: Path = Path("/run/gridiq/ml/ml-api-key")
    # The LLM that may rephrase Energy Explainer answers: deterministic (none), ollama, openai or gemini.
    copilot_provider: str = "deterministic"
    llm_api_key: str = ""
    ollama_url: str = "http://ollama:11434"
    ollama_model: str = "llama3.2:3b"
    openai_model: str = "gpt-4o-mini"
    gemini_model: str = "gemini-2.0-flash"
    llm_timeout_seconds: float = 20.0
    # Fitted forecast model sets kept per worker; a forecast uses one live set and up to four backtest models,
    # about 2 MB in all for a year of history, so 128 holds about 25 meters in about 50 MB. 0 turns the cache off.
    forecast_cache_size: int = 128

    def resolved_api_key(self) -> str:
        if self.api_key:
            return self.api_key
        try:
            return self.api_key_file.read_text(encoding="utf-8").strip()
        except OSError:
            return ""
