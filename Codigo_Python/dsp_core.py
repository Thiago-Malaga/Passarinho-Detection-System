#
#dsp_core.py 
#
#Núcleo de PDS do identificador de cantos de aves:
#filtro passa-banda causal -> STFT (Hann) -> whitening -> constelação de picos -> hashes.
#
#Mudanças em relação à versão 1 (resumo; detalhes na explicação entregue):
#   parâmetros duplicados removidos; constantes "escondidas" (//3 do df, 0.4 da atividade)
#   agora vivem no ConfigDSP e são exportadas para o params.json;
#   hash sem divisão de número negativo (df é deslocado por +df_max antes de dividir),
#   o que torna Python e Kotlin idênticos;
#   whitening opcional (subtrai a mediana temporal de cada bin) antes dos picos;
#   espectrograma e detecção de picos vetorizados (muito mais rápidos, mesma definição);
#   funções de desempacotar o hash (usadas pela consulta com vizinhança).

import copy

import numpy as np
from numpy.lib.stride_tricks import sliding_window_view
from scipy.ndimage import maximum_filter
from scipy.signal import butter, sosfilt

VERSAO_HASH = 2  # versao 2: df_q = (f2 - f1 + df_max) // q_df  (sempre >= 0)


class ConfigDSP:
    def __init__(self):
        # --- aquisição / STFT ---
        self.fs = 44100
        self.n_fft = 2048
        self.hop_length = 512
        self.f_low = 1000.0        # corte inferior (Hz): remove vento/tráfego
        self.f_high = 8500.0       # corte superior (Hz): cobre cantos de passeriformes
        self.filter_order = 4      # Butterworth ordem 4 passa-banda -> 4 seções biquad (SOS)

        # --- constelação ---
        self.usar_whitening = True   # subtrai a mediana temporal de cada bin (remove ruído estacionário)
        self.k_atividade = 0.4       # frame é "ativo" se pico_frame >= media + k*std dos picos dos frames
        self.viz_tempo = 2           # raio da vizinhança do máximo local (frames)
        self.viz_freq = 4            # raio da vizinhança do máximo local (bins)
        self.fator_limiar = 1.9      # limiar do frame = fator * media(banda) + piso
        self.piso_energia = 0.05
        self.max_picos_frame = 5

        # --- pareamento ---
        self.fan_out = 3
        self.dt_min = 1              # frames (~11,6 ms cada com hop 512)
        self.dt_max = 20             # ~232 ms
        self.df_max = 200            # bins (~21,5 Hz cada)

        # --- quantização do hash (tolerância biológica) ---
        self.q_freq = 8              # f1: 4 bins ~ 86 Hz
        self.q_df = 2                # delta de freq: 3 bins ~ 65 Hz
        self.q_tempo = 1             # dt: 2 frames ~ 23 ms

        # --- consulta / decisão ---
        self.min_rec_hash = 2        # hash só é confiável se aparece em >= N gravações DISTINTAS da mesma espécie
        self.vizinhanca_hash = 1     # 0 = só hash exato; 1 = também +-1 em cada campo (27 variantes)
        self.peso_vizinho = 0.5      # peso dos hashes vizinhos (o exato vale 1.0)
        self.alpha_alinhamento = 0.6 # 0 = só "saco de hashes"; >0 mistura o alinhamento temporal
        self.q_offset = 8            # largura do bin do deslocamento temporal (frames)
        self.min_evidencia_rejeicao = 0.0   # calibrar com ajustar_parametros.py / dados fora do banco
        self.min_margem_rejeicao = 0.0

        self.validar()

    # ------------------------------------------------------------------
    def validar(self):

        #verifica se os parâmetros estão dentro dos limites válidos
        if self.fs <= 0:
            raise ValueError("A frequência de amostragem deve ser positiva.")
        if self.n_fft < 4 or self.n_fft % 2 != 0:
            raise ValueError("n_fft deve ser par e maior ou igual a 4.")
        if self.hop_length <= 0:
            raise ValueError("hop_length deve ser positivo.")
        if not 0 < self.f_low < self.f_high < self.fs / 2:
            raise ValueError("A banda de frequência deve estar entre 0 e Nyquist.")
        if self.filter_order <= 0:
            raise ValueError("A ordem do filtro deve ser positiva.")
        if self.viz_tempo < 0 or self.viz_freq < 0:
            raise ValueError("Os raios de vizinhança não podem ser negativos.")
        if self.fator_limiar < 0 or self.piso_energia < 0 or self.k_atividade < 0:
            raise ValueError("Os parâmetros do limiar não podem ser negativos.")
        if self.max_picos_frame <= 0 or self.fan_out <= 0:
            raise ValueError("max_picos_frame e fan_out devem ser positivos.")
        if not 1 <= self.dt_min <= self.dt_max:
            raise ValueError("dt_min deve estar entre 1 e dt_max.")
        if self.df_max < 0:
            raise ValueError("df_max não pode ser negativo.")
        if self.q_freq <= 0 or self.q_df <= 0 or self.q_tempo <= 0 or self.q_offset <= 0:
            raise ValueError("Os passos de quantização devem ser positivos.")
        if self.min_rec_hash < 1:
            raise ValueError("min_rec_hash deve ser >= 1.")
        if self.vizinhanca_hash < 0 or not 0.0 <= self.alpha_alinhamento <= 1.0:
            raise ValueError("vizinhanca_hash >= 0 e 0 <= alpha_alinhamento <= 1.")

        # campos do hash: f1_q (9 bits) | df_q (9 bits) | dt_q (7 bits)
        bin_max = int(np.ceil(self.f_high * self.n_fft / self.fs))
        if bin_max // self.q_freq > 511:
            raise ValueError("f1_q não cabe em 9 bits: aumente q_freq ou reduza f_high.")
        if (2 * self.df_max) // self.q_df > 511:
            raise ValueError("df_q não cabe em 9 bits: aumente q_df ou reduza df_max.")
        if self.dt_max // self.q_tempo > 127:
            raise ValueError("dt_q não cabe em 7 bits: aumente q_tempo ou reduza dt_max.")

    def copiar(self):
        # Retorna uma cópia independente (deep copy) da configuração. Útil para testar variações de parâmetros.
        return copy.deepcopy(self)

    def aplicar(self, dic: dict):
        """Sobrescreve parâmetros a partir de um dicionário (ex.: melhor_config.json)."""
        for k, v in dic.items():
            if not hasattr(self, k):
                raise KeyError(f"Parâmetro desconhecido: {k}")
            setattr(self, k, v)
        self.validar()
        return self

    def gerar_sos(self) -> np.ndarray:
        # Retorna a matriz de seções biquad (sos) do filtro passa-banda causal. Tipo float64 para compatibilidade com sosfilt.
        self.validar()
        nyq = 0.5 * self.fs
        sos = butter(
            self.filter_order,
            [self.f_low / nyq, self.f_high / nyq],
            btype="bandpass",
            output="sos",
        )
        return sos.astype(np.float64)

    def to_dict(self) -> dict:
        self.validar()
        d = dict(vars(self))
        d["versao_hash"] = VERSAO_HASH
        d["bin_min"] = int(np.floor(self.f_low * self.n_fft / self.fs))
        d["bin_max"] = int(np.ceil(self.f_high * self.n_fft / self.fs))
        d["sos"] = self.gerar_sos().tolist()
        return d


