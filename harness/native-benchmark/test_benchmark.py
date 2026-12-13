"""Schedule and restart tests. No Docker or Gradle needed."""
from contextlib import redirect_stdout
import io
import json
import tempfile
import unittest
from unittest.mock import Mock, patch
from pathlib import Path

import run


class BenchmarkTest(unittest.TestCase):
    @patch("lab.subprocess.call", new=lambda *args, **kwargs: 1)
    def test_failure_retries_only_incomplete_groups_and_preserves_cold_samples(self):
        data = dict(cold={}, loads={}, density={}, options=dict(
            variants=["default"], starts=30, max_n=3, reps=3, seconds=[1, 1, 1]))
        lab = Mock()
        lab.canary.return_value = 1.0
        lab.calibrate.return_value = [1.] * 7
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


    def test_layout_defaults_and_disjoint_custom_cpu_sets(self):
        import lab
        self.assertEqual(lab.layout({}, 9), ("0-1", "2-4", "5-8"))
        env = dict(KAT_APP_CPUS="0,4", KAT_PG_CPUS="1,5", KAT_LOAD_CPUS="2,3,6,7")
        self.assertEqual(lab.layout(env, 8), ("0,4", "1,5", "2,3,6,7"))
        for settings in ({}, dict(env, KAT_LOAD_CPUS="4-7"), dict(env, KAT_PG_CPUS="1-0")):
            with self.assertRaises(ValueError):
                lab.layout(settings, 8)

    def test_linux_worker_and_named_process_guards(self):
        import lab
        for host, flag in (("linux", "-f"), ("darwin", "-x")):
            for status in (0, 1, 3):
                env = {} if host == "linux" else {"KAT_BUSY": "SomeGame"}
                with patch("lab.sys.platform", host), patch.dict("lab.os.environ", env), \
                        patch("lab.subprocess.call", return_value=status) as check:
                    if status == 3:
                        with self.assertRaises(RuntimeError):
                            lab.busy()
                    else:
                        self.assertEqual(lab.busy(), status == 0)
                    cmd = check.call_args.args[0]
                    self.assertEqual(cmd[:2], ["pgrep", flag])
                    if host == "linux":
                        self.assertRegex("bin/Runner.Worker", cmd[2])
                        self.assertNotRegex("bin/RunnerXWorker", cmd[2])
                        self.assertNotRegex(" ".join(cmd), cmd[2])

    def test_interruption_stops_own_build_and_repeats(self):
        import lab
        owner = Mock()
        check = Mock(side_effect=[False, True, False, False])
        with patch("lab.time.sleep"):
            result = lab.guarded(owner, Mock(side_effect=["bad", "ok"]), check)
        self.assertEqual(result, "ok")
        owner.interrupt.assert_called_once()

    def test_canary_outliers_are_saved_before_retry(self):
        import lab
        owner = Mock()
        owner.canary.side_effect = [1.6, .5, 1.05]
        discard = Mock()
        operation = Mock(return_value={"ok": True})
        result = lab.sample(owner, operation, [1.] * 7, discard, lambda: False)
        self.assertEqual(result["canary"], 1.05)
        self.assertEqual([c.args[0]["canary"] for c in discard.call_args_list], [1.6, .5])
        operation.assert_called_once()

    def test_pg_storage_is_explicit_and_does_not_disable_commit_sync(self):
        import lab
        self.assertEqual(lab.pg_storage("volume", "test"), ["-v", "test:/var/lib/postgresql/data"])
        self.assertEqual(lab.pg_storage("tmpfs", "test"), ["--tmpfs", "/var/lib/postgresql/data:rw,size=2g"])
        with self.assertRaises(ValueError):
            lab.pg_storage("disk", "test")

    def test_full_benchmark_waits_for_load_before_memory_sample(self):
        import lab
        with patch("lab.docker", side_effect=["", "ready"]), patch("lab.time.sleep"):
            owner = lab.Lab(Path("."), {})
            future = Mock()
            future.done.return_value = False
            owner.await_load(future)
            future.done.assert_called_once()

    def test_one_unsent_arrival_is_the_schedule_edge_not_a_failure(self):
        import lab
        for count, dropped, errors in ((15000, 0, 0), (14999, 0, 0), (14998, 0, 2), (14998, 1, 2)):
            owner = Mock()
            owner.run.return_value = json.dumps(dict(count=count, dropped=dropped, network=0, non2xx=0))
            self.assertEqual(lab.load(owner, 1, 15, 1000)["errors"], errors, (count, dropped))

    def test_reboot_keeps_the_input_fingerprint(self):
        import lab
        self.assertEqual(lab.identity("x86_64 8 11952328704 2"), lab.identity("x86_64 8 11952332800 2"))
        self.assertNotEqual(lab.identity("x86_64 8 11952328704 2"), lab.identity("x86_64 8 8319000000 2"))

    def test_canary_reuses_idle_container_on_app_cpu_set(self):
        import lab
        owner = lab.Lab(Path("."), {})
        with patch("lab.docker", return_value="1.0\n1.4") as docker:
            self.assertAlmostEqual(owner.canary(), .4)
            self.assertEqual(docker.call_args.args[:2], ("exec", owner.name + "-probe"))
