"""Python runtime bridge for DEMEX user strategies.

Required API:
    NAME = "My strategy"  # optional
    def analyze(candles):
        return {"signal": "CALL" | "PUT" | "NONE",
                "confidence": 0..100, "reason": "..."}

Optional dynamic panel:
    def panel(candles):
        return {"name": "...", "indicators": [...], "rules": [...], "status": "..."}
"""
import builtins
import functools
import json
import math
import statistics

# Ranking state is owned by this Python runtime, partitioned by M5 candle cycle.
_RANKING_BY_CYCLE = {}

_ALLOWED_IMPORTS = {
    "math", "statistics", "collections", "itertools", "functools",
    "datetime", "decimal", "fractions", "re", "operator", "bisect", "heapq", "typing",
}


def _safe_import(name, globals=None, locals=None, fromlist=(), level=0):
    if level != 0 or name.split(".")[0] not in _ALLOWED_IMPORTS:
        raise ImportError("Importação não permitida no ambiente de estratégias: " + name)
    return builtins.__import__(name, globals, locals, fromlist, level)


_SAFE_BUILTINS = {
    "abs": abs, "all": all, "any": any, "bool": bool, "dict": dict,
    "enumerate": enumerate, "filter": filter, "float": float, "int": int,
    "len": len, "list": list, "map": map, "max": max, "min": min,
    "range": range, "reversed": reversed, "round": round, "set": set,
    "sorted": sorted, "str": str, "sum": sum, "tuple": tuple, "zip": zip,
    "Exception": Exception, "ValueError": ValueError, "TypeError": TypeError,
    "RuntimeError": RuntimeError, "print": print, "isinstance": isinstance,
    "callable": callable, "hasattr": hasattr, "getattr": getattr,
    "iter": iter, "next": next, "divmod": divmod, "pow": pow, "format": format,
    "__import__": _safe_import,
    "object": object, "type": type, "__build_class__": builtins.__build_class__, "property": property, "staticmethod": staticmethod,
    "classmethod": classmethod, "super": super,
}


@functools.lru_cache(maxsize=8)
def _compile_strategy(source):
    return compile(source, "<demex-python-strategy>", "exec")


def _load_strategy(source):
    if not isinstance(source, str) or not source.strip():
        raise ValueError("O script Python está vazio.")
    namespace = {
        "__builtins__": _SAFE_BUILTINS,
        "__name__": "__demex_strategy__",
        "math": math,
        "statistics": statistics,
    }
    exec(_compile_strategy(source), namespace, namespace)
    analyze = namespace.get("analyze")
    if not callable(analyze):
        demex = namespace.get("DEMEX")
        if isinstance(demex, type):
            try:
                demex = demex()
            except Exception:
                pass
        if isinstance(demex, dict):
            analyze = demex.get("analyze")
        elif demex is not None:
            analyze = getattr(demex, "analyze", None)
    if not callable(analyze):
        named = [
            value for name, value in namespace.items()
            if name.startswith("DEMEX_") and callable(value)
        ]
        if len(named) == 1:
            analyze = named[0]
    if not callable(analyze):
        raise ValueError(
            "O script precisa declarar def analyze(candles), "
            "DEMEX.analyze(candles) ou uma única função DEMEX_NOME(candles)."
        )
    namespace["analyze"] = analyze
    return namespace


def validate_strategy(source):
    _load_strategy(source)
    return True


def execute_strategy(source, candles_json):
    candles = json.loads(candles_json)
    if not isinstance(candles, list) or not candles:
        raise ValueError("A lista de candles está vazia ou inválida.")
    namespace = _load_strategy(source)
    result = namespace["analyze"](candles)
    if not isinstance(result, dict):
        raise TypeError("analyze(candles) precisa retornar um dicionário.")
    signal = str(result.get("signal", "NONE")).upper()
    if signal not in ("CALL", "PUT", "NONE", "BUY", "SELL", "COMPRA", "VENDA"):
        signal = "NONE"
    normalized = {
        "signal": signal,
        "confidence": int(result.get("confidence", 70)),
        "reason": str(result.get("reason", "Sinal calculado pelo script Python.")),
    }
    panel = result.get("panel")
    panel_function = namespace.get("panel")
    if callable(panel_function):
        try:
            panel = panel_function(candles)
        except Exception:
            panel = None
    if not isinstance(panel, dict):
        panel = namespace.get("metadata") if isinstance(namespace.get("metadata"), dict) else None
    if panel is not None:
        panel = json.loads(json.dumps(panel, allow_nan=False))
    name = str(namespace.get("NAME") or namespace.get("VERSION") or "Script Python")
    return json.dumps(
        {"result": normalized, "panel": panel, "name": name},
        allow_nan=False,
        separators=(",", ":"),
    )


def backtest_strategy(source, candles_json, target, minimum_trades=10, maximum_samples=109):
    """Run the complete historical replay in one Python bridge call."""
    candles = json.loads(candles_json)
    maximum_samples = int(maximum_samples)
    minimum_trades = int(minimum_trades)
    if len(candles) < 100 + maximum_samples + 1:
        return json.dumps({"insufficient": True, "wins": 0, "losses": 0, "trades": 0})
    namespace = _load_strategy(source)
    # Backtest the same signal source used by pre-signal detection when the
    # user's single strategy explicitly provides pre_signal(candles).
    signal_function = namespace.get("pre_signal")
    if not callable(signal_function):
        signal_function = namespace["analyze"]
    first_index = len(candles) - maximum_samples - 1
    wins = losses = 0
    for index in range(first_index, len(candles) - 1):
        result = signal_function(candles[:index + 1])
        if not isinstance(result, dict):
            raise TypeError("analyze(candles) precisa retornar um dicionário.")
        signal = str(result.get("presignal", result.get("pre_signal", result.get("signal", "NONE")))).upper()
        signal = {"BUY": "CALL", "COMPRA": "CALL", "SELL": "PUT", "VENDA": "PUT"}.get(signal, signal)
        if signal != target:
            continue
        expiry = candles[index + 1]
        won = expiry["close"] > expiry["open"] if target == "CALL" else expiry["close"] < expiry["open"]
        if won:
            wins += 1
        else:
            losses += 1
    trades = wins + losses
    return json.dumps({
        "insufficient": trades < minimum_trades,
        "wins": wins,
        "losses": losses,
        "trades": trades,
        "accuracy": (wins * 100.0 / trades) if trades else 0.0,
    }, separators=(",", ":"))


