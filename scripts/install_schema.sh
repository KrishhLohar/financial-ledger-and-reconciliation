#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 3 ]]; then
  echo 'Usage: install_schema.sh /path/to/admin.cnf database runtime_user' >&2
  exit 2
fi
admin_config=$1
database=$2
runtime_user=$3
if [[ ! -r $admin_config || ! $database =~ ^[a-z][a-z0-9_]{0,47}$ || ! $runtime_user =~ ^[a-z][a-z0-9_]{0,30}$ ]]; then
  echo 'Provide a readable administrator option file and simple lowercase MySQL identifiers.' >&2
  exit 2
fi
project_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
mysql_client=${MYSQL_CLIENT:-mysql}
"$mysql_client" --defaults-extra-file="$admin_config" <<SQL
CREATE DATABASE IF NOT EXISTS \`$database\` CHARACTER SET utf8mb4;
SQL
for migration in "$project_dir"/src/main/resources/db/*.sql; do
    "$mysql_client" --defaults-extra-file="$admin_config" "$database" < "$migration"
done
"$mysql_client" --defaults-extra-file="$admin_config" <<SQL
GRANT SELECT, INSERT ON \`$database\`.* TO '$runtime_user'@'localhost';
GRANT UPDATE (name) ON \`$database\`.accounts TO '$runtime_user'@'localhost';
GRANT UPDATE (journal_id) ON \`$database\`.transfer_requests TO '$runtime_user'@'localhost';
SQL
