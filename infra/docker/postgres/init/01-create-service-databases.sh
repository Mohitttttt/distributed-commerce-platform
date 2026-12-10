#!/bin/sh
# Creates one database and one owning login role per service (PROJECT_SPEC.md §4, AGENTS.md §9).
#
# The official image runs this only on first start with an empty data directory. Changing a
# password in .env later does NOT update an existing role: use ALTER ROLE ... PASSWORD, or
# recreate the dcp-pg-data volume (destroys data; needs explicit approval).
#
# Values are passed to psql as variables and quoted by psql (:"ident" / :'literal'), never
# spliced into SQL by the shell. No `set -u` / `set -e` here: if the file is not executable the
# image sources it into its own shell, and changing shell options would leak into the entrypoint.

create_service_database() {
    db_name="$1"
    db_user="$2"
    db_password="$3"

    if [ -z "$db_user" ] || [ -z "$db_password" ]; then
        echo "init: missing role or password for database $db_name" >&2
        exit 1
    fi

    psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
         -v db_name="$db_name" -v db_user="$db_user" -v db_password="$db_password" <<'SQL' || exit 1
CREATE ROLE :"db_user" WITH LOGIN PASSWORD :'db_password'
    NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE DATABASE :"db_name" OWNER :"db_user";
-- Only the owning role (and the superuser) may connect to a service database.
REVOKE ALL ON DATABASE :"db_name" FROM PUBLIC;
SQL
    echo "init: created database $db_name owned by role $db_user"
}

create_service_database identity_db     "$IDENTITY_DB_USER"     "$IDENTITY_DB_PASSWORD"
create_service_database catalog_db      "$CATALOG_DB_USER"      "$CATALOG_DB_PASSWORD"
create_service_database inventory_db    "$INVENTORY_DB_USER"    "$INVENTORY_DB_PASSWORD"
create_service_database order_db        "$ORDER_DB_USER"        "$ORDER_DB_PASSWORD"
create_service_database payment_db      "$PAYMENT_DB_USER"      "$PAYMENT_DB_PASSWORD"
create_service_database notification_db "$NOTIFICATION_DB_USER" "$NOTIFICATION_DB_PASSWORD"
