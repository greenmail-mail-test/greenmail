#!/bin/sh
set -f
JAR_PATH="$(dirname -- "$0")/greenmail-standalone.jar"

log_cmd="java"
# shellcheck disable=SC2086
for arg in $JAVA_OPTS $GREENMAIL_OPTS $GREENMAIL_ADDITIONAL_OPTS "$@"; do
    case "$arg" in
        -D*password=*|-D*Password=*|-D*PASSWORD=*|-Dgreenmail.users=*)
            log_cmd="$log_cmd ${arg%%=*}=***"
            ;;
        *)
            log_cmd="$log_cmd $arg"
            ;;
    esac
done
printf "Executing '%s -jar %s' ...\n" "$log_cmd" "$JAR_PATH"

# shellcheck disable=SC2086
exec java $JAVA_OPTS $GREENMAIL_OPTS $GREENMAIL_ADDITIONAL_OPTS "$@" -jar "$JAR_PATH"
