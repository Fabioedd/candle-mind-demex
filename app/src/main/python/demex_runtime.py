"""Runtime bridge for user-authored DEMEX Python strategies."""

import hashlib
import json
import math

_COMPILED = {}
_MAX_CACHE = 16


def _compile_script(script):
    digest = hashlib.sha256(script.encode("utf-8")).hexdigest()
    code = _COMPILED.get(digest)
    if code is None:
        code = compile(script, "<demex-python-strategy>", "exec")
        if len(_COMPILED) >= _MAX_CACHE:
            _COMPILED.pop(next(iter(_COMPILED)))
        _COMPILED[digest] = code
    return code


def _member(target, name):
    if isinstance(target, dict):
        return target.get(name)
    return getattr(target, name, None)


def _safe_json(value):
    if value is None or isinstance(value, (str, bool, int)):
        return value
    if isinstance(value, float):
        return value if math.isfinite(value) else None
    if isinstance(value, dict):
        return {str(key): _safe_json(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [_safe_json(item) for item in value]
    return str(value)


def execute_script(script, candles_json, prefer_preview=False):
    """Execute one strategy evaluation and return a JSON envelope for Kotlin."""
    if not isinstance(script, str) or not script.strip():
        raise ValueError("O código Python está vazio.")
    if len(script) > 50000:
        raise ValueError("O código Python excede 50 KB.")

    namespace = {"__name__": "demex_user_strategy"}
    exec(_compile_script(script), namespace, namespace)

    candles = json.loads(candles_json)
    if not isinstance(candles, list) or not candles:
        raise ValueError("A lista de candles está vazia ou inválida.")

    module = namespace.get("DEMEX")
    if isinstance(module, type):
        try:
            module = module()
        except Exception:
            pass
    if module is None:
        module = namespace

    analyze = _member(module, "analyze")
    preview = _member(module, "preview")
    if callable(module) and not callable(analyze):
        analyze = module
    if prefer_preview and callable(preview):
        selected = preview
    else:
        selected = analyze

    if not callable(selected):
        selected = namespace.get("analyze")

    strategy_name = None
    if not callable(selected):
        named = [
            (name, value)
            for name, value in namespace.items()
            if name.startswith("DEMEX_") and callable(value)
        ]
        if len(named) == 1:
            strategy_name, selected = named[0]

    if not callable(selected):
        raise TypeError(
            "Defina DEMEX.analyze(candles), uma função analyze(candles) "
            "ou uma única função DEMEX_NOME(candles)."
        )

    result = selected(candles)
    if not isinstance(result, dict):
        raise TypeError("A função da estratégia precisa retornar um dicionário Python.")

    panel = result.get("panel")
    if not isinstance(panel, dict):
        panel_function = _member(module, "panel") or _member(module, "getPanelData")
        if not callable(panel_function):
            panel_function = namespace.get("panel") or namespace.get("getPanelData")
        if callable(panel_function):
            try:
                panel = panel_function(candles)
            except Exception:
                panel = None
    if not isinstance(panel, dict):
        metadata = _member(module, "metadata") or namespace.get("metadata")
        panel = metadata if isinstance(metadata, dict) else None

    name = (
        _member(module, "NAME")
        or _member(module, "VERSION")
        or namespace.get("NAME")
        or namespace.get("VERSION")
        or strategy_name
        or "Script Python"
    )
    if not isinstance(name, str):
        name = str(name)

    envelope = {
        "name": name,
        "result": _safe_json(result),
        "panel": _safe_json(panel) if isinstance(panel, dict) else None,
    }
    return json.dumps(envelope, ensure_ascii=False, allow_nan=False)
