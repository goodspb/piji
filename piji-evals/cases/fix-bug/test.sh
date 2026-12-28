#!/bin/bash
# Checks total.sh. Exits with 1 if the total is wrong.
cd "$(dirname "$0")" || exit 1
actual=$(bash total.sh expenses.csv)
if [ "$actual" != 1225 ]; then
    echo "FAILED: expected 1225 but got $actual"
    exit 1
fi
echo "OK"
