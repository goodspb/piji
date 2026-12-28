#!/bin/bash
# A to-do list. Every line of the file $TASKS_FILE is a task: id|state|priority|text
#
# Usage: tasks.sh add <text> | list | show <id> | done <id> | rename <id> <text> | priority <id> <level> | remove <id>

file=${TASKS_FILE:-tasks.txt}
touch "$file"

# Replaces the line of task $1 with $2.
replace_line() {
    while IFS= read -r line; do
        if [ "${line%%|*}" = "$1" ]; then
            printf '%s\n' "$2"
        else
            printf '%s\n' "$line"
        fi
    done < "$file" > "$file.new"
    mv "$file.new" "$file"
}

add_task() {
    if [ -z "$1" ]; then
        echo "Missing argument" >&2
        exit 1
    fi
    last=$(tail -n 1 "$file")
    id=$((${last%%|*} + 1))
    echo "$id|open|normal|$1" >> "$file"
    echo "Added task $id"
}

list_tasks() {
    while IFS='|' read -r id state priority text; do
        echo "$id [$state] $text ($priority)"
    done < "$file"
}

show_task() {
    if [ -z "$1" ]; then
        echo "Missing argument" >&2
        exit 1
    fi
    line=$(grep "^$1|" "$file")
    if [ -z "$line" ]; then
        echo "No such task: $1" >&2
        exit 1
    fi
    IFS='|' read -r id state priority text <<< "$line"
    echo "Task $id"
    echo "  text: $text"
    echo "  state: $state"
    echo "  priority: $priority"
}

finish_task() {
    if [ -z "$1" ]; then
        echo "Missing argument" >&2
        exit 1
    fi
    line=$(grep "^$1|" "$file")
    if [ -z "$line" ]; then
        echo "No such task: $1" >&2
        exit 1
    fi
    IFS='|' read -r id state priority text <<< "$line"
    if [ "$state" = done ]; then
        echo "Task $1 is already done" >&2
        exit 1
    fi
    replace_line "$1" "$id|done|$priority|$text"
    echo "Finished task $1"
}

rename_task() {
    if [ -z "$1" ] || [ -z "$2" ]; then
        echo "Missing argument" >&2
        exit 1
    fi
    line=$(grep "^$1|" "$file")
    if [ -z "$line" ]; then
        echo "No such task: $1" >&2
        exit 1
    fi
    IFS='|' read -r id state priority text <<< "$line"
    replace_line "$1" "$id|$state|$priority|$2"
    echo "Renamed task $1"
}

set_priority() {
    if [ -z "$1" ] || [ -z "$2" ]; then
        echo "Missing argument" >&2
        exit 1
    fi
    line=$(grep "^$1|" "$file")
    if [ -z "$line" ]; then
        echo "No such task: $1" >&2
        exit 1
    fi
    case "$2" in
        low|normal|high) ;;
        *)
            echo "Unknown priority: $2" >&2
            exit 1
            ;;
    esac
    IFS='|' read -r id state priority text <<< "$line"
    replace_line "$1" "$id|$state|$2|$text"
    echo "Task $1 has priority $2"
}

remove_task() {
    if [ -z "$1" ]; then
        echo "Missing argument" >&2
        exit 1
    fi
    if ! grep -q "^$1|" "$file"; then
        echo "No such task: $1" >&2
        exit 1
    fi
    grep -v "^$1|" "$file" > "$file.new"
    mv "$file.new" "$file"
    echo "Removed task $1"
}

command=$1
shift
case "$command" in
    add) add_task "$1" ;;
    list) list_tasks ;;
    show) show_task "$1" ;;
    done) finish_task "$1" ;;
    rename) rename_task "$1" "$2" ;;
    priority) set_priority "$1" "$2" ;;
    remove) remove_task "$1" ;;
    *)
        echo "Unknown command: $command" >&2
        exit 1
        ;;
esac
