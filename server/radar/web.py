"""Compact management UI served from the private API origin."""

from pathlib import Path

from fastapi.responses import FileResponse, Response


ASSETS = Path(__file__).resolve().parent / "web_assets"


def mount_management(app):
    headers = {
        "Content-Security-Policy": "default-src 'none'; script-src 'self'; style-src 'self'; "
                                   "connect-src 'self'; img-src 'self' blob:; form-action 'none'; frame-ancestors 'none'; base-uri 'none'",
        "Referrer-Policy": "no-referrer",
        "X-Content-Type-Options": "nosniff",
        "Cache-Control": "no-store",
    }

    @app.get("/", include_in_schema=False)
    def dashboard():
        return FileResponse(ASSETS / "index.html", media_type="text/html", headers=headers)

    @app.get("/management.css", include_in_schema=False)
    def stylesheet():
        return FileResponse(ASSETS / "management.css", media_type="text/css", headers=headers)

    @app.get("/management.js", include_in_schema=False)
    def script():
        return FileResponse(ASSETS / "management.js", media_type="text/javascript", headers=headers)

    @app.get("/favicon.ico", include_in_schema=False)
    def favicon():
        return Response(status_code=204, headers=headers)
