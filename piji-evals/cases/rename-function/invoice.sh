#!/bin/bash
source "$(dirname "$0")/lib/money.sh"

net=1250
tax=250
echo "Net: $(fmt_amt "$net")"
echo "Tax: $(fmt_amt "$tax")"
echo "Total: $(fmt_amt "$((net + tax))")"
