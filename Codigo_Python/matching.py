"""
matching.py

Índice de hashes e identificação da espécie.

Ideia: em vez de procurar UMA gravação do banco com muitos votos alinhados (estilo Shazam,
que assume que a mesma execução se repete), cada hash da consulta "vota" nas espécies em que
ele aparece, com peso proporcional a quão discriminativo ele é. O alinhamento temporal vira
um complemento (alpha_alinhamento), não o critério único.
"""
import json
import math
import sys
import os
import struct
from collections import defaultdict
from functools import lru_cache

import numpy as np
import soundfile as sf

from dsp_core import (ConfigDSP, desempacotar_hash, empacotar_campos,
                      extrair_fingerprint)


@lru_cache(maxsize=2_000_000)
def _variantes(h: int, r: int, peso_viz: float):
    # pega os valores de frequencia inicial, diferenca de frequencia e tempo do hash
    f1, df, dt = desempacotar_hash(h)

    # adiciona o proprio hash com peso 1.0
    saida = [(h, 1.0)]

    # percorre as variacoes possiveis do primeiro campo de -r a r 
    for a in range(-r, r + 1):
        # percorre as variacoes possiveis do segundo campo
        for b in range(-r, r + 1):
            # percorre as variacoes possiveis do terceiro campo
            for c in range(-r, r + 1):
                # ignora a combinacao em que nenhum campo foi alterado
                if a == 0 and b == 0 and c == 0:
                    continue

                # cria uma variacao do hash somando os deslocamentos
                # cada campo pode aumentar ou diminuir dentro do limite definido
                f1v, dfv, dtv = f1 + a, df + b, dt + c

                # verifica se os campos continuam dentro dos limites permitidos
                if 0 <= f1v <= 511 and 0 <= dfv <= 511 and 0 <= dtv <= 127:

                    # empacota os campos alterados em um novo hash, variacoes tem um peso menor que o hash original
                    saida.append((empacotar_campos(f1v, dfv, dtv), peso_viz))

    # transforma a lista em uma tupla e retorna todas as variantes
    return tuple(saida)

class _Cor:
    ATIVO = sys.stdout.isatty() and not os.environ.get("NO_COLOR")
    RESET = "\033[0m" if ATIVO else ""
    NEGRITO = "\033[1m" if ATIVO else ""
    DIM = "\033[2m" if ATIVO else ""
    VERDE = "\033[32m" if ATIVO else ""
    VERMELHO = "\033[31m" if ATIVO else ""
    AMARELO = "\033[33m" if ATIVO else ""
    CIANO = "\033[36m" if ATIVO else ""


def _nome_curto(nome_especie: str, limite: int = 16) -> str:
    """Remove prefixo numérico ('0_bem_te_vi' -> 'bem_te_vi') e ajusta largura."""
    partes = nome_especie.split("_", 1)
    base = partes[1] if len(partes) == 2 and partes[0].isdigit() else nome_especie
    return base[:limite]


