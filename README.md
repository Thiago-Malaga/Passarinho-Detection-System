# Passarinho-Detection-System
## Identificador de Cantos de Aves
### Pipeline de Processamento Digital de Sinais e Indexação — Python

# Criado por Gabriel Felipe Ferdinandi de Souza e Thiago André Mattos Málaga

Este repositório contém o pipeline offline em Python responsável pela coleta de gravações bioacústicas, extração de *fingerprints* espectrais, avaliação experimental e exportação dos artefatos binários utilizados pelo aplicativo Android [`PassarinhoDetectionSystem2`](#).

---

## Visão Geral da Arquitetura

O sistema implementa uma arquitetura de **Audio Fingerprinting Combinatório** adaptada para bioacústica, buscando garantir paridade numérica bit a bit entre o ambiente científico em Python e a implementação embarcada em Kotlin.

O pipeline está dividido em cinco etapas principais:

1. **Coleta e padronização dos áudios**
2. **Processamento Digital de Sinais (PDS)**
3. **Indexação e classificação**
4. **Otimização e avaliação experimental**
5. **Exportação dos dados para Android**

### 1. Coleta e Padronização — `pegue_o_pombo.py`

Responsável pelo download e pré-processamento das gravações disponibilizadas pelo [Xeno-canto](https://xeno-canto.org/).

- Download por meio da API v3 do Xeno-canto.
- Seleção de gravações realizadas no Brasil, com qualidade `A` ou `B`.
- Conversão para áudio mono, PCM de 16 bits e taxa de amostragem de 44,1 kHz.
- Recorte de duração máxima de 15 segundos.
- Normalização de pico.
- Geração automática dos áudios de referência em `export/referencias/`.

### 2. Núcleo de Processamento Digital de Sinais — `dsp_core.py`

Implementa a cadeia de processamento responsável pela extração das assinaturas acústicas.

| Etapa | Configuração |
|---|---|
| Filtro passa-banda | Butterworth de ordem 4, entre 1,0 e 8,5 kHz |
| Implementação do filtro | Cascata de seções de segunda ordem (SOS), em `Float64` |
| Transformada | STFT com janela de Hann periódica |
| Tamanho da FFT | \(N = 2048\) |
| Salto entre quadros | \(\text{hop} = 512\) |
| Compressão espectral | \(\ln(1 + \|X[k,m]\|)\) |
| Whitening espectral | Subtração da mediana temporal por bin |
| Detecção de atividade | VAD baseado em energia (\(\mu + 0,4\sigma\)) |
| Detecção de picos | Máximos locais em duas dimensões |
| Limite de picos | Até 5 picos por quadro |

O detector de picos utiliza um limiar adaptativo:

\[
\theta[t] = 1,9\mu_t + 0,05
\]

Após a identificação dos máximos locais, são realizados pareamentos combinatórios entre pontos âncora e pontos-alvo, com:

\[
\text{fan\_out} = 3
\]

Esses pareamentos geram *hashes* quantizados de 25 bits, utilizados na identificação das vocalizações.

### 3. Indexação e Classificação — `matching.py`

Responsável pela construção do índice invertido, comparação das assinaturas acústicas e classificação das gravações.

Principais características:

- **Índice invertido compacto:** utiliza uma tabela hash de 64 bits, empacotando o identificador da gravação e a posição temporal:

  \[
  (\text{rec\_id} \ll 32) \;|\; t_1
  \]

- **Busca tolerante:** pesquisa em uma vizinhança de \(\pm 1\) nos bins quantizados, absorvendo pequenas variações de *pitch* entre indivíduos.

- **Ponderação discriminativa por entropia de Shannon:** atribui pesos diferentes aos *hashes* de acordo com sua capacidade de distinguir espécies:

  \[
  w(h) = 1 - \frac{H(h)}{\ln K}
  \]

- **Fusão híbrida:** combina a abordagem Bag-of-Hashes com o alinhamento temporal quantizado, utilizando:

  \[
  \alpha = 0,6
  \qquad
  q_{\text{offset}} = 8
  \]

O resultado é um ranqueamento das espécies candidatas, permitindo obter as classificações Top-1 e Top-3.

### 4. Otimização e Avaliação — `ajustar_parametros.py` e `avaliar.py`

A otimização dos hiperparâmetros é realizada por meio de validação cruzada estratificada em duas dobras (*2-fold*), utilizando exclusivamente as gravações de `dataset/banco/`, sem acesso ao conjunto de teste.

A avaliação final é realizada separadamente em `dataset/teste/`, contemplando:

- Matriz de confusão.
- Acurácia Top-1.
- Acurácia Top-3.
- Margem entre as classificações.
- Evidência acumulada para cada espécie.

### 5. Exportação para Android — `exportar_android.py`

Serializa os dados necessários para a execução do sistema no aplicativo Android:

- `banco_aves.bin`: banco de dados binário contendo o índice utilizado pelo algoritmo de *matching*.
- `params.json`: hiperparâmetros do DSP e mapeamento dos identificadores das espécies.
- `referencias/`: gravações WAV de referência utilizadas para reprodução no aplicativo.

---

## Estrutura de Diretórios

```text
Projeto Final PDS/
│
├── passaros.json
│
├── pegue_o_pombo.py
├── dsp_core.py
├── matching.py
│
├── dataset/
│   ├── banco/
│   │   └── Gravações de referência/treinamento
│   │
│   └── teste/
│       └── Gravações isoladas para avaliação
│
└── export/
    ├── banco_aves.bin
    ├── params.json
    │
    └── referencias/
        └── Áudios WAV de referência por espécie
```

| Arquivo ou diretório | Função |
| `passaros.json` | Configuração das espécies e quantidades de gravações |
| `pegue_o_pombo.py` | Download e pré-processamento dos áudios |
| `dsp_core.py` | Cadeia de PDS, detecção de picos e geração de hashes |
| `matching.py` | Indexação, ponderação por entropia e classificação |
| `dataset/banco/` | Gravações de referência utilizadas na construção do banco |
| `dataset/teste/` | Gravações isoladas para avaliação |
| `export/` | Arquivos gerados para integração com o aplicativo, copiar seus conteúdos para a pasta assets do android studio |

---

## Requisitos e Instalação

Recomendado: **Python 3.10 ou superior**.

Instale as dependências principais:

```bash
pip install -r requirements.txt
```

> **Importante:** para realizar downloads por meio da API v3 do Xeno-canto, é necessário configurar uma chave de API na constante `API_KEY` de `pegue_o_pombo.py`.

---

## Guia de Execução

### 1. Configurar as espécies

Edite o arquivo `passaros.json`, informando as pastas de destino, os nomes científicos e as quantidades de gravações desejadas para cada espécie.

Exemplo:

```json
{
  "aves": [
    {
      "pasta": "00_bem_te_vi",
      "nome_cientifico": "Pitangus sulphuratus",
      "quantidade": 15
    }
  ]
}
```

### 2. Baixar e preparar o dataset

Execute:

```bash
python pegue_o_pombo.py passaros.json
```

Esse comando popula os diretórios `dataset/banco/` e `dataset/teste/`, além de criar os áudios de referência em `export/referencias/`.

### 3. Gerar o banco de dados

Execute:

```bash
python gerar_bando_dados.py
```

O programa gera o arquivo binario do banco, usado para a comparação entre os cantos, e os arquivos para exportação para o android studio.
Após a geração dos conteúdos da pasta `export` , copie o conteúdo do diretório `export/` para:

```text
app/src/main/assets/
```

O diretório deve conter:

```text
assets/
├── banco_aves.bin
├── params.json
└── referencias/
```


Execute:

```bash
python matching.py
```

O programa realiza a avaliação sobre `dataset/teste/` e apresenta os resultados de classificação, incluindo Top-1, Top-3, margem e evidência, além da matriz de confusão.

### 4. Avaliar o desempenho do Android
Por fim, execute o teste de paridade `ParidadeDspTest.kt` no projeto Android Studio para verificar a correspondência entre as implementações em Python e Kotlin.

---

## Resultados Experimentais

Os resultados obtidos nos diferentes cenários experimentais estão apresentados na tabela abaixo.

| Cenário | Espécies (K) | Amostras de teste (N) | Top-1 | Top-3 | Acaso (Top-1) |
|---|---:|---:|---:|---:|---:|
| Baseline (Shazam Rígido) | 8 | 32 | 3,1% | — | 12,5% |
| Pipeline Otimizado (8 espécies) | 8 | 32 | 56,2% | 90,6% | 12,5% |
| Pipeline Expandido (20 espécies) | 20 | 80 | 31,2% | 62,5% | 5,0% |

### Considerações sobre os resultados

- **Pipeline Otimizado:** apresentou acurácia Top-1 de 56,2% e Top-3 de 90,6% no cenário com oito espécies.
- **Pipeline Expandido:** manteve desempenho superior ao acaso, mesmo com o aumento do conjunto de espécies de 8 para 20.
- **Escalabilidade:** a expansão do banco de espécies aumenta a complexidade da classificação e evidencia desafios relacionados à similaridade acústica entre diferentes vocalizações.

---

## Tecnologias Utilizadas

| Tecnologia | Aplicação |
|---|---|
| Python | Desenvolvimento do pipeline científico |
| NumPy | Operações numéricas e processamento de matrizes |
| SciPy | Filtragem digital e processamento de sinais |
| Librosa | Análise e processamento de áudio |
| SoundFile | Leitura e escrita de arquivos WAV |
| Requests | Comunicação com a API do Xeno-canto |
| Kotlin | Implementação embarcada no aplicativo Android |
| Android Studio | Desenvolvimento e testes do aplicativo |

---
