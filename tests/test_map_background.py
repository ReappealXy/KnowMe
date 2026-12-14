"""Private map pictures. Never contact AMap or a live user database in tests."""
import httpx
from fastapi.testclient import TestClient

from server.app.config import Settings
from server.app.main_private import create_private_app


def test_private_map_background(tmp_path, monkeypatch):
    cfg = Settings(data_dir=tmp_path, db_path=tmp_path / "test.db", backup_dir=tmp_path,
                   legacy_lifelog_db=None, private_token="private", amap_web_service_key="example")
    url = "/api/v1/map/background?lon=120.4321&lat=31.6543&zoom=13"
    auth = {"X-Token": "private"}
    with TestClient(create_private_app(cfg, start_worker=False)) as client:
        assert client.get(url).status_code == 401
        assert client.get(url.replace("13", "18"), headers=auth).status_code == 422
        external = httpx.Client.get
        calls = []

        def mock_get(self, endpoint, **kwargs):
            if self is client:
                return external(self, endpoint, **kwargs)
            assert endpoint == "https://restapi.amap.com/v3/staticmap"
            assert kwargs["params"]["location"] == "120.432100,31.654300"
            assert kwargs["params"]["size"] == "960*480"
            calls.append(1)
            content_type = "image/png" if len(calls) == 1 else "application/json"
            return httpx.Response(200, headers={"Content-Type": content_type}, content=b"test",
                                  request=httpx.Request("GET", endpoint))

        monkeypatch.setattr(httpx.Client, "get", mock_get)
        result = client.get(url, headers=auth)
        assert result.headers["Cache-Control"] == "no-store"
        assert result.json() == {"ok": True, "image": "data:image/png;base64,dGVzdA=="}
        assert client.get(url, headers=auth).status_code == 502
