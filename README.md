# Oficina Execution

Serviço Quarkus para consulta e ajuste de estoque. Consulte [contratos](docs/architecture.md), [engenharia](docs/engineering.md), [harness](AGENTS.md) e [contexto](CONTEXT.md).

## Executar localmente

Instale Docker e Compose. Copie a chave pública RS256 do OS para `.local-jwt/publicKey.pem` (nunca a chave privada), então execute `docker compose up --build`. LocalStack inicializa a tabela e persiste dados em volume. API em `localhost:8080`, Swagger em `/q/swagger-ui`, OpenAPI em `/q/openapi` e health em `/q/health`. O issuer padrão é `oficina-api`.

O Execution consome eventos v1 de `os-events.fifo` e `billing-events.fifo`, grava reserva/inbox/outbox transacionalmente no DynamoDB e publica respostas em `execution-events.fifo`. Os nomes de tabelas, variáveis de fila e exemplos estão descritos em [arquitetura](docs/architecture.md) e [schemas de eventos](docs/events/v1/).

Para testes: inicie `docker compose up -d localstack`, configure `AWS_ACCESS_KEY_ID=local AWS_SECRET_ACCESS_KEY=local AWS_REGION=us-east-1 DYNAMODB_ENDPOINT=http://localhost:4566` e execute `mvn verify`. Os testes geram chaves temporárias. A aplicação na AWS usa cadeia padrão de credenciais AWS e requer `DYNAMODB_TABLE`, `AWS_REGION`, `JWT_PUBLIC_KEY_LOCATION` e `JWT_ISSUER`; `DYNAMODB_ENDPOINT` fica vazio. Infraestrutura da tabela: `oficina-infra-dynamo`.

SonarCloud usa projeto por serviço e autenticação OIDC do GitHub Actions; configure a variável
`SONAR_PROJECT_KEY` e a confiança OIDC no SonarCloud, sem secret estático `SONAR_TOKEN`. O job
falha se a autenticação ou o quality gate falhar. A configuração de branch protection exige
permissão administrativa.

# Deploy em EKS

`k8s/base` contém Deployment, Services e HPA próprios; os overlays selecionam os namespaces
existentes `homolog` e `production`. O workflow `Deploy oficina-execution` verifica o projeto,
publica a imagem no ECR pelo SHA completo, aplica somente Execution, aguarda readiness e só então
publica `execution-upstream.json` se o NLB tiver listener e target saudável. A reconciliação cria
as rotas autenticadas de execução/estoque no API Gateway. O smoke usa login ADMIN do OS e
`GET /execution/queue`. O rollback manual seleciona uma imagem SHA existente no ECR.

Configure em cada GitHub Environment `KUBE_CONFIG_B64` e `JWT_PUBLIC_KEY_B64` do OS. Para homolog,
use `HOMOLOG_AWS_ACCESS_KEY_ID`, `HOMOLOG_AWS_SECRET_ACCESS_KEY` e `HOMOLOG_AWS_SESSION_TOKEN`; para
production, `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` e `AWS_SESSION_TOKEN`. Cadastre-os no
Environment deste repositório, sem ampliar o escopo dos secrets da Organization. Variables necessárias: `DYNAMODB_TABLE`,
`DYNAMODB_RESERVATIONS_TABLE`, `DYNAMODB_INBOX_TABLE`, `DYNAMODB_OUTBOX_TABLE`,
`EXECUTION_EVENTS_SQS_QUEUE_URL`, `EXECUTION_EVENTS_SNS_TOPIC_ARN`, `JWT_ISSUER`,
`AWS_REGION` e `TF_STATE_BUCKET`; o secret `APP_SEED_ADMIN_PASSWORD` habilita o smoke. Tabelas
e filas são específicas por ambiente e pertencem ao Execution. As variables correspondentes só
estarão disponíveis após o provisionamento da issue #52. O deploy falha fechado se faltarem.

Esse pipeline não provisiona recursos AWS e não comprova o fluxo completo da OS; a evidência de
abertura até conclusão continua pendente para o dia de validação em homolog.
