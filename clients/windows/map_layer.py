"""AMap JS runs on a separate loopback origin with no desktop commands.
Only the camera enters the frame. Track vertices, labels and playback stay in React.
"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit
import re
import secrets
import threading
import urllib.request
import urllib.error

_PAGE = r"""<!doctype html>
<html lang="zh-CN"><meta charset="utf-8"><meta name="referrer" content="no-referrer">
<style>html,body,#map{width:100%;height:100%;margin:0;overflow:hidden}</style>
<div id="map"></div>
<script>
const report = state => parent.postMessage({layer:state}, "*");
window._AMapSecurityConfig = {serviceHost: location.origin + location.pathname + "service"};
let latest, map;
function draw() {
  if (!latest || !window.AMap) return;
  const {center, zoom} = latest;
  if (!map) {
    map = new AMap.Map("map",{center,zoom,viewMode:"2D",animateEnable:false,
      dragEnable:false,scrollWheel:false,rotateEnable:false,keyboardEnable:false,
      doubleClickZoom:false,zooms:[3,20],showIndoorMap:false,resizeEnable:true});
    map.on("complete",()=>report("ready"));
    map.on("error",()=>report("failed"));
  } else {
    map.setZoomAndCenter(zoom,center,true);
  }
}
addEventListener("message", e=>{
  if (e.source !== parent) return;
  const {center,zoom} = e.data || {};
  if (!Array.isArray(center) || center.length!==2 || !center.every(Number.isFinite) ||
      !Number.isFinite(zoom) || zoom<3 || zoom>20) return;
  latest = {center,zoom};
  try {draw()} catch {report("failed")}
});
report("waiting");
</script>
<script src="https://webapi.amap.com/maps?v=2.0&key=__PUBLIC_JS_KEY__"
onload="try{draw()}catch{report('failed')}" onerror="report('failed')"></script></html>"""


class MapLayer:
    """A private map-only listener. The SDK never receives the private API header."""
    def __init__(self, config, key):
        if not re.fullmatch(r"[A-Za-z0-9_-]{10,128}", key):
            raise ValueError("高德地图未配置")
        self._base = config["private_url"].rstrip("/")
        self._auth = config["private_token"]
        self._prefix = "/" + secrets.token_urlsafe(24) + "/"
        self._page = _PAGE.replace("__PUBLIC_JS_KEY__", key).encode()
        owner = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                owner.respond(self)

            do_POST = do_GET

        self._server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self._host = "127.0.0.1:" + str(self._server.server_port)
        self.url = "http://" + self._host + self._prefix
        threading.Thread(target=self._server.serve_forever, args=(0.1,), daemon=True).start()

    def close(self):
        self._server.shutdown()
        self._server.server_close()

    def respond(self, handler):
        parsed = urlsplit(handler.path)
        if handler.headers.get("Host") != self._host or not parsed.path.startswith(self._prefix):
            return handler.send_error(404)
        path = parsed.path[len(self._prefix):]
        if not path and handler.command == "GET":
            content, media = self._page, "text/html; charset=utf-8"
        elif re.fullmatch(r"service/(v3/log/init|v4/map/styles(?:/[a-zA-Z0-9_-]+)*)", path):
            try:
                count = int(handler.headers.get("Content-Length", 0))
                if not 0 <= count <= 65536 or len(parsed.query) > 8192:
                    return handler.send_error(413)
                body = handler.rfile.read(count) if handler.command == "POST" else None
                target = self._base + "/_AMapService/" + path[len("service/"):]
                if parsed.query:
                    target += "?" + parsed.query
                req = urllib.request.Request(target, data=body, headers={
                    "X-Token": self._auth,
                    "Content-Type": handler.headers.get_content_type(),
                })
                opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoRedirect())
                with opener.open(req, timeout=10) as response:
                    content = response.read(2_000_000)
                    media = response.headers.get_content_type()
            except (ValueError, OSError, urllib.error.URLError):
                return handler.send_error(502)
        else:
            return handler.send_error(404)
        handler.send_response(200)
        handler.send_header("Content-Type", media)
        handler.send_header("Content-Length", str(len(content)))
        handler.send_header("Cache-Control", "no-store")
        handler.send_header("Referrer-Policy", "no-referrer")
        handler.end_headers()
        handler.wfile.write(content)


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None