class IndiceAves:
    """Índice usado pela etapa de consulta/identificação."""

    def __init__(self, gravacoes, indice, n_especies, cfg: ConfigDSP):
        self.n_esp = int(n_especies)
        self.gravacoes = gravacoes
        self.indice = indice
        self._calcular_pesos(cfg)

    def _calcular_pesos(self, cfg: ConfigDSP):

        # guarda o id da especie de cada gravacao
        self.rec_esp = np.array(
            [g["especie_id"] for g in self.gravacoes],
            dtype=np.int64
        )

        # guarda a quantidade de hashes de cada gravacao
        self.rec_hashes = np.array(
            [g["num_hashes"] for g in self.gravacoes],
            dtype=np.float64
        )

        # conta quantas gravacoes existem em cada especie
        # usa pelo menos 1 para evitar divisao por zero
        n_rec_esp = np.maximum(
            np.bincount(
                self.rec_esp,
                minlength=self.n_esp
            ).astype(np.float64),
            1.0
        )

        # dicionario que vai guardar os pesos de cada hash
        self.vetor = {}

        # calcula o logaritmo da quantidade de especies
        # usado para normalizar a entropia
        log_k = math.log(self.n_esp) if self.n_esp > 1 else 1.0

        # percorre todos os hashes e suas ocorrencias no banco
        for h, entradas in self.indice.items():
            # pega os ids das gravacoes que possuem esse hash
            # remove repeticoes para contar cada gravacao uma vez
            recs = np.unique(np.fromiter(
                (e >> 32 for e in entradas),
                dtype=np.int64,
                count=len(entradas)
            ))

            # conta em quantas gravacoes de cada especie o hash aparece
            df = np.bincount(
                self.rec_esp[recs],
                minlength=self.n_esp
            ).astype(np.float64)

            # verifica se o hash aparece em gravacoes suficientes
            # se nao atingir o minimo, ele recebe peso zero
            if df.max() < cfg.min_rec_hash:
                self.vetor[h] = (np.zeros(self.n_esp), 0.0)
                continue

            # calcula a frequencia relativa do hash em cada especie
            # divide pela quantidade total de gravacoes da especie
            f = df / n_rec_esp

            # normaliza as frequencias para que a soma seja igual a 1
            distribuicao = f / f.sum()

            # seleciona apenas as especies onde o hash aparece
            # evita calcular logaritmo de zero
            nz = distribuicao > 0

            # calcula a entropia para medir como o hash esta distribuido
            # entropia alta significa que o hash aparece em varias especies
            entropia = -float(np.sum(
                distribuicao[nz] * np.log(distribuicao[nz])
            ))

            # calcula o quanto o hash ajuda a diferenciar as especies
            # valores maiores indicam um hash mais discriminativo
            info = max(0.0, 1.0 - entropia / log_k)

            # conta o total de gravacoes que possuem esse hash
            n = df.sum()

            # calcula o peso final considerando a informacao e a frequencia
            # o fator n/(n+1) reduz o peso de hashes pouco frequentes
            peso = info * n / (n + 1.0)

            # guarda a contribuicao do hash para cada especie
            # tambem guarda seu peso total para usar no alinhamento
            self.vetor[h] = (peso * distribuicao, peso)

    # ------------------------------------------------------------------
    def identificar(self, hashes, cfg: ConfigDSP, rejeitar: bool = True):
        K = self.n_esp
        n_q = len(hashes)
        vazio = {"pred": None, "ranking": [], "evidencia": 0.0, "margem": 0.0}
        if n_q == 0:
            return vazio

        # presença binária: uma frase repetida 20x na consulta não vale 20 votos
        unicos = {int(h) for h, _ in hashes}
        n_q = len(unicos)
        r, pv_viz = cfg.vizinhanca_hash, cfg.peso_vizinho
        usar_alinh = cfg.alpha_alinhamento > 0.0
        bag = np.zeros(K)
        votos = defaultdict(float)             # (rec_id, bin_offset) -> voto ponderado

        for h in unicos:
            for hv, pv in _variantes(h, r, pv_viz):
                reg = self.vetor.get(hv)
                if reg is not None:
                    bag += pv * reg[0]

        if usar_alinh:
            for h, t_q in hashes:
                for hv, pv in _variantes(int(h), r, pv_viz):
                    reg = self.vetor.get(hv)
                    if reg is None or reg[1] <= 0.0:
                        continue
                    for e in self.indice[hv]:
                        # // de Python = floor; no Kotlin usar Math.floorDiv
                        b = ((e & 0xFFFFFFFF) - int(t_q)) // cfg.q_offset
                        votos[(e >> 32, b)] += pv * reg[1]

        bag /= n_q
        evidencia = float(bag.sum())

        alinh = np.zeros(K)
        if votos:
            por_rec = {}
            for (rec, b), v in votos.items():
                v2 = v + votos.get((rec, b + 1), 0.0)       # une bins vizinhos de offset
                if v2 > por_rec.get(rec, 0.0):
                    por_rec[rec] = v2
            for rec, v in por_rec.items():
                s = v / math.sqrt(max(1.0, self.rec_hashes[rec]))
                e = self.rec_esp[rec]
                if s > alinh[e]:
                    alinh[e] = s

        def parte(x):
            s = x.sum()
            return x / s if s > 0 else x

        a = cfg.alpha_alinhamento
        final = (1.0 - a) * parte(bag) + a * parte(alinh)

        ordem = sorted(range(K), key=lambda i: (-final[i], i))
        ranking = [(i, float(final[i])) for i in ordem]
        margem = ranking[0][1] - ranking[1][1] if K > 1 else ranking[0][1]

        pred = ranking[0][0]
        if rejeitar and (evidencia < cfg.min_evidencia_rejeicao or margem < cfg.min_margem_rejeicao):
            pred = None
        return {"pred": pred, "ranking": ranking, "evidencia": evidencia, "margem": margem}