def detect_pre_signal(source, candles_json):
    """Detect an early candidate using the user's Python strategy rules only.

    Preferred contract: the strategy may implement pre_signal(candles).
    Backward compatibility: if it does not, probe analyze() at nearby closes;
    every direction still comes from the selected strategy's own analyze().
    """
    candles = json.loads(candles_json)
    if not isinstance(candles, list) or len(candles) < 3:
        return json.dumps({"found": False, "reason": "Histórico insuficiente para procurar pré-sinal."})
    namespace = _load_strategy(source)
    name = str(namespace.get("NAME") or namespace.get("VERSION") or "Script Python")

    def normalize(result):
        if not isinstance(result, dict):
            raise TypeError("A análise Python precisa retornar um dicionário.")
        signal = str(result.get("presignal", result.get("pre_signal", result.get("signal", "NONE")))).upper()
        signal = {"BUY": "CALL", "COMPRA": "CALL", "SELL": "PUT", "VENDA": "PUT"}.get(signal, signal)
        if signal not in ("CALL", "PUT"):
            return None
        return {
            "signal": signal,
            "confidence": int(result.get("confidence", 70)),
            "reason": str(result.get("reason", "Pré-sinal identificado pelas regras do script Python.")),
        }

    def panel_data(result):
        panel = result.get("panel") if isinstance(result, dict) else None
        panel_function = namespace.get("panel")
        if callable(panel_function):
            try:
                panel = panel_function(candles)
            except Exception:
                pass
        if not isinstance(panel, dict):
            panel = namespace.get("metadata") if isinstance(namespace.get("metadata"), dict) else None
        return panel

    pre_signal_fn = namespace.get("pre_signal")
    if callable(pre_signal_fn):
        raw_decision = pre_signal_fn(candles)
        decision = normalize(raw_decision)
        if decision is None:
            return json.dumps({"found": False, "reason": "O próprio script Python informou que não há pré-sinal."})
        return json.dumps({"found": True, "result": decision, "name": name, "method": "pre_signal", "panel": panel_data(raw_decision)})

    raw_actual = namespace["analyze"](candles)
    actual = normalize(raw_actual)
    if actual is not None:
        return json.dumps({"found": True, "result": actual, "name": name, "method": "analyze", "panel": panel_data(raw_actual)})

    current = candles[-1]
    close = float(current.get("close", 0.0))
    if not math.isfinite(close) or close <= 0:
        return json.dumps({"found": False, "reason": "Preço da vela atual inválido."})
    ranges = []
    for candle in candles[-21:-1]:
        try:
            value = float(candle["high"]) - float(candle["low"])
            if math.isfinite(value) and value > 0:
                ranges.append(value)
        except (KeyError, TypeError, ValueError):
            continue
    if not ranges:
        return json.dumps({"found": False, "reason": "Não há faixa histórica suficiente para antecipar o gatilho."})
    average_range = sum(ranges) / len(ranges)
    max_distance = average_range * 0.20
    candidates = []
    for step in (-2, -1, 1, 2):
        simulated_close = close + max_distance * step / 2.0
        if not math.isfinite(simulated_close) or simulated_close <= 0:
            continue
        simulated = [dict(item) for item in candles]
        active = dict(current)
        active["close"] = simulated_close
        active["high"] = max(float(current["high"]), float(current["open"]), simulated_close)
        active["low"] = min(float(current["low"]), float(current["open"]), simulated_close)
        simulated[-1] = active
        decision = normalize(namespace["analyze"](simulated))
        if decision is not None:
            candidates.append((abs(simulated_close - close), decision))
    if not candidates:
        return json.dumps({"found": False, "reason": "As regras do script não indicaram gatilho próximo."})
    distance, decision = min(candidates, key=lambda item: item[0])
    decision["reason"] = (
        "Pré-sinal antecipado pelas regras do script Python; gatilho alcançável a "
        + format(distance / average_range * 100.0, ".1f")
        + "% da faixa média da vela. " + decision["reason"]
    )
    return json.dumps({"found": True, "result": decision, "name": name, "method": "strategy_probe", "panel": panel_data(decision)})


def clear_ranking(cycle):
    _RANKING_BY_CYCLE.pop(str(cycle), None)
    return True


def record_backtest_result(cycle, asset, direction, accuracy, trades, wins, losses):
    cycle = str(cycle)
    key = str(asset) + "|" + str(direction).upper()
    item = {
        "asset": str(asset),
        "direction": str(direction).upper(),
        "accuracy": float(accuracy),
        "trades": int(trades),
        "wins": int(wins),
        "losses": int(losses),
    }
    _RANKING_BY_CYCLE.setdefault(cycle, {})[key] = item
    return get_top_candidates(cycle, 5)


def get_top_candidates(cycle, limit=5):
    values = list(_RANKING_BY_CYCLE.get(str(cycle), {}).values())
    values.sort(key=lambda item: (item["accuracy"], item["trades"]), reverse=True)
    return json.dumps(values[:max(1, min(int(limit), 5))], separators=(",", ":"))
