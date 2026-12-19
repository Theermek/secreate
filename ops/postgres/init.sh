#!/bin/sh
# Выполняется один раз, при создании тома. У каждого сервиса своя база и свой
# пользователь: основной сервис не может прочитать состояние эмулятора.
set -eu

create() {
    psql -v ON_ERROR_STOP=1 -v name="$1" -v password="$2" -U "$POSTGRES_USER" -d postgres <<'SQL'
CREATE ROLE :"name" LOGIN PASSWORD :'password';
CREATE DATABASE :"name" OWNER :"name";
REVOKE CONNECT ON DATABASE :"name" FROM PUBLIC;
SQL
}

create app "$APP_DB_PASSWORD"
create emulator "$EMULATOR_DB_PASSWORD"