def identificar_audio(sinal, cfg: ConfigDSP, sos, indice: IndiceAves, rejeitar: bool = True):
    """Atalho: sinal -> fingerprint -> identificação. Retorna (resultado, n_picos, n_hashes)."""
    _, picos, hashes = extrair_fingerprint(sinal, cfg, sos)
    return indice.identificar(hashes, cfg, rejeitar), len(picos), len(hashes)


# ----------------------------------------------------------------------
# Carregamento do banco e validação dos áudios de teste
# ----------------------------------------------------------------------
def carregar_banco(caminho_params="export/params.json",
                   caminho_bin="export/banco_aves.bin"):
    """Carrega os arquivos produzidos por gerar_bando_dados.py."""
    with open(caminho_params, "r", encoding="utf-8") as arquivo:
        params = json.load(arquivo)

    cfg = ConfigDSP()
    cfg.aplicar({k: v for k, v in params.items() if hasattr(cfg, k)})
    mapa_especies = {int(k): v for k, v in params["especies"].items()}
    gravacoes = params["gravacoes"]

    indice = defaultdict(list)
    with open(caminho_bin, "rb") as arquivo:
        if arquivo.read(4) != b"AVES":
            raise ValueError("Arquivo de banco inválido: assinatura AVES ausente.")
        cabecalho = arquivo.read(4)
        if len(cabecalho) != 4:
            raise ValueError("Arquivo de banco incompleto.")
        (num_chaves,) = struct.unpack("<I", cabecalho)

        for _ in range(num_chaves):
            bloco = arquivo.read(8)
            if len(bloco) != 8:
                raise ValueError("Arquivo de banco truncado durante a leitura das chaves.")
            h, quantidade = struct.unpack("<II", bloco)
            dados = arquivo.read(8 * quantidade)
            if len(dados) != 8 * quantidade:
                raise ValueError("Arquivo de banco truncado durante a leitura das entradas.")
            indice[h].extend(struct.unpack(f"<{quantidade}Q", dados) if quantidade else ())

        if arquivo.read(1):
            raise ValueError("Arquivo de banco contém dados extras após a última chave.")

    for entradas in indice.values():
        if entradas and max(e >> 32 for e in entradas) >= len(gravacoes):
            raise ValueError("O banco referencia uma gravação inexistente.")

    modelo = IndiceAves(gravacoes, indice, len(mapa_especies), cfg)
    return cfg, modelo, mapa_especies


def carregar_wav_mono(caminho: str, fs_esperado: int) -> np.ndarray:
    sinal, fs = sf.read(caminho, dtype="float32")
    if sinal.ndim > 1:
        sinal = np.mean(sinal, axis=1)
    if fs != fs_esperado:
        raise ValueError(f"Fs inválido em {caminho}: {fs} != {fs_esperado}")
    return sinal


def listar_wavs(pasta):
    return sorted(a for a in os.listdir(pasta) if a.lower().endswith(".wav"))


