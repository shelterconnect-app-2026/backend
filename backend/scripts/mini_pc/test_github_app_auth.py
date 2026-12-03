"""The deploy credential must remain read-only and limited to the canonical backend."""
import json
from pathlib import Path
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest.mock import patch

import github_app_auth as auth


class OrganizationAppAuthTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.key = self.root/'app-key.pem'
        self.key.write_text('TEST-ONLY-KEY-NOT-A-CREDENTIAL')
        self.key.chmod(0o600)
        self.config = self.root/'github-app.json'
        self.settings = {'app_id': 123, 'installation_id': 456, 'private_key_path': str(self.key),
                         'repository': 'shelterconnect-app-2026/backend', 'repository_id': 1450170419}
        self.write_config()

    def write_config(self):
        self.config.write_text(json.dumps(self.settings))
        self.config.chmod(0o600)

    def test_old_personal_repository_and_wrong_repository_id_are_rejected(self):
        for repository, identifier in [('HANN-Creator/shelter-connect', 1374840283),
                                       ('shelterconnect-app-2026/backend', 1374840283),
                                       ('other/backend', 1450170419)]:
            with self.subTest(repository=repository, identifier=identifier):
                self.settings.update(repository=repository, repository_id=identifier)
                self.write_config()
                with self.assertRaisesRegex(RuntimeError, 'repository'):
                    auth.InstallationAuth(self.config)

    def test_private_key_and_config_must_not_be_world_readable_or_symlinks(self):
        for path in (self.config, self.key):
            with self.subTest(path=path.name):
                path.chmod(0o644)
                with self.assertRaises(RuntimeError): auth.InstallationAuth(self.config)
                path.chmod(0o600)
        alias = self.root/'alias.json'
        alias.symlink_to(self.config)
        with self.assertRaises(RuntimeError): auth.InstallationAuth(alias)

    def test_only_the_matching_read_only_installation_is_accepted(self):
        client = auth.InstallationAuth(self.config)
        valid = {'id': 456, 'app_id': 123, 'repository_selection': 'selected', 'suspended_at': None,
                 'permissions': {'contents': 'read', 'actions': 'read'}}
        with patch.object(client, 'app_jwt', return_value='test-jwt'), patch.object(auth, 'call', return_value=valid) as call:
            self.assertTrue(client.verify_installation())
            self.assertEqual(call.call_args.args[0], '/repos/shelterconnect-app-2026/backend/installation')
        for change in ({'id': 999}, {'app_id': 999}, {'suspended_at': '2026-12-03'},
                       {'permissions': {'contents': 'write', 'actions': 'read'}}):
            with self.subTest(change=change), patch.object(client, 'app_jwt', return_value='test-jwt'), patch.object(auth, 'call', return_value={**valid, **change}), self.assertRaises(RuntimeError):
                client.verify_installation()

    def token_response(self):
        return {'token': 'test-only-installation-token', 'expires_at': '2099-01-01T00:00:00Z',
                'permissions': {'contents': 'read', 'actions': 'read', 'metadata': 'read'},
                'repositories': [{'id': 1450170419}]}

    def test_minted_token_requests_one_org_repository_read_only_and_is_reused(self):
        client = auth.InstallationAuth(self.config)
        with patch.object(client, 'app_jwt', return_value='test-jwt'), patch.object(auth, 'call', return_value=self.token_response()) as call:
            self.assertEqual(client.get_token(), 'test-only-installation-token')
            self.assertEqual(client.get_token(), 'test-only-installation-token')
            call.assert_called_once_with('/app/installations/456/access_tokens', 'test-jwt', 'POST',
                {'repository_ids': [1450170419], 'permissions': {'contents': 'read', 'actions': 'read'}})

    def test_broader_repo_scope_write_permissions_and_expired_tokens_are_rejected(self):
        changes = [{'repositories': [{'id': 1374840283}]}, {'repositories': [{'id': 1450170419}, {'id': 1}]},
                   {'permissions': {'contents': 'read', 'actions': 'write'}},
                   {'permissions': {'contents': 'read', 'actions': 'read', 'administration': 'read'}},
                   {'expires_at': '2000-01-01T00:00:00Z'}, {'token': 'invalid token'}]
        for change in changes:
            client = auth.InstallationAuth(self.config)
            with self.subTest(change=list(change)), patch.object(client, 'app_jwt', return_value='test-jwt'), patch.object(auth, 'call', return_value={**self.token_response(), **change}), self.assertRaises(RuntimeError):
                client.get_token()

    def test_authenticated_api_redirect_is_not_followed(self):
        seen = []
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def do_GET(self):
                seen.append(self.path)
                self.send_response(302)
                self.send_header('Location', '/redirect-target')
                self.end_headers()
        server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with patch.object(auth, 'BASE', 'http://127.0.0.1:'+str(server.server_port)), self.assertRaisesRegex(RuntimeError, 'HTTP 302') as failure:
                auth.call('/source', 'test-only-bearer')
            self.assertEqual(seen, ['/source'])
            self.assertNotIn('test-only-bearer', str(failure.exception))
        finally:
            server.shutdown()
            server.server_close()
            thread.join()


if __name__ == '__main__': unittest.main()
