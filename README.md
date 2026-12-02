# IMDTravel — Tolerância a Falhas (Partes 1 e 2)

Orquestrador de compra de passagens (`POST /buyTicket`) para a disciplina de Tolerância a Falhas (DIMAp/UFRN). AirlinesHub, Exchange e Fidelity são as imagens `gibeonufrn/imdtravel-*`, tratadas como caixas-pretas. Java 21, sem dependências externas (`com.sun.net.httpserver` e `java.net.http.HttpClient`).

| Tag | Conteúdo |
| --- | --- |
| `BASELINE` | Parte 1: sem nenhuma proteção (sem timeout, retry, fallback ou cache) |
| `FAULT-TOLERANT` | Parte 2: esta versão |

## Como subir

```
docker compose up -d --build --wait
curl http://localhost:8080/health
curl -i -H 'Content-Type: application/json' \
     -d '{"flight":"IMD100","day":"2026-12-01","user":"ana"}' \
     http://localhost:8080/buyTicket
curl http://localhost:8080/sales
curl http://localhost:8080/unconfirmed
```

Parar: `docker compose down` (mantém vendas e fila de bônus no volume `sales-data`) ou `docker compose down -v`.

As dependências usam as imagens com tag `parte2` e todas as falhas desligadas. Para ligar uma falha, recrie a dependência e reinicie o IMDTravel (veja `FALHAS.md` do repositório da disciplina):

```
FAULT_SELL_P=1 FAULT_SELL_TTL_SEC=5 docker compose up -d --wait airlineshub
docker compose restart imdtravel
```

## Como rodar os testes

1. Com o sistema real (scripts do repositório da disciplina, copiados para esta pasta):
   ```
   ./testes.sh
   ./cenario.sh normal
   ./cenario.sh tempo | omissao | resposta | crash
   ```
2. Propriedades P1 a P7, automatizadas com serviços simulados que reproduzem as quatro falhas (JDK 21 e Python 3):
   ```
   mkdir out && javac -d out src/imdtravel/*.java
   IMDTRAVEL_CLASSES=out python3 tests/run_parte2.py
   ```
   Saída em `tests/evidencias/parte2/` (`resultado.txt` e um log JSON por cenário).

Evidências do ponto de partida (BASELINE sob falha, com o `cenario.sh`): `tests/evidencias/baseline/`.

Com a tolerância ligada, o item 7 de `./testes.sh --com-falhas` (Fidelity parado devolve 500) deixa de valer por projeto: agora a compra devolve 201 com `bonus-deferred` e o bônus é creditado quando o Fidelity volta.

## Contrato da resposta

| Status | Quando |
| --- | --- |
| 201 | Venda confirmada pelo AirlinesHub (`degraded` e `degradations` sempre presentes) |
| 200 | Não é possível saber se a venda aconteceu (`"status":"unconfirmed"`) |
| 409 | Esgotado (`sold-out`) |
| 404 / 400 | Voo inexistente / pedido inválido |
| 503 | Nada foi vendido: dependência indisponível, sem preço, sem tempo (`airlineshub-unavailable`, `price-unavailable`, `deadline`) |

Valores de `degradations`:

| Valor | Significado |
| --- | --- |
| `flight-price-from-cache` | `/flight` lento ou fora: preço do cache (preço do par é determinístico) |
| `exchange-rate-from-cache` | `/convert` inválido ou fora: última taxa válida, com idade ≤ `RATE_MAX_AGE_S` |
| `exchange-rate-default` | Sem taxa válida e jovem: taxa padrão `RATE_FALLBACK` |
| `bonus-deferred` | Bônus não creditado na hora; fica na fila durável e é entregue depois |
| `sale-unconfirmed` | Resposta do `/sell` perdida: a venda pode ter acontecido |

`GET /sales` lista só vendas confirmadas (com `degraded` e `degradations`). `GET /unconfirmed` lista as incertas. `GET /health` informa o estado dos disjuntores e a fila de bônus.

## Estratégias adotadas e parâmetros

Prazo interno de cada compra: `TOTAL_BUDGET_MS − SAFETY_MARGIN_MS` = 4700 ms, contado da chegada. Todo timeout é limitado pelo tempo que resta.

