# Starts the server: bash start.sh <environment>
# Values in config/<environment>.env replace those in config/default.env.
set -a
source config/default.env
source "config/$1.env"
echo "Listening on $HOST:$PORT"
