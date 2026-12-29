"""test_copia_bd.py — deploy/copia-bd.sh con un docker y un mountpoint de mentira."""
from __future__ import annotations

import gzip
import os
import subprocess
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parents[3] / "deploy" / "copia-bd.sh"
COMPLETO = "echo 'CREATE TABLE vela;'; echo '-- Dump completed on 2026-12-29'"


def _copiar(tmp_path: Path, docker: str, montado: bool = True) -> tuple[int, list[Path]]:
    """Ejecuta el script con esos comandos falsos; devuelve (código de salida, ficheros en el destino)."""
    falsos = tmp_path / "bin"
    falsos.mkdir()
    for nombre, cuerpo in {"docker": docker, "mountpoint": f"exit {0 if montado else 1}"}.items():
        (falsos / nombre).write_text(f"#!/bin/sh\n{cuerpo}\n")
        (falsos / nombre).chmod(0o755)
    disco = tmp_path / "disco"
    proceso = subprocess.run([SCRIPT, disco], env={**os.environ, "PATH": f"{falsos}:{os.environ['PATH']}"},
                             capture_output=True, check=False)
    return proceso.returncode, sorted(disco.rglob("*.*"))


def test_la_copia_se_guarda_y_solo_quedan_las_30_ultimas(tmp_path):
    destino = tmp_path / "disco" / "Copias" / "cryptoapp"
    destino.mkdir(parents=True)
    for dia in range(1, 32):
        (destino / f"bottradingdb-2020-01-{dia:02d}.sql.gz").touch()

    codigo, copias = _copiar(tmp_path, COMPLETO)

    assert codigo == 0
    assert len(copias) == 30
    assert copias[0].name == "bottradingdb-2020-01-03.sql.gz"  # cayeron las dos más antiguas
    assert "CREATE TABLE vela" in gzip.decompress(copias[-1].read_bytes()).decode()


@pytest.mark.parametrize("docker", ["echo 'CREATE TABLE vela;'", f"{COMPLETO}; exit 2"])
def test_una_copia_a_medias_falla_y_no_deja_nada(tmp_path, docker):
    codigo, copias = _copiar(tmp_path, docker)

    assert codigo != 0
    assert copias == []


def test_sin_el_disco_montado_no_escribe_en_la_tarjeta(tmp_path):
    codigo, _ = _copiar(tmp_path, COMPLETO, montado=False)

    assert codigo == 1
    assert not (tmp_path / "disco").exists()
