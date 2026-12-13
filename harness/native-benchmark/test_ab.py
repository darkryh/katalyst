"""Density probes must not conceal a failed or interrupted trial."""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import ab


class DensityTest(unittest.TestCase):
    def test_monitor_checks_all_new_lines_and_fails_closed_on_gaps(self):
        with tempfile.TemporaryDirectory() as tmp, patch("ab.time.time", return_value=100):
            path = Path(tmp) / "monitor"
            path.write_text("11 busy\n98 idle\n")
            monitor = ab.heartbeat(path)
            self.assertFalse(monitor())
            with path.open("a") as f:
                f.write("99 busy\n100 idle\n")
            self.assertTrue(monitor())
            self.assertFalse(monitor())
            with patch("ab.time.time", return_value=105), self.assertRaises(RuntimeError):
                monitor()

    def test_sweep_and_order(self):
        sweep = ab.cases("sweep", 10)
        for n in [1, 2, 5, 10]:
            for pool in [10, 20]:
                self.assertIn((n, pool, "mix"), sweep)
            self.assertIn((n, 10, "json"), sweep)
        self.assertIn((5, 5, "mix"), sweep)
        self.assertIn((10, 10, "sticky"), sweep)
        pair = ab.cases("jdbc2", 10)
        self.assertEqual(pair, [(10, 10, "mix"), (10, 10, "jdbc2")])
        self.assertEqual(ab.order(pair, 0), ab.order(pair, 1)[::-1])

    def test_failed_single_instance_is_kept_and_invalidates_decision(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "raw.jsonl"
            samples = [dict(ok=False, fixed=dict(dropped=30)), dict(ok=True, closed=dict(rps=123))]
            for row in samples:
                ab.save(path, row)
            self.assertEqual([json.loads(line) for line in path.read_text().splitlines()], samples)
            self.assertFalse(ab.passes(samples + samples[1:] * 4, samples[1:] * 5, False))
            self.assertFalse(ab.passes(samples[1:] * 4, samples[1:] * 5, False))

    def test_spread_and_single_jvm_guard(self):
        def runs(values):
            return [dict(ok=True, closed=dict(rps=x)) for x in values]
        base = runs([97, 98, 100, 101, 102])
        self.assertFalse(ab.passes(base, runs([101, 102, 105, 107, 109]), False))
        self.assertTrue(ab.passes(base, runs([106] * 5), False))
        self.assertFalse(ab.passes(base, runs([96] * 5), True))
        self.assertTrue(ab.passes(base, runs([98] * 5), True))

    def test_thread_exit_does_not_create_negative_switch_counts(self):
        first = ab.parse("user_usec 100\nsystem_usec 10\nt 1 java 10 3\nt 2 gc 999 0\nsockets 2", 1)
        last = ab.parse("user_usec 400100\nsystem_usec 100010\nt 1 java 18 7\nt 3 io 1 0\nsockets 5", 2)
        stats = ab.delta(first, last)
        self.assertEqual((stats["user"], stats["system"]), (.4, .1))
        self.assertEqual((stats["voluntary"], stats["involuntary"]), (8, 4))
        self.assertEqual(stats["threads"], {"java": 1, "io": 1})
        self.assertEqual(stats["sockets"], 5)
        self.assertEqual(stats["switches_by_name"], {"java": 12})

    def test_client_control_preserves_route_mix(self):
        self.assertIn("(__VU - 1) % n", ab.script("sticky"))
        self.assertIn("const routes = ['json', 'large'];", ab.script("json"))
        self.assertEqual(ab.script("mix"), (ab.lab.HERE / "load.js").read_text())

    def test_guard_rejects_trial_even_if_game_appears_during_final_poll(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(ab.lab, "BUILD", Path(tmp)), \
                patch.object(ab.lab, "group", return_value={"ok": True}), \
                patch.object(ab.lab, "docker", return_value=""):
            trial = ab.Trial(Path(tmp), {})
            states = iter([False, True, False, False])
            discarded = []
            ab.lab.guarded(trial, lambda: trial.measure("cio", "native", (5, 20, "mix"), [4, 8, 4]),
                           lambda: next(states), discarded.append)
            self.assertEqual(discarded, [{"discarded": "busy"}])
            self.assertEqual(ab.lab.POOL, 10)

    def test_persistent_busy_monitor_stays_busy_between_ticks(self):
        with tempfile.TemporaryDirectory() as tmp, patch("ab.time.time", return_value=100):
            path = Path(tmp) / "monitor"
            path.write_text("99 busy\n")
            check = ab.heartbeat(path)
            self.assertTrue(check())
            self.assertTrue(check())
            with path.open("a") as f:
                f.write("100 idle\n")
            self.assertFalse(check())

    def test_missing_server_counters_abort_instead_of_reporting_zero_switches(self):
        with self.assertRaises(ValueError):
            ab.parse("user_usec 100\nsystem_usec 10\nsockets 0", 1)

    def test_jvm_diagnostic_uses_verified_density(self):
        rows = ab.cases("sweep", 4)
        self.assertEqual({n for n, _, _ in rows}, {1, 2, 4})
        self.assertIn((4, 20, "mix"), rows)

    def test_single_dropped_arrival_is_retained_through_whole_session(self):
        from contextlib import redirect_stdout
        from io import StringIO
        from unittest.mock import Mock
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            output = root / "results.jsonl"
            trial = Mock()
            trial.calibrate.return_value = [1.] * 7
            trial.canary.side_effect = [1.] * 10 + [2.] + [1.] * 10
            success = dict(ok=True, closed=dict(rps=125))
            trial.measure.side_effect = [success] * 10 + [
                dict(ok=False, fixed=dict(dropped=1))] + [success] * 9
            with patch.object(ab.lab, "BUILD", root), patch.object(ab.lab, "inputs", return_value={"images": {}, "cpus": ["0", "1", "2"]}), \
                    patch.object(ab, "busy", return_value=False), patch.object(ab, "Trial", return_value=trial), \
                    patch.object(Path, "exists", return_value=True), patch.object(ab.signal, "signal"), \
                    patch.object(ab, "describe"), redirect_stdout(StringIO()), \
                    patch("sys.argv", ["ab.py", "calls", "--engine", "netty", "--output", str(output)]):
                with self.assertRaisesRegex(SystemExit, "1 failed samples"):
                    ab.main()
            rows = [json.loads(line) for line in output.read_text().splitlines()]
            self.assertEqual(len(rows), 22)
            self.assertTrue(rows[11]["discarded"])
            self.assertEqual(rows[12]["case"][0], 1)
            self.assertEqual(rows[12]["fixed"]["dropped"], 1)
            self.assertEqual(rows[11]["case"], rows[12]["case"])
            trial.close.assert_called_once()

    def test_prints_route_tail_and_client_fanout(self):
        counter = dict(user=.5, system=.25, seconds=1, threads={"io": 2},
                       sockets=40, voluntary=75, involuntary=25)
        row = dict(ok=True, cpu=dict(app0=counter, app1=counter, load=counter, pg=counter),
                   closed=dict(rps=100, routes=dict(json=dict(p50=.1, p99=4.2))))
        line = ab.describe(row)
        self.assertIn("80 sockets", line)
        self.assertIn("json 0.10/4.20", line)
        self.assertIn("2.00 switches/request", line)

    def test_resume_preserves_failed_samples_and_rejects_changed_layout(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / "raw.jsonl"
            meta = {"cpus": ["0,4", "1,5", "2,3,6,7"]}
            ab.save(output, meta)
            label = dict(engine="netty", variant="default", case=[1, 10, "mix"], rep=0)
            ab.save(output, dict(**label, discarded="canary", canary=8))
            ab.save(output, dict(**label, ok=False, canary=1, fixed={"dropped": 30}))
            rows = ab.resume(output, meta)
            self.assertEqual(len(rows), 1)
            self.assertEqual(rows[0]["fixed"]["dropped"], 30)
            with self.assertRaises(ValueError):
                ab.resume(output, {"cpus": ["0-1", "2-4", "5-8"]})

    def test_counter_sampling_waits_for_actual_container_start(self):
        from unittest.mock import Mock
        trial = ab.Trial(Path("."), {})
        load = Mock()
        load.done.return_value = False
        with patch("ab.lab.docker", side_effect=["", "", "ready"]) as docker, patch("ab.time.sleep"):
            trial.await_load(load)
            self.assertEqual(docker.call_count, 3)
            self.assertIn("label=" + trial.label, docker.call_args.args)
            self.assertIn("name=" + trial.name + "-load", docker.call_args.args)

    def test_second_snapshot_does_not_drift_past_k6_exit(self):
        from unittest.mock import Mock
        trial = ab.Trial(Path("."), {ab.lab.K6: "mock"})
        trial.duration, trial.stats = 8, {}
        trial.sql = Mock(return_value="10")
        trial.await_load = Mock()
        now, starts = [0], []
        def elapse(seconds):
            now[0] += seconds
        def probe():
            starts.append(now[0])
            elapse(2.1)
            return {}
        trial.snapshot = probe
        with patch("ab.time.sleep", side_effect=elapse), patch("ab.time.monotonic", side_effect=lambda: now[0]), \
                patch.object(ab.lab.Lab, "run", return_value="done"):
            trial.directory = Path(".")
            trial.run("load", ab.lab.K6, ["-v", "mount", "RATE=0"])
        self.assertEqual(len(starts), 2)
        self.assertLess(starts[1] + 2.1, trial.duration)

    def test_generator_control_preserves_body_checks_and_request_mix(self):
        self.assertEqual(ab.cases("generator", 10), [(1, 10, "json"), (1, 10, "json-light")])
        light = ab.script("json-light")
        key = "discardResponseBodies: __ENV.CHECK !== 'yes',"
        self.assertIn(key, light)
        self.assertEqual(light.replace(key, "").split(), ab.script("json").split())

    def test_io_limit_uses_same_runtime_argument_for_both_launches(self):
        self.assertIn("-Dkotlinx.coroutines.io.parallelism=4", ab.launch("io4"))
        source = ab.launch("io8")
        self.assertEqual(source.count("-Dkotlinx.coroutines.io.parallelism=8"), 1)
        self.assertLess(source.index("-Dkotlinx.coroutines.io.parallelism=8"), source.index("cmd+=(-cp"))
        self.assertEqual(ab.launch("mix"), (ab.lab.HERE / "launch.sh").read_text())

    def test_jvm_warmup_control_changes_only_first_phase(self):
        self.assertEqual(ab.cases("warmup", 4), [(4, 10, "mix"), (4, 10, "long")])
        self.assertEqual(ab.script("mix"), ab.script("long"))
        with tempfile.TemporaryDirectory() as tmp, patch.object(ab.lab, "BUILD", Path(tmp)), \
                patch.object(ab.lab, "group", return_value={"ok": True}) as group:
            trial = ab.Trial(Path(tmp), {})
            for case in ab.cases("warmup", 4):
                trial.measure("netty", "default", case, [4, 8, 4])
            self.assertEqual([call.args[-1] for call in group.call_args_list], [[4, 8, 4], [45, 8, 4]])
