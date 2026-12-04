"""Runtime adapter for user-provided DEMEX Python strategies.

Contract: def analyze(candles) -> {"signal": "CALL"|"PUT"|"NONE", "reason": "..."}
Each candle is a dict containing open, high, low, close, timestamp and volume.
A script may alternatively expose DEMEX.analyze(candles).
"""
import hashlib
import json

_CACHE = {}

def _namespace(script):
    key = hashlib.sha256(script.encode("utf-8")).hexdigest()
    code = _CACHE.get(key)
    if code is None:
        code = compile(script, "<demex-user-script>", "exec")
        _CACHE[key] = code
    # Each asset/backtest gets isolated globals, while compiled bytecode is cached.
    namespace = {"__name__": "demex_user_strategy"}
    exec(code, namespace, namespace)
    return namespace

def _function(namespace):
    fn = namespace.get("analyze")
    if callable(fn):
        return fn
    strategy = namespace.get("DEMEX")
    candidate = getattr(strategy, "analyze", None) if strategy is not None else None
    if callable(candidate):
        return candidate
    raise ValueError("Defina analyze(candles) ou DEMEX.analyze(candles) no script Python.")

def _normalize(value):
    if isinstance(value, str):
        return {"signal": value.upper(), "reason": "Sinal retornado pelo script Python"}
    if not isinstance(value, dict):
        raise TypeError("analyze(candles) deve retornar um dicionário com signal.")
    result = dict(value)
    signal = str(result.get("signal", "NONE")).upper()
    if signal not in ("CALL", "PUT", "NONE", "BUY", "SELL", "COMPRA", "VENDA"):
        signal = "NONE"
    result["signal"] = signal
    result.setdefault("reason", "Sinal calculado pelas regras do script Python")
    result.setdefault("confidence", 70)
    return result

def _analyze(namespace, candles):
    result = _normalize(_function(namespace)(candles))
    if "panel" not in result:
        panel_fn = namespace.get("panel") or namespace.get("get_panel_data")
        if callable(panel_fn):
            result["panel"] = panel_fn(candles)
        elif isinstance(namespace.get("metadata"), dict):
            result["panel"] = namespace["metadata"]
    result.setdefault("name", namespace.get("NAME", "Estratégia Python"))
    return result

def analyze_json(script, candles_json):
    return json.dumps(_analyze(_namespace(script), json.loads(candles_json)), default=str)

def backtest_json(script, candles_json, target, minimum_trades=10, maximum_samples=120):
    candles = json.loads(candles_json)
    maximum_samples = int(maximum_samples)
    if len(candles) < 100 + maximum_samples + 1:
        return json.dumps({"insufficient": True, "wins": 0, "losses": 0})
    namespace = _namespace(script)
    first = len(candles) - maximum_samples - 1
    wins = losses = 0
    for index in range(first, len(candles) - 1):
        signal = _normalize(_function(namespace)(candles[:index + 1]))["signal"]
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
    if trades < int(minimum_trades):
        return json.dumps({"insufficient": True, "wins": wins, "losses": losses, "trades": trades})
    return json.dumps({"insufficient": False, "wins": wins, "losses": losses,
                       "trades": trades, "accuracy": wins * 100.0 / trades})