# ----------------------------------------------------------------------
# Filtro e espectrograma
# ----------------------------------------------------------------------
def aplicar_filtro_causal(sinal: np.ndarray, sos: np.ndarray) -> np.ndarray:
    """Filtro IIR biquad causal (mesma equação do Kotlin)."""
    sinal = np.asarray(sinal, dtype=np.float64)
    if sinal.ndim != 1:
        raise ValueError("O sinal deve ser mono.")
    if not np.all(np.isfinite(sinal)):
        raise ValueError("O sinal contém valores inválidos (NaN ou infinito).")
    return sosfilt(sos, sinal).astype(np.float32)


def calcular_espectrograma(sinal_filtrado: np.ndarray, cfg: ConfigDSP) -> np.ndarray:
    """log(1 + |STFT|), janela de Hann periódica. Retorna (n_bins, n_frames)."""
    n_fft, hop = cfg.n_fft, cfg.hop_length
    n_bins = n_fft // 2 + 1
    if len(sinal_filtrado) < n_fft:
        return np.empty((n_bins, 0), dtype=np.float32)

    n = np.arange(n_fft, dtype=np.float64)
    janela = 0.5 * (1.0 - np.cos(2.0 * np.pi * n / n_fft))

    quadros = sliding_window_view(np.asarray(sinal_filtrado, dtype=np.float64), n_fft)[::hop]
    mag = np.abs(np.fft.rfft(quadros * janela, axis=1)).T   # (n_bins, n_frames)
    return np.log1p(mag).astype(np.float32)


def normalizar_espectrograma(spec: np.ndarray, cfg: ConfigDSP) -> np.ndarray:
    """Whitening: remove o piso de ruído estacionário de cada bin (mediana no tempo)."""
    if not cfg.usar_whitening or spec.shape[1] == 0:
        return spec
    piso = np.median(spec, axis=1, keepdims=True)
    return np.maximum(spec - piso, 0.0).astype(np.float32)


