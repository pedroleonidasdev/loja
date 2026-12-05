# Banco de dados: backup e migrações

## 1. Backup (fazer primeiro)

`scripts/backup-banco.sh` gera um `.sql.gz` e apaga os com mais de 14 dias. Rode no computador da
loja (Linux) com `cron`, veja o exemplo no cabeçalho do script. Depois de agendar:

1. Rode uma vez à mão e confira se o arquivo foi criado e não está minúsculo.
2. **Teste a restauração** num banco vazio (`gunzip -c arquivo.sql.gz | mysql ...`). Backup que nunca
   foi restaurado não é backup.
3. Confira também o que o plano do provedor do MySQL oferece (retenção, restauração pelo painel).

## 2. Migrações com Flyway (plano, ainda NÃO aplicado)

Hoje `DDL_AUTO=update`: o Hibernate altera as tabelas sozinho em cada deploy. Funciona, mas não deixa
histórico, não tem como voltar atrás e pode alterar o banco de produção sem ninguém ver.

Não troque `DDL_AUTO` para `validate` de uma vez: o servidor deixa de subir se o banco não bater
exatamente com as entidades. Faça em etapas, primeiro numa **cópia** do banco:

1. Tire um backup (item 1) e restaure numa base de teste.
2. Gere a estrutura atual: `mysqldump --no-data --skip-comments NOME_DO_BANCO > V1__baseline.sql`.
3. Guarde em `src/main/resources/db/migration/V1__baseline.sql` e adicione ao `pom.xml`:
   `org.flywaydb:flyway-core` e `org.flywaydb:flyway-mysql`.
4. Em `application.properties`: `spring.flyway.baseline-on-migrate=true` e
   `spring.flyway.baseline-version=1` (marca o banco existente como já na versão 1).
5. Na base de teste, suba com `DDL_AUTO=validate`. Se reclamar de coluna ou tabela, ajuste o
   `V1` ou crie `V2__...sql` com a diferença.
6. Só depois de funcionar na cópia, repita na produção, com backup recém-feito.
7. A partir daí, toda mudança de tabela vira um novo arquivo `V<n>__descricao.sql`.
