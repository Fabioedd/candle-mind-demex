import json
import unittest

from demex_runtime import execute_strategy, validate_strategy


CANDLES = [
    {"open": 1.0, "high": 1.2, "low": 0.9, "close": 1.1, "timestamp": i * 300000, "volume": 0.0}
    for i in range(40)
]


class DemexPythonRuntimeTests(unittest.TestCase):
    def execute(self, source):
        return json.loads(execute_strategy(source, json.dumps(CANDLES)))

    def test_accepts_existing_demex_go_2024_function(self):
        source = (
            "from typing import Optional\n"
            "def DEMEX_GO_2024(candles):\n"
            "    return {'signal': 'CALL', 'reason': 'compatibilidade'}\n"
        )
        validate_strategy(source)
        result = self.execute(source)
        self.assertEqual(result["result"]["signal"], "CALL")

    def test_accepts_demex_class(self):
        source = (
            "class DEMEX:\n"
            "    @staticmethod\n"
            "    def analyze(candles):\n"
            "        return {'signal': 'PUT', 'reason': 'classe'}\n"
        )
        result = self.execute(source)
        self.assertEqual(result["result"]["signal"], "PUT")

    def test_accepts_standard_analyze_function(self):
        result = self.execute(
            "def analyze(candles):\n"
            "    return {'signal': 'NONE', 'reason': 'sem gatilho'}\n"
        )
        self.assertEqual(result["result"]["signal"], "NONE")

    def test_rejects_script_without_entrypoint(self):
        with self.assertRaisesRegex(ValueError, "O script precisa declarar"):
            validate_strategy("VALUE = 10\n")


if __name__ == "__main__":
    unittest.main()
