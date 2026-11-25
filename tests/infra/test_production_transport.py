"""Artifact redirects never carry repository credentials to the storage host."""
import importlib
from pathlib import Path
import sys
import unittest
from unittest.mock import patch
import urllib.error

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class TransportTest(unittest.TestCase):
    def test_req_p_032_signed_archive_redirect_does_not_forward_github_authorization(self):
        mod = importlib.import_module("release_artifact")
        client = mod.GitHub("fixture-private-token")
        redirect = urllib.error.HTTPError("https://api.github.com/artifact", 302, "redirect",
                    {"Location": "https://fixture.blob.core.windows.net/opaque-signed-archive"}, None)
        with patch.object(client, "read", side_effect=[redirect, b"fixture-archive"]) as read:
            result = client.request(mod.PREFIX + "/actions/artifacts/99/zip", binary=True)
        self.assertEqual(b"fixture-archive", result)
        self.assertEqual("Bearer fixture-private-token", read.call_args_list[0].args[0].get_header("Authorization"))
        self.assertIsNone(read.call_args_list[1].args[0].get_header("Authorization"))
        self.assertTrue(any(isinstance(handler, mod.NoRedirect) for handler in client.opener.handlers))

    def test_req_p_032_invalid_storage_redirect_is_rejected_before_a_second_request(self):
        mod = importlib.import_module("release_artifact")
        for url in ("http://fixture.blob.core.windows.net/archive", "https://attacker.invalid/archive"):
            client = mod.GitHub("fixture-private-token")
            redirect = urllib.error.HTTPError("https://api.github.com/artifact", 302, "redirect", {"Location": url}, None)
            with self.subTest(url=url), patch.object(client, "read", side_effect=redirect) as read:
                with self.assertRaises(mod.ReleaseError):
                    client.request(mod.PREFIX + "/actions/artifacts/99/zip", binary=True)
                self.assertEqual(1, read.call_count)


if __name__ == "__main__":
    unittest.main()