def validar_no_teste(cfg, sos, indice, mapa_especies, pasta_teste="dataset/teste"):
    """Compara as gravações de teste com o banco e apresenta relatório detalhado."""
    if not os.path.isdir(pasta_teste):
        raise FileNotFoundError(f"A pasta {pasta_teste} não foi encontrada.")

    nome_para_id = {nome: esp_id for esp_id, nome in mapa_especies.items()}
    k = len(mapa_especies)
    confusao = np.zeros((k, k + 1), dtype=int)
    top3_por_esp = np.zeros(k, dtype=int)
    total_por_esp = np.zeros(k, dtype=int)

    registros = []
    for pasta_especie in sorted(os.listdir(pasta_teste)):
        dir_teste = os.path.join(pasta_teste, pasta_especie)
        if not os.path.isdir(dir_teste) or pasta_especie not in nome_para_id:
            continue
        real = nome_para_id[pasta_especie]

        for arquivo in listar_wavs(dir_teste):
            sinal = carregar_wav_mono(os.path.join(dir_teste, arquivo), cfg.fs)
            resultado, n_picos, n_hashes = identificar_audio(
                sinal, cfg, sos, indice, rejeitar=True
            )
            pred = resultado["pred"]
            ranking = resultado["ranking"]
            ids_rank = [esp for esp, _ in ranking]
            pos_real = ids_rank.index(real) + 1 if real in ids_rank else -1

            correto = pred == real
            em_top3 = 1 <= pos_real <= 3
            total_por_esp[real] += 1
            top3_por_esp[real] += int(em_top3)
            confusao[real, k if pred is None else pred] += 1

            registros.append({
                "arquivo": arquivo,
                "real": real,
                "pred": pred,
                "correto": correto,
                "em_top3": em_top3,
                "pos_real": pos_real,
                "ranking": ranking,
                "margem": resultado["margem"],
                "evidencia": resultado["evidencia"],
                "picos": n_picos,
                "hashes": n_hashes,
            })

    total = len(registros)
    if total == 0:
        print("\nNenhum áudio de teste encontrado.")
        return

    c = _Cor
    largura = 114
    print(f"\n{c.NEGRITO}{c.CIANO}{'═' * largura}{c.RESET}")
    print(f"{c.NEGRITO}  RELATÓRIO DE VALIDAÇÃO — {pasta_teste} ({total} áudios, {k} espécies){c.RESET}")
    print(f"{c.CIANO}{'═' * largura}{c.RESET}")

    cab = (
        f" {'Status':<6} │ {'Arquivo':<18} │ {'Espécie Real':<16} │ "
        f"{'Predição (Score)':<22} │ {'Pos':>3} │ {'Margem':>6} │ {'Evid.':>5} │ {'Top-3 (IDs)'}"
    )
    print(f"{c.NEGRITO}{cab}{c.RESET}")
    print(f"{'─' * largura}")

    especie_anterior = None
    for r in registros:
        if especie_anterior is not None and r["real"] != especie_anterior:
            print(f"{c.DIM}{'┄' * largura}{c.RESET}")
        especie_anterior = r["real"]

        if r["pred"] is None:
            tag = f"{c.AMARELO}REJ   {c.RESET}"
            pred_txt = f"{'rejeitado':<22}"
        elif r["correto"]:
            tag = f"{c.VERDE}OK    {c.RESET}"
            score_top1 = r["ranking"][0][1]
            pred_txt = f"{_nome_curto(mapa_especies[r['pred']], 14):<14} ({score_top1:.3f})"
        else:
            tag = f"{c.VERMELHO}ERRO  {c.RESET}"
            score_top1 = r["ranking"][0][1]
            pred_txt = f"{_nome_curto(mapa_especies[r['pred']], 14):<14} ({score_top1:.3f})"

        pos_txt = f"#{r['pos_real']}" if r["pos_real"] > 0 else "-"
        if r["pos_real"] == 1:
            pos_fmt = f"{c.VERDE}{pos_txt:>3}{c.RESET}"
        elif r["em_top3"]:
            pos_fmt = f"{c.AMARELO}{pos_txt:>3}{c.RESET}"
        else:
            pos_fmt = f"{c.VERMELHO}{pos_txt:>3}{c.RESET}"

        top3_fmt = " > ".join(
            f"{esp}:{_nome_curto(mapa_especies[esp], 7)}" for esp, _ in r["ranking"][:3]
        )

        print(
            f" {tag} │ {r['arquivo'][:18]:<18} │ {_nome_curto(mapa_especies[r['real']]):<16} │ "
            f"{pred_txt:<22} │ {pos_fmt} │ {r['margem']:>6.3f} │ {r['evidencia']:>5.2f} │ {top3_fmt}"
        )

    # --- Métricas globais e diagnóstico ---
    top1 = sum(int(r["correto"]) for r in registros)
    top3 = sum(int(r["em_top3"]) for r in registros)
    rejeitados = sum(int(r["pred"] is None) for r in registros)

    acertos = [r for r in registros if r["correto"]]
    erros = [r for r in registros if not r["correto"] and r["pred"] is not None]
    med_marg_ok = np.mean([r["margem"] for r in acertos]) if acertos else 0.0
    med_marg_err = np.mean([r["margem"] for r in erros]) if erros else 0.0
    med_evid_ok = np.mean([r["evidencia"] for r in acertos]) if acertos else 0.0
    med_evid_err = np.mean([r["evidencia"] for r in erros]) if erros else 0.0

    print(f"{c.CIANO}{'═' * largura}{c.RESET}")
    print(
        f" {c.NEGRITO}Acurácia Top-1:{c.RESET} {c.VERDE}{top1}/{total} ({100.0 * top1 / total:.1f}%){c.RESET}   │   "
        f"{c.NEGRITO}Acurácia Top-3:{c.RESET} {c.CIANO}{top3}/{total} ({100.0 * top3 / total:.1f}%){c.RESET}   │   "
        f"{c.NEGRITO}Rejeitados:{c.RESET} {rejeitados}/{total} ({100.0 * rejeitados / total:.1f}%)"
    )
    print(
        f" {c.NEGRITO}Margem média:{c.RESET}   acertos = {med_marg_ok:.3f} | erros = {med_marg_err:.3f}      │   "
        f"{c.NEGRITO}Evidência média:{c.RESET} acertos = {med_evid_ok:.2f} | erros = {med_evid_err:.2f}"
    )

    # --- Matriz de confusão ---
    print(f"\n{c.NEGRITO}Matriz de Confusão (linhas = real, colunas = previsto){c.RESET}")
    cab_mat = " " * 21 + "".join(f"{i:>4d}" for i in range(k)) + "  rej │  Top-1   Top-3"
    print(f"{c.DIM}{cab_mat}{c.RESET}")
    print(" " * 21 + "─" * (4 * k + 21))

    for i in range(k):
        celulas = []
        for j in range(k):
            v = confusao[i, j]
            if v == 0:
                celulas.append(f"{c.DIM}{'·':>4}{c.RESET}")
            elif i == j:
                celulas.append(f"{c.VERDE}{c.NEGRITO}{v:>4d}{c.RESET}")
            else:
                celulas.append(f"{c.VERMELHO}{v:>4d}{c.RESET}")

        v_rej = confusao[i, k]
        rej_str = f"{c.AMARELO}{v_rej:>5d}{c.RESET}" if v_rej > 0 else f"{c.DIM}{'·':>5}{c.RESET}"

        tot_i = max(1, total_por_esp[i])
        acc1_i = 100.0 * confusao[i, i] / tot_i
        acc3_i = 100.0 * top3_por_esp[i] / tot_i
        nome_linha = f"{i:>2d} {_nome_curto(mapa_especies[i], 16):<16}"
        print(f" {nome_linha} {''.join(celulas)}{rej_str} │ {acc1_i:>5.0f}%  {acc3_i:>5.0f}%")


if __name__ == "__main__":
    if 
    cfg, indice, mapa_especies = carregar_banco()
    validar_no_teste(cfg, cfg.gerar_sos(), indice, mapa_especies)
