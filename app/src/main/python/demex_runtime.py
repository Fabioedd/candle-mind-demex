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
    first_index = len(candles) - maximum_samples - 1
    wins = losses = 0
    for index in range(first_index, len(candles) - 1):
        result = namespace["analyze"](candles[:index + 1])
        if not isinstance(result, dict):
            raise TypeError("analyze(candles) precisa retornar um dicionário.")
        signal = str(result.get("signal", "NONE")).upper()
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
