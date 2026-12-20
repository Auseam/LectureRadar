import json
from pathlib import Path
from tempfile import mkdtemp
import unittest

from fastapi.testclient import TestClient

from radar.collect import normalize
from radar.runtime import load_app
from radar.setup_demo import initialize


class DemoTest(unittest.TestCase):
    def setUp(self):
        self.folder = Path(mkdtemp(prefix="radar-test-")) / "private"
        self.keys = initialize(self.folder)
        self.events = self.folder / "events.json"
        self.data = json.loads(self.events.read_bytes())
        app, self.service, self.files = load_app(self.folder / "data", self.folder / "credentials.json")
        self.client = TestClient(app)
        self.addCleanup(self.client.close)
        self.auth = {"Authorization": "Bearer " + self.keys["device"]}

    def test_auth(self):
        self.assertEqual(self.client.get("/api/v1/health").status_code, 401)
        result = self.client.get("/api/v1/health", headers=self.auth)
        self.assertEqual(result.status_code, 200)
        self.assertEqual(result.json()["api_version"], "1")
        self.assertEqual(self.client.get("/").status_code, 200)
        self.assertNotEqual(self.keys["device"], self.keys["manager"])
        for value in self.keys.values():
            self.assertNotIn(value, (self.folder / "credentials.json").read_text())

    def test_snapshot(self):
        page = self.client.get("/api/v1/lectures?window=next_week", headers=self.auth).json()
        self.assertEqual(len(page["items"]), 2)
        self.assertTrue(all(row["revision"] == 1 for row in page["items"]))
        pending = self.client.get("/api/v1/lectures/pending", headers=self.auth).json()
        self.assertEqual(len(pending["items"]), 1)
        self.assertEqual(pending["items"][0]["verification"], "pending")
        self.assertEqual(self.client.get("/api/v1/sync/snapshot", headers=self.auth).status_code, 200)

    def refresh(self):
        self.events.write_text(json.dumps(self.data), encoding="utf-8")
        self.service.refresh()
        return self.service.work_once()["status"]

    def test_conflicting_event_requires_review(self):
        self.assertEqual(self.refresh(), "success")
        self.data[0]["start_time"] = "14:30"
        self.assertEqual(self.refresh(), "success")
        page = self.service.lectures()
        self.assertEqual(len(page["items"]), 2)
        self.assertEqual(page["items"][0]["start_time"], "14:00")
        review = self.service.pending()["items"]
        self.assertEqual(len(review), 2)
        self.assertTrue(all(row["verification"] == "pending" for row in review))

    def test_invalid_import_preserves_previous_events(self):
        self.data.append(self.data[0])
        self.assertEqual(self.refresh(), "failed")
        self.assertEqual(len(self.service.lectures()["items"]), 2)

    def test_manual_confirmation_required(self):
        sample = dict(self.data[0])
        sample.pop("verification")
        self.assertEqual(normalize(sample)["verification"], "pending")
        with self.assertRaises(ValueError):
            normalize(dict(sample, source_url="http://example.org/events/3"))
        with self.assertRaises(ValueError):
            normalize(dict(sample, end_time="13:00"))
        with self.assertRaises(FileExistsError):
            initialize(self.folder)

    def test_fresh_production_folder(self):
        live = self.folder / "production"
        initialize(live, empty=True)
        _, service, _ = load_app(live / "data", live / "credentials.json")
        self.assertEqual(service.lectures()["items"], [])
        self.assertEqual(service.pending()["items"], [])

    def test_management_permissions(self):
        endpoint = "/api/v1/admin/sources"
        self.assertEqual(self.client.get(endpoint, headers=self.auth).status_code, 403)
        admin = {"Authorization": "Bearer " + self.keys["manager"]}
        self.assertEqual(self.client.get(endpoint, headers=admin).status_code, 200)
