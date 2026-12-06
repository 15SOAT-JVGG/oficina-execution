# Arquitetura e contratos

A API é adaptador de entrada; serviço de aplicação usa porta de estoque; DynamoDB é adaptador de saída. O domínio não depende de Quarkus ou AWS. Um item por UUID tem `partId` (chave string) e `balance` (inteiro). Atualizações condicionais atômicas impedem saldo negativo e perda de atualizações concorrentes. Consultas são consistentes.

## Reservas e eventos (v1)

O consumidor SQS lê envelopes v1 publicados nos tópicos FIFO `os-events.fifo` e `billing-events.fifo`. `work-order.estimate-submission-requested` leva `data.estimateId` e `data.parts[{partId,quantity}]`; `reservationId` é o próprio `estimateId`. `estimate.rejected` e `estimate.expired` liberam uma reserva existente. `part.created` leva apenas `data.partId`, sem work order (o envelope permite `workOrderId: null`), e inicializa o saldo em zero.

Cada reserva altera saldo, grava a reserva, registra o `eventId` na inbox e cria resposta na outbox em uma única `TransactWriteItems`. A condição `balance >= quantity` mantém o saldo não negativo com OS concorrentes. Reentregas são deduplicadas por `eventId`; a reserva também é única por `estimateId`. Publicação da outbox usa `execution-events.fifo`, `MessageGroupId=workOrderId`, dedupe do SNS por `eventId`, atributo `type` e preserva `traceparent` como atributo de mensagem. Resultados são `parts.reserved`, `parts.reservation-failed` (com `code` e `message`) e `parts.released`. JSON Schemas e exemplos estão em `docs/events/v1`.

`PATCH /admin/parts/{id}/stock?adjustment=N`: ADMIN; N inteiro não nulo, positivo entrada, negativo saída; 200 `{ "partId": "UUID", "balance": 1 }`, 400 ajuste inválido ou saldo insuficiente. Primeiro ajuste positivo cria saldo; saída de peça desconhecida falha. A resposta difere da peça completa do monólito. `GET /admin/parts/{id}/stock`: ADMIN ou MECHANIC, 200 com mesmo corpo ou 404 se ainda não houve entrada. JWT inválido: 401; papel proibido: 403. O roteamento público e clientes serão adaptados em outra issue.
