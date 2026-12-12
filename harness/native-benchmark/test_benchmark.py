"""Schedule and restart tests. No Docker or Gradle needed."""
from contextlib import redirect_stdout
import io
import tempfile
import unittest
from unittest.mock import Mock, patch
from pathlib import Path

import run


class BenchmarkTest(unittest.TestCase):
    def test_failure_retries_only_incomplete_groups_and_preserves_cold_samples(self):
        data = dict(cold={}, loads={}, density={}, options=dict(
            variants=["default"], starts=30, max_n=3, reps=3, seconds=[1, 1, 1]))
        lab = Mock()
        lab.app.return_value = "AOTCache creation is complete"
        lab.cold.return_value = {"total": 100}
        attempts = []

        def measure(_, engine, variant, n, seconds):
            attempts.append(n)
            return dict(ok=len(attempts) > 1 and n < 3, reason="injected failure")

        with tempfile.TemporaryDirectory() as tmp, patch.object(run, "group", measure), redirect_stdout(io.StringIO()):
            with self.assertRaises(RuntimeError):
                run.run(lab, Path(tmp), data)
            run.run(lab, Path(tmp), data)
            self.assertEqual(lab.cold.call_count, 2 * (30 + 30 + 30))
            self.assertEqual(attempts.count(1), 7)
            self.assertEqual(attempts.count(2), 6)
            self.assertEqual(attempts.count(3), 2)
            self.assertEqual(set(data["density"].values()), {2})

    def test_pool_budget(self):
        from lab import Lab, JDK, POOL
        lab = Lab(Path("."), {JDK: "test"})
        lab.run = Mock()
        for n in range(1, POOL + 1):
            lab.run.reset_mock()
            for i in range(n):
                lab.app("cio", "tuned", "serve", n, i)
            budgets = [int(arg[5:]) for call in lab.run.call_args_list
                       for arg in call.args[2] if arg.startswith("POOL=")]
            self.assertGreaterEqual(min(budgets), 1)
            self.assertEqual(sum(budgets), POOL)

