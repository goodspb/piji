package com.goodspb.piji.examples.extension;

import java.util.ArrayList;
import java.util.List;

/** The todo items of one session. Thread-safe: tools and commands run on different threads. */
final class TodoList {

    /**
     * One item.
     *
     * @param id its number, from 1
     * @param text what to do
     * @param done whether it is done
     */
    record Item(int id, String text, boolean done) {}

    private final List<Item> items = new ArrayList<>();

    synchronized Item add(String text) {
        var item = new Item(items.size() + 1, text, false);
        items.add(item);
        return item;
    }

    /** Marks an item done; returns false when there is no such item. */
    synchronized boolean complete(int id) {
        if (id < 1 || id > items.size()) {
            return false;
        }
        Item item = items.get(id - 1);
        items.set(id - 1, new Item(item.id(), item.text(), true));
        return true;
    }

    synchronized int open() {
        return (int) items.stream().filter(item -> !item.done()).count();
    }

    synchronized String render() {
        if (items.isEmpty()) {
            return "No todos.";
        }
        var text = new StringBuilder();
        for (Item item : items) {
            text.append(item.done() ? "[x] " : "[ ] ").append(item.id()).append(". ").append(item.text()).append('\n');
        }
        return text.toString().stripTrailing();
    }
}
