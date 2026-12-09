"""
gerar_bando_dados.py

Gera/exporta o banco de fingerprints. Nao realiza comparacao nem validacao.
Uso: python gerar_bando_dados.py
"""

import json
import os
import struct
import sys
from collections import defaultdict

import soundfile as sf

from dsp_core import ConfigDSP, extrair_fingerprint

#abre os arquivos de audio e gera o banco de dados de fingerprints
def carregar_wav_mono(caminho: str, fs_esperado: int):
    sinal, fs = sf.read(caminho, dtype="float32")
    if sinal.ndim > 1:
        sinal = sinal.mean(axis=1)
    if fs != fs_esperado:
        raise ValueError(f"Fs inválido em {caminho}: {fs} != {fs_esperado}")
    return sinal


#retorna uma lista ordenada com todos os arquivos wav de uma pasta
def listar_wavs(pasta):
    return sorted(a for a in os.listdir(pasta) if a.lower().endswith(".wav"))


def construir_e_exportar(cfg: ConfigDSP):
    pasta_banco = "dataset/banco"
    if not os.path.isdir(pasta_banco):
        raise FileNotFoundError(f"A pasta {pasta_banco} não foi encontrada.")

    os.makedirs("export", exist_ok=True)
    sos = cfg.gerar_sos()

    pastas_especies = sorted(
        nome for nome in os.listdir(pasta_banco)
        if os.path.isdir(os.path.join(pasta_banco, nome))
    )
    mapa_especies = {i: nome for i, nome in enumerate(pastas_especies)}

    gravacoes = []
    indice_hashes = defaultdict(list)

    # Para cada espécie, percorre os arquivos de áudio, extrai os fingerprints e constrói o índice.
    for especie_id, especie_nome in mapa_especies.items():
        pasta_especie = os.path.join(pasta_banco, especie_nome)
        
        for arquivo in listar_wavs(pasta_especie):
            caminho = os.path.join(pasta_especie, arquivo)
            sinal = carregar_wav_mono(caminho, cfg.fs)
            _, picos, hashes = extrair_fingerprint(sinal, cfg, sos)

            rec_id = len(gravacoes)
            gravacoes.append({
                "especie_id": especie_id,
                "especie_nome": especie_nome,
                "arquivo": arquivo,
                "num_picos": len(picos),
                "num_hashes": len(hashes),
            })

            # Guarda apenas os dados necessários ao formato binário do banco.
            for hash_audio, tempo_ancora in hashes:
                indice_hashes[int(hash_audio)].append(
                    (rec_id << 32) | int(tempo_ancora)
                )

    #metadados/configuração para que matching.py consiga reconstruir o índice.
    parametros = cfg.to_dict()
    parametros["especies"] = mapa_especies
    parametros["gravacoes"] = gravacoes
    with open("export/params.json", "w", encoding="utf-8") as arquivo:
        json.dump(parametros, arquivo, indent=2, ensure_ascii=False)

    #formata: AVES | num_chaves(u32) | hash(u32), count(u32), entradas(u64).
    with open("export/banco_aves.bin", "wb") as arquivo:
        arquivo.write(b"AVES")
        arquivo.write(struct.pack("<I", len(indice_hashes)))
        for hash_audio, entradas in indice_hashes.items():
            arquivo.write(struct.pack("<II", hash_audio, len(entradas)))
            if entradas:
                arquivo.write(struct.pack(f"<{len(entradas)}Q", *entradas))

    tamanho_kb = os.path.getsize("export/banco_aves.bin") / 1024.0
    print(
        f"Banco gerado: {len(gravacoes)} gravações, "
        f"{len(indice_hashes)} hashes únicos ({tamanho_kb:.1f} KB)."
    )
    return mapa_especies, gravacoes


if __name__ == "__main__":
    configuracao = ConfigDSP()
    print("Gerando banco de dados de fingerprints com os parâmetros padrão usando os arquivos de /dataset/banco.")
    if len(sys.argv) > 1:
        with open(sys.argv[1], "r", encoding="utf-8") as arquivo:
            configuracao.aplicar(json.load(arquivo))
        print(f"Parâmetros carregados de {sys.argv[1]}")

    construir_e_exportar(configuracao)
