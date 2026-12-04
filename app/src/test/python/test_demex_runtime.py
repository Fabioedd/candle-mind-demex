import json
import unittest

from demex_runtime import backtest_strategy, execute_strategy, validate_strategy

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

    def test_rejects_script_without_entrypoint(self):
        with self.assertRaisesRegex(ValueError, "O script precisa declarar"):
            validate_strategy("VALUE = 10")


if __name__ == "__main__":
    unittest.main()
