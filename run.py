from __future__ import annotations

import uvicorn

from app.config import load_config


def main() -> None:
    cfg = load_config()
    print(f"启动 WhatsApp 外贸双工实时翻译台: http://{cfg.server.host}:{cfg.server.port}")
    uvicorn.run(
        "app.web.server:app",
        host=cfg.server.host,
        port=cfg.server.port,
        reload=False,
    )


if __name__ == "__main__":
    main()
