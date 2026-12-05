#!/usr/bin/env bash
# Backup do banco MySQL do PDV em um arquivo .sql.gz, apagando os com mais de 14 dias.
#
# Variáveis (a senha vai em MYSQL_PWD para não aparecer na lista de processos):
#   DB_HOST  DB_PORT(padrão 3306)  DB_USER  DB_NAME  MYSQL_PWD   BACKUP_DIR(padrão ~/backups-pdv)
#
# Exemplo de agendamento diário às 23:30 (crontab -e):
#   30 23 * * * DB_HOST=... DB_USER=... DB_NAME=... MYSQL_PWD=... /caminho/loja/scripts/backup-banco.sh >> ~/backups-pdv/backup.log 2>&1
set -euo pipefail

: "${DB_HOST:?Defina DB_HOST}"
: "${DB_USER:?Defina DB_USER}"
: "${DB_NAME:?Defina DB_NAME}"
: "${MYSQL_PWD:?Defina MYSQL_PWD}"

DESTINO="${BACKUP_DIR:-$HOME/backups-pdv}"
mkdir -p "$DESTINO"
ARQUIVO="$DESTINO/pdv-$(date +%Y%m%d-%H%M).sql.gz"

mysqldump --host="$DB_HOST" --port="${DB_PORT:-3306}" --user="$DB_USER" \
  --single-transaction --no-tablespaces "$DB_NAME" | gzip > "$ARQUIVO"

# um arquivo vazio/minúsculo quase sempre indica falha
if [ "$(stat -c %s "$ARQUIVO")" -lt 1024 ]; then
  echo "ERRO: backup suspeito (muito pequeno): $ARQUIVO" >&2
  exit 1
fi

find "$DESTINO" -name 'pdv-*.sql.gz' -mtime +14 -delete
echo "$(date '+%F %T') backup salvo em $ARQUIVO"
