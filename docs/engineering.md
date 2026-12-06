# Engenharia

Não confiar no consumidor para impor saldo não negativo: a condição pertence à escrita DynamoDB. Não simular integração com armazenamento em memória. Testar concorrência, falhas e persistência no LocalStack; isolar dados por UUID. Cobertura mínima 85% de linhas incluindo IT, com JaCoCo e SonarCloud bloqueantes. Validar issuer e assinatura RS256 de tokens; chave pública é fornecida em execução. Jamais versionar chave privada. Prefira testes de comportamento e contratos arquiteturais executáveis.
