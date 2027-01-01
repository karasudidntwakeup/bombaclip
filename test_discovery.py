import hmac
import unittest
from unittest.mock import patch

from bombaclip import discovery_reply, valid_session


class DiscoveryTest(unittest.TestCase):
    token = "test-only-shared-key"
    nonce = "1" * 32

    def sign(self, message):
        return hmac.digest(self.token.encode(), message.encode(), "sha256").hex()

    @patch("bombaclip.time.time", return_value=2000000000)
    def test_signed_reply_follows_endpoint(self, _):
        request = "bc1 find " + self.nonce
        probe = request + " " + self.sign(request)
        for endpoint in ("10.0.0.7", "192.168.1.21"):
            reply = discovery_reply(probe, self.token, endpoint, 8123).decode()
            payload = f"bc1 here {self.nonce} {endpoint} 8123 2000000000"
            self.assertEqual(reply, payload + " " + self.sign(payload))
            self.assertNotIn(self.token, reply)

    def test_no_response_for_invalid_probes(self):
        request = "bc1 find " + self.nonce
        probe = request + " " + self.sign(request)
        for key, message in (("", probe), ("different", probe), (self.token, ""),
                             (self.token, probe + "x"), (self.token, request)):
            self.assertIsNone(discovery_reply(message, key, "10.0.0.1", 8080))

    def test_session_expires_and_discovery_proof_cannot_authorize(self):
        session = self.nonce + " 2000000000"
        header = "Bombaclip " + session + " " + self.sign("bc1 session " + session)
        with patch("bombaclip.time.time", return_value=2000000001):
            self.assertTrue(valid_session(header, self.token))
            self.assertFalse(valid_session(header, "another-key"))
            self.assertFalse(valid_session("Bombaclip " + session + " " +
                                           self.sign("bc1 find " + self.nonce), self.token))
        with patch("bombaclip.time.time", return_value=2000000090):
            self.assertFalse(valid_session(header, self.token))
