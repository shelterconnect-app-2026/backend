"""Short-lived GitHub App installation credentials for one release repository."""
import base64
import datetime
import json
import pathlib
import subprocess
import time
import urllib.error
import urllib.request

BASE = 'https://api.github.com'
REPO = 'shelterconnect-app-2026/backend'
REPO_ID = 1450170419
OPENSSL = '/usr/bin/openssl'


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def encoded(data):
    return base64.urlsafe_b64encode(json.dumps(data, separators=(',', ':')).encode()).rstrip(b'=').decode()


def call(path, bearer, method='GET', body=None):
    if not path.startswith('/') or path.startswith('//'):
        raise ValueError('Unexpected GitHub API path')
    data = None if body is None else json.dumps(body, separators=(',', ':')).encode()
    headers = {'Authorization': 'Bearer ' + bearer, 'Accept': 'application/vnd.github+json',
               'User-Agent': 'ShelterConnect-GitHubAppDeploy/1', 'X-GitHub-Api-Version': '2022-11-28'}
    if data is not None:
        headers['Content-Type'] = 'application/json'
    req = urllib.request.Request(BASE + path, data=data, method=method, headers=headers)
    opener = urllib.request.build_opener(NoRedirect(), urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=30) as response:
            return json.loads(response.read(8 * 1024 * 1024))
    except urllib.error.HTTPError as error:
        code = error.code
        error.close()
        raise RuntimeError('GitHub App API HTTP ' + str(code) + ' at ' + path.split('?')[0]) from None


class InstallationAuth:
    def __init__(self, config_path):
        config_path = pathlib.Path(config_path)
        if config_path.is_symlink() or config_path.stat().st_mode & 0o077:
            raise RuntimeError('GitHub App config must be private and not a symbolic link')
        cfg = json.loads(config_path.read_text())
        if set(cfg) != {'app_id', 'installation_id', 'private_key_path', 'repository', 'repository_id'}:
            raise RuntimeError('Unexpected GitHub App config fields')
        if type(cfg['app_id']) is not int or cfg['app_id'] <= 0 or type(cfg['installation_id']) is not int or cfg['installation_id'] <= 0:
            raise RuntimeError('Invalid GitHub App identifiers')
        if cfg['repository'] != REPO or cfg['repository_id'] != REPO_ID:
            raise RuntimeError('Unexpected GitHub App repository')
        key = pathlib.Path(cfg['private_key_path'])
        if key.is_symlink() or not key.is_file() or key.stat().st_mode & 0o077 or key.parent != config_path.parent:
            raise RuntimeError('GitHub App private key must be in the private config folder')
        self.app_id = cfg['app_id']
        self.installation_id = cfg['installation_id']
        self.key = key
        self._token = None
        self._expires = 0

    def app_jwt(self):
        now = int(time.time())
        content = encoded({'alg': 'RS256', 'typ': 'JWT'}) + '.' + encoded({'iat': now - 60, 'exp': now + 540, 'iss': str(self.app_id)})
        result = subprocess.run([OPENSSL, 'dgst', '-sha256', '-sign', str(self.key)], input=content.encode(), capture_output=True, timeout=15)
        if result.returncode or not result.stdout:
            raise RuntimeError('GitHub App private-key signing failed')
        return content + '.' + base64.urlsafe_b64encode(result.stdout).rstrip(b'=').decode()

    def verify_installation(self):
        installation = call('/repos/' + REPO + '/installation', self.app_jwt())
        if installation.get('id') != self.installation_id or installation.get('app_id') != self.app_id or installation.get('repository_selection') not in ('all', 'selected'):
            raise RuntimeError('GitHub App installation does not match the repository')
        if installation.get('suspended_at') is not None:
            raise RuntimeError('GitHub App installation is suspended')
        permissions = installation.get('permissions', {})
        if permissions.get('contents') != 'read' or permissions.get('actions') != 'read':
            raise RuntimeError('GitHub App requires Contents and Actions read-only permissions')
        return True

    def get_token(self):
        if self._token and time.time() < self._expires - 300:
            return self._token
        data = call('/app/installations/' + str(self.installation_id) + '/access_tokens',
                    self.app_jwt(), 'POST', {'repository_ids': [REPO_ID], 'permissions': {'contents': 'read', 'actions': 'read'}})
        token = data.get('token')
        if not isinstance(token, str) or not token or any(c.isspace() for c in token):
            raise RuntimeError('GitHub App returned an invalid installation token')
        expires = data.get('expires_at', '')
        try:
            expiration = datetime.datetime.fromisoformat(expires.replace('Z', '+00:00')).timestamp()
        except (ValueError, TypeError):
            raise RuntimeError('GitHub App returned no valid token expiry') from None
        if expiration < time.time() + 300:
            raise RuntimeError('GitHub App installation token expires too soon')
        permissions = data.get('permissions', {})
        if permissions.get('contents') != 'read' or permissions.get('actions') != 'read' or any(
            key not in ('contents', 'actions', 'metadata') or value != 'read' for key, value in permissions.items()
        ):
            raise RuntimeError('Unexpected GitHub App installation-token permissions')
        repositories = data.get('repositories', [])
        if len(repositories) != 1 or repositories[0].get('id') != REPO_ID:
            raise RuntimeError('Installation token repository scope differs')
        self._token, self._expires = token, expiration
        return token
