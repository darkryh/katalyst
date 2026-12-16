import unittest

from profiles import PROFILES, assess


class ProfilesTest(unittest.TestCase):
    def setUp(self):
        self.plan = [("probe", "mixed", 100, 1)]
        self.row = dict(phase="probe", scheduled=100, ok=100, writes=20, http=0,
                        client=0, invalid=0, unsent=0, skipsBySecond=[0])

    def test_immediate_and_gradual_have_the_same_measured_load(self):
        for profile in ("immediate", "gradual"):
            phases = [p for p in PROFILES[profile] if p[0] in ("read", "write")]
            self.assertEqual(phases, [("read", "read", 3000, 16), ("write", "write", 1800, 16)])
        self.assertEqual(PROFILES["immediate"][0], ("cold-read", "read", 3000, 6))
        self.assertEqual(PROFILES["immediate"][2], ("cold-write", "write", 1800, 6))

    def test_every_unsent_request_counts(self):
        self.assertEqual(assess(self.plan, [self.row], 20), "pass")
        self.row.update(ok=99, unsent=1, skipsBySecond=[1])
        self.assertEqual(assess(self.plan, [self.row], 20), "capacity")

    def test_lost_and_duplicate_commits(self):
        for committed in (19, 21):
            self.assertEqual(assess(self.plan, [self.row], committed), "error")

    def test_errors_are_not_capacity(self):
        for key in ("http", "client", "invalid"):
            row = dict(self.row, ok=98, unsent=1, skipsBySecond=[1], **{key: 1})
            self.assertEqual(assess(self.plan, [row], 20), "error")

    def test_missing_or_inconsistent_evidence(self):
        for rows in ([], [dict(self.row, ok=99)], [dict(self.row, skipsBySecond=[1])],
                     [dict(self.row, phase="other")], [dict(self.row, writes=101)]):
            with self.assertRaises(ValueError):
                assess(self.plan, rows, 20)
