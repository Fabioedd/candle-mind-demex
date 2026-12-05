import json
import unittest

from demex_runtime import (backtest_strategy, clear_ranking, detect_pre_signal, execute_strategy, get_top_candidates, record_backtest_result, validate_strategy)

CANDLES = [
    {"open": 1.0, "high": 1.2, "low": 0.9, "close": 1.1, "timestamp": i * 300000, "volume": 0.0}
    for i in range(40)
]


class DemexPythonRuntimeTests(unittest.TestCase):
    def execute(self, source):
        return json.loads(execute_strategy(source, json.dumps(CANDLES)))

    def test_accepts_existing_demex_go_2024_function(self):
        source = chr(10).join([
            "from typing import Optional",
            "def DEMEX_GO_2024(candles):",
            "    return {'signal': 'CALL', 'reason': 'compatibilidade'}",
        ])
        validate_strategy(source)
        result = self.execute(source)
        self.assertEqual(result["result"]["signal"], "CALL")

    def test_accepts_demex_class(self):
        source = chr(10).join([
            "class DEMEX:",
            "    @staticmethod",
            "    def analyze(candles):",
            "        return {'signal': 'PUT', 'reason': 'classe'}",
        ])
        result = self.execute(source)
        self.assertEqual(result["result"]["signal"], "PUT")

    def test_accepts_standard_analyze_function(self):
        source = chr(10).join([
            "def analyze(candles):",
            "    return {'signal': 'NONE', 'reason': 'sem gatilho'}",
        ])
        result = self.execute(source)
        self.assertEqual(result["result"]["signal"], "NONE")

    def test_batched_backtest_counts_wins_and_losses(self):
        candles = []
        for i in range(106):
            opening = 1.0 + i * 0.01
            candles.append({
                "open": opening,
                "high": opening + 0.02,
                "low": opening - 0.01,
                "close": opening + 0.01,
                "timestamp": i * 300000,
                "volume": 0.0,
            })
        source = chr(10).join([
            "def analyze(candles):",
            "    return {'signal': 'CALL'}",
        ])
        result = json.loads(backtest_strategy(source, json.dumps(candles), "CALL", 1, 5))
        self.assertFalse(result["insufficient"])
        self.assertEqual(result["trades"], 5)
        self.assertEqual(result["wins"], 5)
        self.assertEqual(result["losses"], 0)
        self.assertEqual(result["accuracy"], 100.0)

    def test_pre_signal_is_read_from_python_strategy(self):
        source = chr(10).join([
            "def analyze(candles):",
            "    return {'signal': 'NONE'}",
            "def pre_signal(candles):",
            "    return {'signal': 'CALL', 'reason': 'regra antecipada do indicador'}",
        ])
        result = json.loads(detect_pre_signal(source, json.dumps(CANDLES)))
        self.assertTrue(result["found"])
        self.assertEqual(result["result"]["signal"], "CALL")
        self.assertEqual(result["method"], "pre_signal")

    def test_backtest_uses_the_same_python_presignal_function(self):
        candles = []
        for i in range(106):
            opening = 1.0 + i * 0.01
            candles.append({
                "open": opening,
                "high": opening + 0.02,
                "low": opening - 0.01,
                "close": opening + 0.01,
                "timestamp": i * 300000,
                "volume": 0.0,
            })
        source = chr(10).join([
            "def analyze(candles):",
            "    return {'signal': 'NONE'}",
            "def pre_signal(candles):",
            "    return {'signal': 'CALL'}",
        ])
        result = json.loads(backtest_strategy(source, json.dumps(candles), "CALL", 1, 5))
        self.assertEqual(result["trades"], 5)
        self.assertEqual(result["wins"], 5)

    def test_python_runtime_owns_top_five_ranking(self):
        cycle = "test-cycle"
        clear_ranking(cycle)
        for index in range(7):
            record_backtest_result(
                cycle, "ASSET-" + str(index), "CALL",
                60.0 + index, 10 + index, 6 + index, 4
            )
        ranking = json.loads(get_top_candidates(cycle, 5))
        self.assertEqual(len(ranking), 5)
        self.assertEqual(ranking[0]["asset"], "ASSET-6")
        self.assertEqual(ranking[-1]["asset"], "ASSET-2")
        clear_ranking(cycle)

    def test_rejects_script_without_entrypoint(self):
        with self.assertRaisesRegex(ValueError, "O script precisa declarar"):
            validate_strategy("VALUE = 10")


if __name__ == "__main__":
    unittest.main()
