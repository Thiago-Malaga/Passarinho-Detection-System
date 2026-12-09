#Esse codigo é responsável pelo download de canto de passaros do xenocanto
#usa a api deles mesmo

#recebe um arquivo json com a seguinte estrutura:

#{
#    "aves": [
#        {
#            "pasta": "nome_da_pasta",
#            "nome_cientifico": "Nome Científico da Ave",
#            "quantidade": 15
#        },
#        ...
#    ]
#}


import os
import sys
import json
import time
import requests
import librosa
import soundfile as sf
import numpy as np

#chave da api do xenocanto
API_KEY = ""


#define a frequencias de amostragem e a duração maxima do audio
FS_ALVO = 44100
DURACAO_MAX_S = 15.0  # recorta trechos muito longos para agilizar o banco

QTD_TESTE = 4 #define quantos vao ser usados para o testes
DIR_REFERENCIAS = os.path.join("export", "referencias")


#Salva o primeiro audio de cada especie como referencia
#que sera usada para tocar o audio no app
def salvar_referencia(pasta_especie: str, dir_banco: str):
    """Salva 1 áudio de referência (o primeiro/melhor q:A) em ./export/referencias/<pasta_especie>.wav."""
    os.makedirs(DIR_REFERENCIAS, exist_ok=True)
    destino_ref = os.path.join(DIR_REFERENCIAS, f"{pasta_especie}.wav")
    if os.path.exists(destino_ref):
        return

    arquivos_banco = sorted(f for f in os.listdir(dir_banco) if f.endswith(".wav"))
    if arquivos_banco:
        origem = os.path.join(dir_banco, arquivos_banco[0])
        with open(origem, "rb") as f_orig, open(destino_ref, "wb") as f_dest:
            f_dest.write(f_orig.read())
        print(f"  [{pasta_especie}] Referência salva -> {destino_ref}")


# funcao que pega o arquivo json e carrega as especies de aves
#le conforme o formato definido no inicio do arquivo
def carregar_configuracao(caminho_arquivo):
    with open(caminho_arquivo, "r", encoding="utf-8") as arquivo:
        dados = json.load(arquivo)

    if "aves" not in dados or not isinstance(dados["aves"], list):
        raise ValueError("O arquivo deve conter uma lista chamada 'aves'.")

    especies = {}

    # Cada registro informa diretamente quantos audios devem ir para o banco.
    for registro in dados["aves"]:
        if not isinstance(registro, dict):
            raise ValueError("Cada registro deve ser um objeto JSON.")

        pasta = registro.get("pasta")
        cientifico = registro.get("nome_cientifico")
        quantidade = registro.get("quantidade")

        if not isinstance(pasta, str) or not pasta.strip():
            raise ValueError("Cada registro precisa de uma pasta válida.")

        if not isinstance(cientifico, str) or not cientifico.strip():
            raise ValueError("Cada registro precisa de um nome científico válido.")

        if isinstance(quantidade, bool) or not isinstance(quantidade, int) or quantidade <= 0:
            raise ValueError(
                f"A quantidade da pasta '{pasta}' deve ser um número inteiro positivo."
            )

        pasta = pasta.strip()
        cientifico = cientifico.strip()

        # Verifica se o nome científico tem gênero e espécie.
        if len(cientifico.split()) < 2:
            raise ValueError(
                f"O nome científico '{cientifico}' precisa conter gênero e espécie."
            )

        if pasta not in especies:
            especies[pasta] = {
                "nome_cientifico": cientifico,
                "quantidade": quantidade
            }
        else:
            if especies[pasta]["nome_cientifico"] != cientifico:
                raise ValueError(
                    f"A pasta '{pasta}' está associada a espécies diferentes."
                )

            # Se a mesma espécie aparecer em mais de um registro, soma as quantidades.
            especies[pasta]["quantidade"] += quantidade

    if not especies:
        raise ValueError("O arquivo não possui registros de aves.")

    return especies


