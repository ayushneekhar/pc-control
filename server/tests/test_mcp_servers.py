"""Unit tests for the MCP servers manager (listing, tool-count sources, background probes, toggle)."""

from __future__ import annotations

import json
import os
import sys
import tempfile
import threading
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import mcp_servers as m  # noqa: E402


SETTINGS = {
    "mcpServers": {
        "apex": {"enabled": True, "transport": {"type": "stdio", "command": "/bin/apex-mcp", "args": [], "env": []}},
        "remote": {"enabled": False, "transport": {"type": "stdio", "command": "/bin/mcp-remote",
                                                   "args": ["https://mcp.example.com/mcp"], "env": []}},
        "web": {"enabled": True, "transport": {"type": "http", "url": "https://tools.example.com/mcp"}},
    }
}


class McpServersTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.settings = os.path.join(self.tmp, "settings.json")
        self.cache = os.path.join(self.tmp, "state", "cache.json")
        with open(self.settings, "w") as f:
            json.dump(SETTINGS, f)
        self.release = threading.Event()
        self.probed = []
        self.calls = []

    def prober(self, transport):
        self.probed.append(transport)
        self.release.wait(5)
        return ["a", "b", "c"]

    def t3call(self, tool, args):
        self.calls.append((tool, args))
        if tool == "t3_mcp_servers_read":
            return {"servers": {"remote": {"enabled": False, "command": "/bin/mcp-remote",
                                           "args": ["https://mcp.example.com/mcp"], "env": {"K": {"stored": True}}}}}
        data = json.load(open(self.settings))
        data["mcpServers"][args["name"]]["enabled"] = args["server"]["enabled"]
        json.dump(data, open(self.settings, "w"))
        return {"ok": True}

    def make(self, ag=None):
        return m.McpServers(settings_path=self.settings, cache_path=self.cache, t3call=self.t3call,
                            prober=self.prober, antigravity=lambda: ag or {})

    def wait_idle(self, mgr):
        for _ in range(100):
            if not mgr.probing:
                return
            time.sleep(0.02)

    def test_list_is_non_blocking_and_uses_antigravity(self):
        mgr = self.make(ag={"apex": ["x", "y"]})
        t0 = time.monotonic()
        res = mgr.list()
        self.assertLess(time.monotonic() - t0, 1.0)
        rows = {r["name"]: r for r in res["servers"]}
        self.assertEqual(rows["apex"]["toolCount"], 2)
        self.assertIsNone(rows["remote"]["toolCount"])
        self.assertTrue(rows["remote"]["probing"])
        self.assertTrue(res["probing"])
        self.assertEqual(rows["web"]["transport"], "http")
        self.assertEqual(rows["web"]["summary"], "tools.example.com/mcp")
        self.assertEqual(rows["remote"]["summary"], "mcp-remote mcp.example.com/mcp")
        self.assertEqual((res["enabledCount"], res["totalCount"]), (2, 3))
        self.release.set()
        self.wait_idle(mgr)
        res = mgr.list()
        rows = {r["name"]: r for r in res["servers"]}
        self.assertEqual(rows["remote"]["toolCount"], 3)
        self.assertEqual(res["totalEnabledTools"], 2 + 3)
        self.assertFalse(res["probing"])
        cached = json.load(open(self.cache))
        self.assertEqual(cached["remote"]["toolCount"], 3)

    def test_cache_survives_restart_and_refresh_reprobes(self):
        self.release.set()
        mgr = self.make()
        mgr.list()
        self.wait_idle(mgr)
        n = len(self.probed)
        mgr2 = self.make()
        res = mgr2.list()
        self.assertEqual(len(self.probed), n)
        self.assertTrue(all(r["toolCount"] == 3 for r in res["servers"]))
        mgr2.refresh()
        self.wait_idle(mgr2)
        self.assertEqual(len(self.probed), n + 3)

    def test_toggle_uses_t3_definition(self):
        self.release.set()
        mgr = self.make()
        res = mgr.toggle("remote", True)
        tool, args = self.calls[-1]
        self.assertEqual(tool, "t3_mcp_server_update")
        self.assertEqual(args["name"], "remote")
        self.assertEqual(args["server"]["enabled"], True)
        self.assertEqual(args["server"]["env"], {"K": {"stored": True}})
        self.assertEqual({r["name"]: r["enabled"] for r in res["servers"]}["remote"], True)

    def test_toggle_validation(self):
        mgr = self.make()
        with self.assertRaises(m.McpError) as cm:
            mgr.toggle("nope", True)
        self.assertEqual(cm.exception.status, 404)
        with self.assertRaises(m.McpError) as cm:
            mgr.toggle("apex", "yes")
        self.assertEqual(cm.exception.status, 400)


if __name__ == "__main__":
    unittest.main()