| Parâmetro | Padrão | Justificativa |
| --- | --- | --- |
| `TOTAL_BUDGET_MS` | 5000 | Prazo da especificação (P1) |
| `SAFETY_MARGIN_MS` | 300 | Folga para montar e enviar a resposta |
| `CONNECT_TIMEOUT_MS` | 500 | Dentro da rede do compose, conexão leva ms; recusa ou ausência aparece rápido |
| `FLIGHT_TIMEOUT_MS` | 700 | Com preço em cache não vale esperar; `/flight` normal respondeu em 3 a 95 ms |
| `FLIGHT_HARD_TIMEOUT_MS` | 15000 | Teto da chamada em segundo plano, para respostas tardias alimentarem o cache |
| `CONVERT_TIMEOUT_MS` / `CONVERT_ATTEMPTS` | 400 / 2 | `/convert` normal respondeu em 4 a 14 ms; Resposta com `p < 1` é sorteada por requisição, então uma segunda tentativa costuma acertar |
| `SELL_TIMEOUT_MS` | 1400 | `/sell` leva 300 a 900 ms; 500 ms de folga. Na Omissão a resposta nunca vem, então esperar mais não ajuda |
| `BONUS_TIMEOUT_MS` | 700 | Tentativa na hora; se falhar, vai para a fila |
| `OUTBOX_TIMEOUT_MS` / `OUTBOX_INTERVAL_MS` | 3000 / 1000 | Tentativas em segundo plano, sem prazo de cliente |
| `BREAKER_FAILURES` / `BREAKER_OPEN_MS` | 3 / 5000 | Três falhas seguidas abrem; a cada 5 s uma chamada de prova |
| `RATE_MIN` / `RATE_MAX` | 5.00 / 6.00 | Faixa garantida pelo contrato do Exchange |
| `RATE_MAX_AGE_S` | 120 | A taxa anda no máximo 0,3% a cada 10 s: em 2 min o desvio é de até 3,6% |
| `RATE_REFRESH_MS` | 5000 | Mantém o cache de taxa jovem enquanto o Exchange responde |
| `RATE_FALLBACK` | 5.50 | Taxa inicial do Exchange, centro da faixa: erro máximo de 9,1% |
| `PRICE_MAX_AGE_S` | 3600 | Preço do par é determinístico; o limite só evita guardar dado para sempre |
| `PRICE_PREFETCH_S` | 300 | Pré-carrega e renova os preços do catálogo |

## Rastreabilidade

Nomes de padrões conforme as aulas 07 a 09 (confira com o catálogo antes de entregar).

| Falha tolerada | Estratégia adotada (padrão do catálogo) | Onde está no código | Teste que demonstra |
| --- | --- | --- | --- |
| P1 prazo total | Timeout em toda chamada, com prazo total repartido (cada timeout limitado ao que resta) | `Config`, `Main.Ctx.rem()`, `Remote` (timeout por requisição) | `run_parte2.py` cenários `s2-p1-prazo`, `s2b-p1-frio`, `s4-omissao`, `s5-crash` |
| P2 nenhum valor inválido | Complete Parameter Checking: taxa só passa se numérica e em [5,6]; Limit Retries (2 tentativas) | `Cache.validRate`, `Main.liveRate`, guarda em `Main.process` | `s3-p2-resposta` |
| P3 no máximo um assento | Nunca repetir o `/sell` (sem idempotência no AirlinesHub) | `Main.sell` (uma chamada, sem laço) | `s4-omissao` (`/sell` por cid ≤ 1) |
| P4 resposta honesta | Error Containment Barrier: erro de `/sell` sem resposta vira 200 `unconfirmed`; 201 só com 201 do hub | `Main.sell`, `Main.unconfirmed` | `s4-omissao`, `s1-normal` |
| P5 Fidelity não essencial | Fila durável (outbox em arquivo) com reentrega; checagem em `/points` antes de repetir um envio incerto | `Outbox`, passo do bônus em `Main.process` | `s5-crash`, `s5b-bonus-ambiguo` |
| P6 compra possível sob Tempo e Resposta | Cache com idade máxima, taxa padrão como último recurso, pré-carga; resposta tardia alimenta o cache | `Cache`, `Main.price`, `Main.prefetchPrices`, `Main.refreshRate` | `s3-p2-resposta`, `s6-tempo`, `s6b-tempo-frio` |
| P7 falha rápida e volta sozinha | Circuit Breaker (contador de falhas com meia-abertura), um por dependência | `Breaker`; `Dockerfile` (`networkaddress.cache.ttl=5`) | `s4-omissao`, `s5-crash`, `s6-tempo` |

## Limites conhecidos

- Venda incerta (`sale-unconfirmed`) não é reconciliada depois e não gera bônus: não há como saber se o assento foi vendido.
- Sem preço em cache e com `/flight` lento por mais de cerca de 3,2 s, a compra devolve 503 (`price-unavailable`) sem vender. A pré-carga reduz esse caso.
- `exchange-rate-default` pode errar até 9,1%; só entra quando não há taxa válida e jovem.
- Se o `/points` do Fidelity não trouxer o `X-Correlation-Id` do bônus, a checagem anti-duplicata não encontra nada e a reentrega vira "pelo menos uma vez" nesse caso raro (envio incerto).
- Na meia-abertura do disjuntor do `/sell`, a chamada de prova pode consumir um assento (uma por `BREAKER_OPEN_MS`).

## Estrutura

| Caminho | Conteúdo |
| --- | --- |
| `src/imdtravel/Main.java` | endpoints e orquestração das compras |
| `src/imdtravel/Remote.java` | cliente HTTP assíncrono, classificação de falhas, log das chamadas |
| `src/imdtravel/Breaker.java`, `Cache.java`, `Outbox.java`, `Config.java` | disjuntor, caches, fila de bônus, parâmetros |
| `src/imdtravel/Sales.java`, `Log.java`, `Json.java` | registros em arquivo, log JSON, JSON |
| `tests/run_parte2.py`, `tests/mocks.py` | testes das propriedades com injeção de falhas simulada |
| `tests/evidencias/` | `baseline/` (Parte 1 sob falha) e `parte2/` (nova versão) |

## Entrega

```
git tag FAULT-TOLERANT
git push origin FAULT-TOLERANT
```

A tag `BASELINE` não pode ser movida nem apagada.
