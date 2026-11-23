# IMDTravel — Parte 1

Implementação do orquestrador IMDTravel para a disciplina de Tolerância a Falhas. AirlinesHub, Exchange e Fidelity são as imagens publicadas `gibeonufrn/imdtravel-*`, tratadas como caixas-pretas.

Java 21, sem dependências externas (`com.sun.net.httpserver` e `java.net.http.HttpClient`).

## Como subir

```
docker compose up -d --build --wait
curl http://localhost:8080/health
curl -i -H 'Content-Type: application/json' \
     -d '{"flight":"IMD100","day":"2026-12-01","user":"ana"}' \
     http://localhost:8080/buyTicket
curl http://localhost:8080/sales
```

Parar: `docker compose down` (mantém o volume `sales-data`) ou `docker compose down -v` (apaga o registro de vendas).

## Como rodar o roteiro de testes

Teste automatizado local, com serviços simulados em Python (precisa de JDK 21 e Python 3):

```
mkdir out && javac -d out src/imdtravel/*.java
IMDTRAVEL_CLASSES=out python3 tests/run_local.py
```

Saída em `tests/evidencias/` (`resultado.txt` e `imdtravel.log`).

Contra o sistema real, rode o `testes.sh` do repositório da disciplina com o compose no ar (`./testes.sh`, `./testes.sh --com-falhas`).

## Catálogo (AirlinesHub)

3 voos × 7 dias a partir de 2026-12-01, 20 assentos por par.

| Voo | Preço em 2026-12-01 | Acréscimo por dia |
| --- | --- | --- |
| IMD100 | US$ 350,50 | US$ 12,25 |
| IMD200 | US$ 420,50 | US$ 12,25 |
| IMD300 | US$ 510,50 | US$ 12,25 |

## Onde fica cada item

| Caminho | Conteúdo |
| --- | --- |
| `src/imdtravel/Main.java` | endpoints `/buyTicket`, `/sales`, `/health` e a orquestração das quatro chamadas |
| `src/imdtravel/Remote.java` | cliente HTTP (sem timeout, sem retry) e log das chamadas de saída |
| `src/imdtravel/Sales.java` | registro local de vendas em `/data/sales.jsonl` (volume `sales-data`) |
| `src/imdtravel/Log.java`, `Json.java` | log JSON por linha e serialização JSON |
| `Dockerfile`, `docker-compose.yml` | build do IMDTravel e orquestração dos quatro serviços |
| `tests/` | `run_local.py`, `mocks.py` e `evidencias/` |

## Decisões de implementação

- `POST /buyTicket`: 201 em sucesso, 409 se o `/sell` responder esgotado, 404 para voo inexistente, 400 para corpo inválido e 500 para qualquer falha de dependência.
- `valueBRL` = `priceUSD × rate` com duas casas (HALF_UP); `bonus` = parte inteira de `priceUSD`.
- `GET /sales` devolve um array JSON com `correlationId`, `transactionId`, `flight`, `day`, `user`, `valueUSD`, `valueBRL` e `ts`. Só compras concluídas são gravadas.
- `X-Correlation-Id` é aproveitado do cliente ou gerado, propagado nas quatro chamadas e devolvido no cabeçalho da resposta.
- `GET /health` verifica se o registro de vendas está gravável (200 `ok` ou 503).
- Sem nenhum mecanismo de tolerância a falhas: sem timeout configurado (padrão do `HttpClient`), sem retry, sem fallback, sem cache, sem limite de concorrência (pool de threads sem limite).
- O cliente HTTP usa HTTP/1.1 explicitamente; é só escolha de protocolo, não afeta o comportamento de falha.