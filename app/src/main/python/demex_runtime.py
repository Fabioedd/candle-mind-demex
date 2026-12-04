"""Small Python runtime bridge for DEMEX user strategies.

Required strategy API:
    NAME = "My strategy"  # optional
    def analyze(candles):
        # candles is a chronological list of dictionaries with
        # open, high, low, close, timestamp and volume.
        return {"signal": "CALL" | "PUT" | "NONE",
                "confidence": 0..100, "reason": "..."}
Optional panel API:
    def panel(candles):
        return {"name": "...", "indicators": [...], "rules": [...], "status": "..."}
"""
import builtins
import functools
import json
import math
import statistics


_ALLOWED_IMPORTS = {"math", "statistics"}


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
    "RuntimeError": RuntimeError, "print": print, "isinstance": isinstance, "callable": callable,\n    "iter": iter, "next": next, "divmod": divmod, "pow": pow, "format": format,\n    "__import__": _safe_import,
    "object": object, "property": property, "staticmethod": staticmethod,
    "classmethod": classmethod, "super": super,
}


@functools.lru_cache(maxsize=8)
def _compile_strategy(source):
    return compile(source, "<demex-python-strategy>", "exec")


def execute_strategy(source, candles_json):
    candles = json.loads(candles_json)
    if not isinstance(candles, list) or not candles:
        raise ValueError("A lista de candles está vazia ou inválida.")
    namespace = {
        "__builtins__": _SAFE_BUILTINS,
        "math": math,
        "statistics": statistics,
    }
    exec(_compile_strategy(source), namespace, namespace)
    analyze = namespace.get("analyze")
    if not callable(analyze):
        raise ValueError("O script precisa declarar def analyze(candles).")
    result = analyze(candles)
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
        # JSON round-trip validates that the panel contains serializable values.
        panel = json.loads(json.dumps(panel, allow_nan=False))
    name = str(namespace.get("NAME") or namespace.get("VERSION") or "Script Python")
    return json.dumps(
        {"result": normalized, "panel": panel, "name": name},
        allow_nan=False,
        separators=(",", ":"),
    )
