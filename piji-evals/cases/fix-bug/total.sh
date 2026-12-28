#!/bin/bash
# Prints the sum of the amounts in a CSV file with the columns name,amount and a header line.
total=0
while IFS=, read -r name amount; do
    total=$amount
done < <(tail -n +2 "$1")
echo "$total"
