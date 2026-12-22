"""Deterministic expense & itemized grocery split pipeline (no LLM anywhere).

Collectors (wacli, Gmail, helium-pilot) -> pure parsers -> SQLite pending queue -> pro-rata split ->
Splitwise REST + Cashew App Links. See service.ExpenseService for the orchestration.
"""
from .service import ALL_SOURCES, ExpenseService  # noqa: F401
