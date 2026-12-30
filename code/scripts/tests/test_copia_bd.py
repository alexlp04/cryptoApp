"""test_copia_bd.py — deploy/copia-bd.sh con un docker y un stat de mentira, sobre una copia de deploy/."""
from __future__ import annotations

import gzip
import os
import shutil
import subprocess
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parents[3] / "deploy" / "copia-bd.sh"
COMPLETO = "echo 'CREATE TABLE vela;'; echo '-- Dump completed on 2026-12-29'"


def _copiar(tmp_path: Path, docker: str = COMPLETO, carpeta: Path | None = None, otro_disco: bool = True,
            env_file: str | None = None) -> subprocess.CompletedProcess[str]:
    """Ejecuta el script; `carpeta` llega por el entorno y `env_file` es el contenido de deploy/.env."""
    falsos = tmp_path / "bin"
    falsos.mkdir()
    # stat -L -c %d RUTA: lo que cuelga de "disco" está en el disco 2 si está montado; el resto, en el 1.
    stat = f'case "$4" in */disco*) echo {2 if otro_disco else 1};; *) echo 1;; esac'
    for nombre, cuerpo in {"docker": docker, "stat": stat}.items():
        (falsos / nombre).write_text(f"#!/bin/sh\n{cuerpo}\n")
        (falsos / nombre).chmod(0o755)
    deploy = tmp_path / "deploy"
    deploy.mkdir()
    shutil.copy(SCRIPT, deploy)
    if env_file is not None:
        (deploy / ".env").write_text(env_file)
    env = {**os.environ, "PATH": f"{falsos}:{os.environ['PATH']}"}
    env.pop("CRYPTOAPP_BACKUP_DIR", None)
    if carpeta is not None:
        env["CRYPTOAPP_BACKUP_DIR"] = str(carpeta)
    return subprocess.run([deploy / SCRIPT.name], env=env, capture_output=True, text=True, check=False)


def _marca(tmp_path: Path) -> Path:
    return tmp_path / "deploy" / "data" / "logs" / "ultima-copia"


def test_la_copia_se_guarda_deja_la_marca_y_solo_quedan_las_30_ultimas(tmp_path):
    destino = tmp_path / "disco" / "Copias" / "cryptoapp"
    destino.mkdir(parents=True)
    for dia in range(1, 32):
        (destino / f"bottradingdb-2020-01-{dia:02d}.sql.gz").touch()

    proceso = _copiar(tmp_path, carpeta=destino)

    copias = sorted(destino.iterdir())
    assert proceso.returncode == 0, proceso.stderr
    assert len(copias) == 30
    assert copias[0].name == "bottradingdb-2020-01-03.sql.gz"  # cayeron las dos más antiguas
    assert "CREATE TABLE vela" in gzip.decompress(copias[-1].read_bytes()).decode()
    assert _marca(tmp_path).exists()


def test_la_carpeta_se_lee_del_env_sin_ejecutarlo(tmp_path):
    (tmp_path / "disco").mkdir()
    destino = tmp_path / "disco" / "mis copias"
    env_file = f'DB_PASSWORD=$(touch {tmp_path}/ejecutado)\nCRYPTOAPP_BACKUP_DIR="{destino}"\r\n'

    proceso = _copiar(tmp_path, env_file=env_file)

    assert proceso.returncode == 0, proceso.stderr
    assert len(list(destino.iterdir())) == 1
    assert not (tmp_path / "ejecutado").exists()


@pytest.mark.parametrize("docker", ["echo 'CREATE TABLE vela;'", f"{COMPLETO}; exit 2"])
def test_una_copia_a_medias_falla_y_no_deja_nada(tmp_path, docker):
    destino = tmp_path / "disco"
    destino.mkdir()

    proceso = _copiar(tmp_path, docker, carpeta=destino)

    assert proceso.returncode != 0
    assert list(destino.iterdir()) == []
    assert not _marca(tmp_path).exists()


def test_sin_la_variable_falla_y_dice_cual_falta(tmp_path):
    proceso = _copiar(tmp_path, env_file="DB_USER=cryptoapp\n")

    assert proceso.returncode == 1
    assert "falta CRYPTOAPP_BACKUP_DIR" in proceso.stderr
    assert not _marca(tmp_path).exists()


def test_si_la_carpeta_no_se_puede_crear_falla(tmp_path):
    (tmp_path / "disco").write_text("un fichero donde debería ir una carpeta")

    proceso = _copiar(tmp_path, carpeta=tmp_path / "disco" / "copias")

    assert proceso.returncode == 1
    assert "no se puede crear" in proceso.stderr
    assert not _marca(tmp_path).exists()


def test_en_el_mismo_disco_que_deploy_no_copia(tmp_path):
    destino = tmp_path / "disco"
    destino.mkdir()

    proceso = _copiar(tmp_path, carpeta=destino, otro_disco=False)

    assert proceso.returncode == 1
    assert "mismo disco" in proceso.stderr
    assert list(destino.iterdir()) == []
    assert not _marca(tmp_path).exists()


def test_con_el_disco_desmontado_no_crea_carpetas_en_la_tarjeta(tmp_path):
    punto_de_montaje = tmp_path / "disco"
    punto_de_montaje.mkdir()  # la carpeta vacía que queda al desmontar

    proceso = _copiar(tmp_path, carpeta=punto_de_montaje / "Copias" / "cryptoapp", otro_disco=False)

    assert proceso.returncode == 1
    assert list(punto_de_montaje.iterdir()) == []
