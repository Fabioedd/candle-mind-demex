import json
import unittest

from demex_runtime import execute_script


CANDLES = [
    {"open": 1.0, "high": 1.2, "low": 0.9, "close": 1.1, "timestamp": i * 300000, "volume": 0.0}
    for i in range(40)
]


class DemexRuntimeTests(unittest.TestCase):
    def run_script(self, source, preview=False):
        return json.loads(execute_script(source, json.dumps(CANDLES), preview))

    def test_accepts_named_demex_function_from_previous_python_examples(self):
        result = self.run_script(
            'def DEMEX_GO_2024(candles):\n'
            '    return {"signal": "CALL", "reason": "teste"}\n'
        )
        self.assertEqual(result["result"]["signal"], "CALL")
        self.assertEqual(result["name"], "DEMEX_GO_2024")

    def test_accepts_demex_class_and_dynamic_panel(self):
        result = self.run_script(
            'class DEMEX:\n'
            '    NAME = "EMA 7/25"\n'
            '    @staticmethod\n'
            '    def analyze(candles):\n'
            '        return {"signal": "PUT", "reason": "cruzamento"}\n'
            '    @staticmethod\n'
            '    def panel(candles):\n'
            '        return {"name": "Painel DEMEX", "indicators": [{"name": "EMA 7", "value": 1.2}]}\n'
        )
        self.assertEqual(result["result"]["signal"], "PUT")
        self.assertEqual(result["name"], "EMA 7/25")
        self.assertEqual(result["panel"]["name"], "Painel DEMEX")

    def test_preview_is_optional_and_used_only_when_requested(self):
        source = (
            'def analyze(candles):\n'
            '    return {"signal": "NONE"}\n'
            'def preview(candles):\n'
            '    return {"signal": "CALL"}\n'
        )
        self.assertEqual(self.run_script(source)["result"]["signal"], "NONE")
        self.assertEqual(self.run_script(source, preview=True)["result"]["signal"], "CALL")

    def test_rejects_script_without_supported_entrypoint(self):
        with self.assertRaisesRegex(TypeError, "Defina DEMEX.analyze"):
            self.run_script("VALUE = 10\n")


if __name__ == "__main__":
    unittest.main()
