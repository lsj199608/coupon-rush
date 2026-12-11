"""실행: 서비스 포트(메인 스레드) + 관리 포트(별도 스레드)를 한 프로세스에서.

uvicorn 은 메인 스레드에서만 종료 신호를 받는다 → 관리 서버는 daemon 스레드라 메인이 끝나면 함께 끝난다.
"""

from __future__ import annotations

import logging
import threading
from pathlib import Path

import uvicorn

from .api import create_management_app, create_service_app
from .config import Settings, load_dotenv
from .embedder import KO_SROBERTA, OnnxEmbedder
from .metrics import EmbeddingMetrics
from .service import EmbeddingService

# 작업 폴더 embedding-service/ 기준 ../infra/.env (Java 앱의 ../../infra/.env 와 같은 파일)
DOTENV = Path(__file__).resolve().parents[3] / "infra" / ".env"


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s [%(threadName)s] %(name)s - %(message)s")
    load_dotenv(DOTENV)
    settings = Settings.from_env()

    service = EmbeddingService(EmbeddingMetrics())
    service.load_in_background(lambda: OnnxEmbedder.load(KO_SROBERTA))

    management = uvicorn.Server(uvicorn.Config(
        create_management_app(service), host=settings.host, port=settings.management_port,
        log_level="warning", access_log=False))
    threading.Thread(target=management.run, name="management", daemon=True).start()

    uvicorn.run(create_service_app(service, settings.api_token), host=settings.host,
                port=settings.server_port, log_level="info", access_log=False)


if __name__ == "__main__":
    main()
