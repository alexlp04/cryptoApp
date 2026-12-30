"""test_entrypoint.py — qué le pasa deploy/entrypoint.sh a la app según los secretos, con un java de mentira."""
from __future__ import annotations

import os
import subprocess
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parents[3] / "deploy" / "entrypoint.sh"


def _entorno_de_la_app(tmp_path: Path, claves: str) -> dict[str, str]:
    secretos = tmp_path / "secrets"
    secretos.mkdir()
    (secretos / "exchange").write_text(claves)
    guion = tmp_path / "entrypoint.sh"
    guion.write_text(SCRIPT.read_text().replace("/run/secrets", str(secretos)))
    java = tmp_path / "java"
    java.write_text("#!/bin/sh\nenv\n")
    java.chmod(0o755)
    salida = subprocess.run(["sh", guion], env={"PATH": f"{tmp_path}:{os.environ['PATH']}", "JAVA_OPTS": "-Xmx1g"},
                            capture_output=True, text=True, check=True).stdout
    return dict(linea.split("=", 1) for linea in salida.splitlines() if "=" in linea)


@pytest.mark.parametrize(("claves", "apunta_al_secreto"), [("", False), ("exchange=falso\n", True)])
def test_el_fichero_de_claves_solo_se_usa_si_tiene_algo(tmp_path, claves, apunta_al_secreto):
    entorno = _entorno_de_la_app(tmp_path, claves)

    esperado = str(tmp_path / "secrets" / "exchange") if apunta_al_secreto else None
    assert entorno.get("CRYPTOAPP_EXCHANGE_FILE") == esperado
