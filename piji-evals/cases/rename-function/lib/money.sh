# Money helpers.

# Formats an amount in cents, such as 1250, as dollars, such as $12.50.
fmt_amt() {
    printf '$%d.%02d' "$(($1 / 100))" "$(($1 % 100))"
}
