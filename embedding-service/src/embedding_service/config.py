"""설정 — 환경변수에서 읽는다. 비밀값(토큰)은 infra/.env 하나로 관리 (Java 앱과 같은 파일)."""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

# 모델·버전은 코드(embedder.KO_SROBERTA)에 고정한다 — 모델마다 토크나이저·접두어·최대 길이가 달라 이름만 바꿔서는 안 되므로 환경변수로 두지 않는다.


@dataclass(frozen=True)
class Settings:
    api_token: str
    server_port: int = 8085
    management_port: int = 9085
    host: str = "0.0.0.0"

    @classmethod
    def from_env(cls) -> Settings:
        token = os.environ.get("EMBEDDING_API_TOKEN", "").strip()
        if not token:
            # 토큰 없이 뜨면 누구나 부를 수 있다 → 기동 실패 (Java 앱의 필수 비밀값과 같은 태도)
            raise SystemExit("EMBEDDING_API_TOKEN 이 비어 있습니다 — infra/.env 에 값을 넣으세요")
        return cls(
            api_token=token,
            server_port=int(os.environ.get("EMBEDDING_SERVER_PORT", "8085")),
            management_port=int(os.environ.get("EMBEDDING_MANAGEMENT_PORT", "9085")),
        )


def load_dotenv(path: Path) -> None:
    """KEY=VALUE 줄만 읽어 아직 없는 환경변수만 채운다 (이미 있는 값이 우선 — 컨테이너·k8s 는 환경변수로 준다).

    Spring 의 spring.config.import: optional:file:../../infra/.env 와 같은 역할. 파일이 없으면 아무것도 안 한다.
    """
    if not path.is_file():
        return
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key, value = key.strip(), value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        os.environ.setdefault(key, value)
