# Payment Authorizer

[![CI](https://github.com/cezarnovaes/payment-authorizer/actions/workflows/ci.yml/badge.svg)](https://github.com/cezarnovaes/payment-authorizer/actions/workflows/ci.yml)

*[Read in English](README.md)*

O serviço que responde "tem saldo para isto?". Ele reserva um valor na conta e depois captura, cancela, estorna ou expira essa reserva.
Foi construído em torno de uma pergunta: **cada centavo ainda fecha quando servidores morrem no meio de um pagamento?**

> **59.009 operações a 100 autorizações por segundo, com 12 servidores mortos por SIGKILL no meio: toda operação teve resposta e nenhum centavo saiu do lugar.**

**Java 25 · Spring Boot 4 · PostgreSQL 18 · OAuth2 · Kubernetes · Terraform para AWS (EKS, RDS, Cognito) · k6**

> **Onde já rodou:** o teste de carga roda num cluster Kubernetes real ([kind](https://kind.sigs.k8s.io/)) no GitHub Actions, a cada push.
> O ambiente AWS em [`infra/`](infra) é validado no CI, mas **nunca foi aplicado**, porque custa cerca de US$ 1,50 por hora.

## Como rodar

Só precisa de Docker:

```bash
git clone https://github.com/cezarnovaes/payment-authorizer.git
cd payment-authorizer
docker compose up --build --wait
```

O [README em inglês](README.md#run-it) traz um roteiro de comandos para testar a API. Para parar: `docker compose down -v`.
Endpoints, regras e erros: [docs/contract.md](docs/contract.md) (em inglês).

## Como o saldo se mantém certo

| O que dá errado | O que impede |
|---|---|
| Dois pagamentos gastam o mesmo dinheiro | A checagem e a reserva são um único `UPDATE` condicional, com uma restrição `CHECK` por trás |
| Um servidor morre no meio | Chave, dinheiro, livro-razão e resposta estão numa transação só: existe tudo ou nada |
| A resposta se perde e o cliente repete o pedido | Mesma `Idempotency-Key`: volta a resposta guardada, byte a byte. Cópias simultâneas esperam a primeira |
| Captura, cancelamento e expiração disputam a mesma reserva | Todos travam primeiro a autorização e depois a conta: um vence e não há deadlock |
| Três réplicas expiram reservas ao mesmo tempo | `FOR UPDATE SKIP LOCKED`: cada uma pega reservas diferentes, sem eleger líder |
| Os relógios dos servidores divergem | Só vale o relógio do banco, e um teste quebra o build se o código usar outro |
| Mesmo assim, um bug altera um saldo | Toda mudança também entra num livro-razão que só aceita inclusões, e a auditoria soma tudo |

Bons pontos de partida para ler o código: [`Idempotency`](src/main/java/com/cezar/authorizer/Idempotency.java) e
[`Authorizations`](src/main/java/com/cezar/authorizer/Authorizations.java).

## A prova

[`load/run.sh`](load/run.sh) inicia pagamentos em ritmo fixo e, enquanto isso, manda SIGKILL a uma réplica aleatória a cada poucos segundos, sem aviso nem encerramento gracioso.
Os clientes repetem o pedido com a mesma chave. Depois, [`load/audit.sql`](load/audit.sql) faz 13 verificações, e todas precisam achar zero erros:

- o banco contra ele mesmo: saldos, reservas e autorizações batem com o livro-razão, e nenhum pagamento foi feito duas vezes;
- o banco contra os clientes: tudo o que foi confirmado a um cliente está gravado, e nada além disso.

Auditoria que não consegue falhar não prova nada. Por isso o CI também [estraga o banco de nove jeitos](load/negative-check.sh) e exige que ela perceba cada um.

Duas rodadas de quatro minutos numa máquina de 4 CPUs do GitHub Actions, dividida entre três réplicas, PostgreSQL, emissor de tokens e gerador de carga.
Uma réplica morria a cada 20 segundos. A latência é o que o cliente esperou por uma autorização, com todas as novas tentativas:

| | 100 por segundo | 200 por segundo, sobrecarregado |
|---|---|---|
| Operações confirmadas | 59.009 de 59.009 | 76.867 de 76.867 |
| **Erros na auditoria** | **0** | **0** |
| Servidores mortos | 12 | 12 |
| Tentativas cortadas por queda ou tempo esgotado | 49 | 1.884 |
| Respostas perdidas e recuperadas ao repetir | 0 | 23 |
| Autorizações decididas por segundo, com as recusadas | 100 | 129 |
| Latência p50 / p95 / p99 | 2,5 ms / 11 ms / 49 ms | 839 ms / 4,0 s / 7,0 s |
| Pagamentos que não começaram na hora | 0 | 18.036 |
| Veredito | [passou](docs/results/100-per-second) | [reprovou](docs/results/200-per-second): lento demais, mas com o dinheiro certo |

A segunda rodada está aqui de propósito: acima do limite, o serviço fica lento, mas não perde dinheiro.
Os tempos variam com a máquina que o GitHub fornece. [Uma rodada anterior](docs/results/100-per-second-earlier) a 100 por segundo também passou, mas com p50 de 5 ms e p99 de 628 ms.

## O que ele não faz

Não recebe número de cartão, não cuida de pedidos nem webhooks (isso está no meu [order-service](https://github.com/cezarnovaes/order-service)), nem de fraude,
chargeback, câmbio ou liquidação. Pagamentos na mesma conta esperam uns pelos outros, então uma única conta tem um teto de vazão. Chaves são apagadas
após 24 horas; depois disso, repetir uma captura conta como uma nova.

## Licença

[MIT](LICENSE)