# funcao que baixa os audios do xenocanto 
#usa a api deles para pegar os audios
#baixa apenas os audios que ainda nao foram baixados
def baixar_especie(pasta_especie: str, nome_cientifico: str, qtd_banco: int):

    #cria as pastas para o banco e para o teste
    dir_banco = f"dataset/banco/{pasta_especie}"
    dir_teste = f"dataset/teste/{pasta_especie}"
    os.makedirs(dir_banco, exist_ok=True)
    os.makedirs(dir_teste, exist_ok=True)

    #verifica quantos audios ja existem nas pastas
    existentes_banco = {f for f in os.listdir(dir_banco) if f.endswith(".wav")}
    existentes_teste = {f for f in os.listdir(dir_teste) if f.endswith(".wav")}

    # verifica se ja existem audios suficientes para o banco e para o teste
    # se ja existem audios suficientes, ele nao baixa mais
    qtd_atual_banco = len(existentes_banco)
    qtd_atual_teste = len(existentes_teste)
    if qtd_atual_banco >= qtd_banco and qtd_atual_teste >= QTD_TESTE:
        print(
            f"  [{pasta_especie}] Já possui arquivos suficientes "
            f"({qtd_atual_banco} banco, {qtd_atual_teste} teste)."
        )
        return

    #define a quantidade total de audios que ele precisa baixar
    total_necessario = qtd_banco + QTD_TESTE
    url = "https://xeno-canto.org/api/3/recordings" #api do xenocanto para pegar os audios

    #separa o genero e a especie para a busca na api nova
    partes_nome = nome_cientifico.split()
    genero = partes_nome[0]
    especie = partes_nome[1]

    #parametros da busca, busca apenas audios do brasil com qualidade A
    params = {
        "query": f"gen:{genero} sp:{especie} cnt:Brazil q:A",
        "key": API_KEY,
        "per_page": 100
    }

    #faz a requisicao para a api do xenocanto para pegar os audios
    resp = requests.get(url, params=params, timeout=20)
    resp.raise_for_status()
    dados_resp = resp.json()

    #verifica se a api retornou algum erro
    if "error" in dados_resp:
        raise RuntimeError(f"Erro na API do Xeno-canto: {dados_resp.get('message', dados_resp['error'])}")

    gravacoes = dados_resp.get("recordings", [])

    # Se houver poucos audios q:A no Brasil, complementa com q:B
    if len(gravacoes) < total_necessario:
        params_b = {
            "query": f"gen:{genero} sp:{especie} cnt:Brazil q:B",
            "key": API_KEY,
            "per_page": 100
        }
        resp_b = requests.get(url, params=params_b, timeout=20)

        if resp_b.ok:
            gravacoes.extend(resp_b.json().get("recordings", []))

    ids_processados = set()

    #para cada gravacao ele verifica se ja existe na pasta
    #se nao existir ele baixa e converte para wav
    for rec in gravacoes:
        #verifica se ja existem audios suficientes para o banco e para o teste
        if qtd_atual_banco >= qtd_banco and qtd_atual_teste >= QTD_TESTE:
            break

        rec_id = rec.get("id")
        file_url = rec.get("file")

        #verifica se o id e a url do arquivo existem e se ja foi processado
        if not rec_id or not file_url or rec_id in ids_processados:
            continue

        ids_processados.add(rec_id)

        #checa se o arquivo ja existe no banco ou no teste
        nome_wav = f"xc_{rec_id}.wav"
        if nome_wav in existentes_banco or nome_wav in existentes_teste:
            continue

        #verifica se a url do arquivo comeca com // e adiciona https: no inicio
        if file_url.startswith("//"):
            file_url = "https:" + file_url

        #define a subpasta para salvar o arquivo, se ainda nao existem audios suficientes no banco
        #ele salva no banco, caso contrario ele salva no teste
        if qtd_atual_banco < qtd_banco:
            subpasta = "banco"
        else:
            subpasta = "teste"

        #como o arquivo final sera wav 
        #cria o caminho e define um temporario para o mp3 que sera baixado
        destino_wav = f"dataset/{subpasta}/{pasta_especie}/{nome_wav}"
        tmp_mp3 = f"tmp_{rec_id}.mp3"

        try:
            #faz a requisicao para baixar o arquivo mp3 do xenocanto
            audio_resp = requests.get(file_url, timeout=30)
            audio_resp.raise_for_status()

            #abri o arquivo temporario e escreve o conteudo do mp3 nele
            with open(tmp_mp3, "wb") as f:
                f.write(audio_resp.content)

            #converte para 44.1 kHz, mono, float32 e salva como PCM 16-bit assim como configurado
            y, _ = librosa.load(
                tmp_mp3,
                sr=FS_ALVO,
                mono=True,
                duration=DURACAO_MAX_S
            )

            if len(y) < FS_ALVO * 1.5:
                continue

            #normaliza pico suavemente para evitar sinais quase mudos
            #mesmo que o pico seja muito pequeno
            pico = np.max(np.abs(y))
            if pico > 1e-4:
                y = 0.9 * (y / pico)


            #salva o arquivo wav final com a frequencia de amostragem e o tipo de subamostragem definido
            sf.write(destino_wav, y, FS_ALVO, subtype="PCM_16")

            #atualiza a quantidade de audios baixados para o banco ou para o teste
            if subpasta == "banco":
                existentes_banco.add(nome_wav)
                qtd_atual_banco += 1
            else:
                existentes_teste.add(nome_wav)
                qtd_atual_teste += 1

            #atualiza a quantidade total de audios baixados e imprime o progresso
            total_atual = qtd_atual_banco + qtd_atual_teste
            print(
                f"  [{pasta_especie}] ({subpasta}) "
                f"({total_atual}/{total_necessario}) -> {destino_wav}"
            )

            time.sleep(0.3) #pausa de 0.3 segundos entre os downloads para evitar sobrecarga no servidor

        except Exception as e:
            print(f"  Falha em xc_{rec_id}: {e}")

        finally:
            #remove o arquivo temporario mp3 se ele existir
            if os.path.exists(tmp_mp3):
                os.remove(tmp_mp3)



    #verifica se a quantidade de audios baixados para o banco e para o teste 
    #eh menor que a quantidade desejada
    if qtd_atual_banco < qtd_banco or qtd_atual_teste < QTD_TESTE:
        print(
            f"  Aviso [{pasta_especie}]: encerrado com "
            f"{qtd_atual_banco}/{qtd_banco} no banco e "
            f"{qtd_atual_teste}/{QTD_TESTE} no teste."
        )


if __name__ == "__main__":

    if len(sys.argv) != 2:
        print("Uso: python pegue_o_pombo.py passaros.json")
        sys.exit(1)

    caminho_arquivo = sys.argv[1]
    if API_KEY == "":
        print("Erro: A chave da API do Xeno-canto não foi definida. Edite o arquivo para adicionar a chave.")
        sys.exit(1)
    try:
        especies = carregar_configuracao(caminho_arquivo)

        print("Iniciando download do dataset de aves via Xeno-canto...")

        for pasta, dados in especies.items():
            cientifico = dados["nome_cientifico"]
            qtd_banco = dados["quantidade"]

            print(f"\nBaixando: {pasta} ({cientifico})")
            print(f"Quantidade desejada para o banco: {qtd_banco}")

            baixar_especie(pasta, cientifico, qtd_banco)
            salvar_referencia(pasta, f"dataset/banco/{pasta}")

        print("\nConcluído! Verifique as pastas dataset/banco, dataset/teste e export/referencias.\n")

    except (OSError, json.JSONDecodeError, ValueError, RuntimeError) as e:
        print(f"\nErro na configuração: {e}")
        sys.exit(1)