# ----------------------------------------------------------------------
# Constelação
# ----------------------------------------------------------------------
def extrair_picos(spec: np.ndarray, cfg: ConfigDSP) -> list:
    """
    Máximos locais (vizinhança (2*viz_freq+1) x (2*viz_tempo+1)) acima de um limiar por frame,
    apenas em frames ativos, no máximo max_picos_frame por frame. Retorna [(t, bin)] ordenado por t.
    A vizinhança é cortada nas bordas da banda/do sinal (igual à versão 1).
    """
    n_bins, n_frames = spec.shape
    if n_frames == 0:
        return []

    bin_min = max(1, int(np.floor(cfg.f_low * cfg.n_fft / cfg.fs)))
    bin_max = min(n_bins - 2, int(np.ceil(cfg.f_high * cfg.n_fft / cfg.fs)))
    banda = spec[bin_min:bin_max + 1, :]

    pico_frame = banda.max(axis=0)
    limiar_atividade = float(pico_frame.mean()) + cfg.k_atividade * float(pico_frame.std())
    ativo = pico_frame >= limiar_atividade

    limiar_frame = cfg.fator_limiar * banda.mean(axis=0) + cfg.piso_energia

    maximos = maximum_filter(
        banda,
        size=(2 * cfg.viz_freq + 1, 2 * cfg.viz_tempo + 1),
        mode="constant",
        cval=-np.inf,
    )
    mascara = (banda >= maximos) & (banda >= limiar_frame[None, :]) & ativo[None, :]

    picos = []
    for t in np.nonzero(mascara.any(axis=0))[0]:
        idx = np.nonzero(mascara[:, t])[0]
        vals = banda[idx, t]
        ordem = np.lexsort((idx, -vals))[: cfg.max_picos_frame]   # maior valor; empate: menor bin
        for k in ordem:
            picos.append((int(t), int(idx[k]) + bin_min))
    return picos

# ----------------------------------------------------------------------
# Hash
# ----------------------------------------------------------------------
def empacotar_campos(f1_q: int, df_q: int, dt_q: int) -> int:
    """[f1_q: 9 bits] | [df_q: 9 bits] | [dt_q: 7 bits]  (25 bits úteis)."""
    return (f1_q << 16) | (df_q << 7) | dt_q


def desempacotar_hash(h: int):
    return (h >> 16) & 0x1FF, (h >> 7) & 0x1FF, h & 0x7F


def empacotar_hash(f1: int, f2: int, dt: int, cfg: ConfigDSP) -> int:
    f1_q = int(f1) // cfg.q_freq
    df_q = (int(f2) - int(f1) + cfg.df_max) // cfg.q_df      # numerador sempre >= 0
    dt_q = int(dt) // cfg.q_tempo
    if not 0 <= f1_q <= 511 or not 0 <= df_q <= 511 or not 0 <= dt_q <= 127:
        raise ValueError(f"Campo do hash fora do intervalo: {f1_q}, {df_q}, {dt_q}")
    return empacotar_campos(f1_q, df_q, dt_q)


def gerar_hashes(picos: list, cfg: ConfigDSP) -> list:
    """Pares (âncora, alvo) -> [(hash, t_ancora)]."""
    hashes = []
    n = len(picos)
    for i in range(n):
        t1, f1 = picos[i]
        pareados = 0
        for j in range(i + 1, n):
            t2, f2 = picos[j]
            dt = t2 - t1
            if dt < cfg.dt_min:
                continue
            if dt > cfg.dt_max:
                break
            if abs(f2 - f1) <= cfg.df_max:
                hashes.append((empacotar_hash(f1, f2, dt, cfg), t1))
                pareados += 1
                if pareados >= cfg.fan_out:
                    break
    return hashes


def fingerprint_de_espectrograma(spec: np.ndarray, cfg: ConfigDSP):
    """spec (log1p da STFT) -> (picos, hashes). Usado pela busca de parâmetros com cache."""
    spec_n = normalizar_espectrograma(spec, cfg)
    picos = extrair_picos(spec_n, cfg)
    return picos, gerar_hashes(picos, cfg)


def extrair_fingerprint(sinal: np.ndarray, cfg: ConfigDSP, sos: np.ndarray):
    sinal_filt = aplicar_filtro_causal(sinal, sos)
    spec = calcular_espectrograma(sinal_filt, cfg)
    picos, hashes = fingerprint_de_espectrograma(spec, cfg)
    return spec, picos, hashes
