import copy
import json
import unittest
from pathlib import Path

from storage_lifecycle_plan import validate_plan


EXAMPLE_PATH = Path(__file__).with_name("storage_lifecycle_plan.example.json")


class StorageLifecyclePlanTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.example = json.loads(EXAMPLE_PATH.read_text(encoding="utf-8"))

    def test_example_plan_is_bounded_and_non_executing(self):
        self.assertEqual([], validate_plan(self.example))

    def test_production_environment_and_host_are_rejected(self):
        plan = copy.deepcopy(self.example)
        plan["environment"] = "production"
        plan["target_url"] = "https://prod.smartrec.example"

        errors = validate_plan(plan)

        self.assertTrue(any("environment" in error for error in errors))
        self.assertTrue(any("production-like" in error for error in errors))

    def test_missing_target_or_namespace_fails_closed(self):
        plan = copy.deepcopy(self.example)
        plan["target_url"] = ""
        plan["namespace"] = "shared-bucket"

        errors = validate_plan(plan)

        self.assertTrue(any("target_url" in error for error in errors))
        self.assertTrue(any("namespace" in error for error in errors))

    def test_unbounded_workload_is_rejected(self):
        plan = copy.deepcopy(self.example)
        plan["max_requests"] = 1001
        plan["max_concurrency"] = 11
        plan["max_duration_seconds"] = 601

        errors = validate_plan(plan)

        self.assertTrue(any("max_requests" in error for error in errors))
        self.assertTrue(any("max_concurrency" in error for error in errors))
        self.assertTrue(any("max_duration_seconds" in error for error in errors))

    def test_delete_cleanup_and_non_mock_chaos_are_rejected(self):
        plan = copy.deepcopy(self.example)
        plan["physical_delete_enabled"] = True
        plan["automatic_cleanup_enabled"] = True
        plan["scenarios"].append("kill_worker")

        errors = validate_plan(plan)

        self.assertTrue(any("physical deletion" in error for error in errors))
        self.assertTrue(any("automatic cleanup" in error for error in errors))
        self.assertTrue(any("scenarios" in error for error in errors))

    def test_target_credentials_and_missing_stop_conditions_are_rejected(self):
        plan = copy.deepcopy(self.example)
        plan["target_url"] = "https://user:secret@storage-test.invalid/?token=secret"
        plan["stop_conditions"] = []

        errors = validate_plan(plan)

        self.assertTrue(any("credentials" in error for error in errors))
        self.assertTrue(any("stop_conditions" in error for error in errors))

    def test_unrecognized_fields_cannot_smuggle_credentials(self):
        plan = copy.deepcopy(self.example)
        plan["api_key"] = "not-a-real-key"

        errors = validate_plan(plan)

        self.assertTrue(any("unsupported fields" in error for error in errors))


if __name__ == "__main__":
    unittest.main()
